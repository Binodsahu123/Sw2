package com.swift.browser.extensionv8

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log

/**
 * Isolated Android process (`android:process=":v8worker"`) that exclusively hosts
 * `libNativeScript.so` + `liborion_extension_v8.so` for MV3 Extension Service Workers.
 *
 * Keeping Native V8 out of the main browser process ensures:
 *  - Zero 4 GiB pointer-compression cage / signal-handler / heap contention with Android WebView.
 *  - Any native V8 OOM, CHECK failure, or SIGSEGV/SIGABRT kills ONLY `:v8worker`,
 *    never Swift Browser's UI or open website tabs.
 */
class V8WorkerProcessService : Service() {
    companion object {
        private const val TAG = "V8WorkerProcessService"
        private const val CRASH_BREADCRUMB_FILE = "v8_crash_breadcrumb.log"
    }

    @Volatile
    private var hostCallback: IV8WorkerHostCallback? = null

    private val bootThreadCounter = java.util.concurrent.atomic.AtomicInteger(1)
    private val workerBootExecutor = java.util.concurrent.Executors.newFixedThreadPool(
        minOf(4, maxOf(2, Runtime.getRuntime().availableProcessors()))
    ) { r ->
        Thread(r, "KiwiV8WorkerBoot-${bootThreadCounter.getAndIncrement()}").apply { isDaemon = true }
    }
    // Per-extension lock preserves strict FIFO ordering for each extension's policy/start sequence
    // while allowing different extensions to boot and apply policies in parallel.
    private val extensionBootLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private fun lockForExtension(extensionId: String): Any =
        extensionBootLocks.computeIfAbsent(extensionId) { Any() }

    private data class CachedNativeExtensionPolicy(
        val permissionsJson: String,
        val hostPatternsJson: String,
        val manifestJson: String,
        val messagesJson: String,
        val allowedInPrivate: Boolean,
        val allowedFileSchemeAccess: Boolean,
        val blockedHostPatternsJson: String = "[]",
        val blockedPermissionsJson: String = "[]"
    )

    // Policy updates can arrive as soon as an extension is installed. Keep them in
    // Kotlin until a real worker is demanded; installing an extension must not load
    // NativeScript/V8 merely to populate the native permission gate.
    private val cachedNativePolicies = java.util.concurrent.ConcurrentHashMap<String, CachedNativeExtensionPolicy>()

    private fun applyCachedNativePolicy(extensionId: String) {
        val policy = cachedNativePolicies[extensionId] ?: return
        check(V8NativeBridge.isLoaded()) { "V8_NATIVE_BRIDGE_NOT_LOADED" }
        V8NativeBridge.configureExtensionPolicy(
            extensionId = extensionId,
            permissionsJson = policy.permissionsJson,
            hostPatternsJson = policy.hostPatternsJson,
            manifestJson = policy.manifestJson,
            messagesJson = policy.messagesJson,
            blockedHostPatternsJson = policy.blockedHostPatternsJson,
            blockedPermissionsJson = policy.blockedPermissionsJson
        )
        V8NativeBridge.updateExtensionPermissions(
            extensionId = extensionId,
            permissionsJson = policy.permissionsJson,
            hostPatternsJson = policy.hostPatternsJson,
            allowedInPrivate = policy.allowedInPrivate,
            allowedFileSchemeAccess = policy.allowedFileSchemeAccess,
            blockedHostPatternsJson = policy.blockedHostPatternsJson,
            blockedPermissionsJson = policy.blockedPermissionsJson
        )
    }

    private val workerManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        V8WorkerManager(applicationContext, V8RuntimeConfig()).also { manager ->
            manager.onHostApiCall = { extensionId, generationId, apiName, requestId, payloadJson ->
                val cb = hostCallback
                if (cb == null) {
                    Log.e(TAG, "HOST_API_CALLBACK_UNAVAILABLE: extension=$extensionId api=$apiName request=$requestId")
                    manager.resolveHostCall(extensionId, generationId, requestId, "", "HOST_API_CALLBACK_UNAVAILABLE: $apiName")
                } else {
                    runCatching {
                        val ipcStartNs = System.nanoTime()
                        val useBundle = payloadJson.length > V8IpcPayloadCodec.INLINE_THRESHOLD_CHARS
                        if (useBundle) {
                            val enc = V8IpcPayloadCodec.encodeToBundle(applicationContext, payloadJson, "host_req")
                            val txStartNs = System.nanoTime()
                            try {
                                cb.onHostApiCallBundle(extensionId, generationId, apiName, requestId, enc.bundle)
                            } finally {
                                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                                    @Suppress("DEPRECATION")
                                    runCatching { enc.bundle.getParcelable<android.os.SharedMemory>("shm")?.close() }
                                }
                            }
                            val ipcMs = (System.nanoTime() - txStartNs) / 1_000_000L
                            val msg = "HOST_REQ_IPC ext=$extensionId gen=$generationId api=$apiName req=$requestId chars=${enc.payloadChars} mode=${enc.mode} encodeMs=${enc.encodeMs} ipcMs=$ipcMs"
                            if (enc.encodeMs >= 100L || ipcMs >= 250L) {
                                Log.w(TAG, msg)
                                runCatching {
                                    hostCallback?.onRuntimeDiagnostic(
                                        extensionId,
                                        generationId,
                                        "WARN",
                                        "V8_BINDER_IPC",
                                        "V8WorkerProcessService.kt",
                                        101,
                                        "HOST_REQ_IPC_SLOW",
                                        msg
                                    )
                                }
                            } else {
                                Log.d(TAG, msg)
                            }
                        } else {
                            cb.onHostApiCall(extensionId, generationId, apiName, requestId, payloadJson, false)
                            val ipcMs = (System.nanoTime() - ipcStartNs) / 1_000_000L
                            if (ipcMs >= 150L || apiName.startsWith("indexeddb.") || apiName == "runtime.fetch") {
                                val msg = "HOST_REQ_IPC ext=$extensionId gen=$generationId api=$apiName req=$requestId chars=${payloadJson.length} mode=inline ipcMs=$ipcMs"
                                if (ipcMs >= 250L) {
                                    Log.w(TAG, msg)
                                    runCatching {
                                        hostCallback?.onRuntimeDiagnostic(
                                            extensionId,
                                            generationId,
                                            "WARN",
                                            "V8_BINDER_IPC",
                                            "V8WorkerProcessService.kt",
                                            107,
                                            "HOST_REQ_IPC_SLOW",
                                            msg
                                        )
                                    }
                                } else {
                                    Log.d(TAG, msg)
                                }
                            }
                        }
                    }.onFailure { err ->
                        val reason = "HOST_API_FORWARD_FAILED: $apiName: ${err.message ?: err.javaClass.simpleName}"
                        Log.e(TAG, "HOST_API_FORWARD_FAILED: extension=$extensionId api=$apiName request=$requestId", err)
                        runCatching {
                            hostCallback?.onRuntimeDiagnostic(
                                extensionId,
                                generationId,
                                "ERROR",
                                "V8_BINDER_IPC",
                                "V8WorkerProcessService.kt",
                                112,
                                "HOST_API_FORWARD_FAILED",
                                reason
                            )
                        }
                        manager.resolveHostCall(extensionId, generationId, requestId, "", reason)
                    }
                }
            }
            manager.onWorkerCrash = { extensionId, reason ->
                val gen = manager.getWorkerGeneration(extensionId)
                runCatching {
                    hostCallback?.onWorkerCrash(extensionId, gen, reason)
                }.onFailure { err ->
                    Log.w(TAG, "Failed forwarding worker crash for $extensionId", err)
                }
            }
            manager.onConsoleLog = { extensionId, generationId, level, message ->
                runCatching {
                    hostCallback?.onConsoleLog(extensionId, generationId, level, message)
                }
            }
            manager.onRuntimeDiagnostic = { extensionId, generationId, level, stage, sourceFile, lineNumber, code, message ->
                runCatching {
                    hostCallback?.onRuntimeDiagnostic(extensionId, generationId, level, stage, sourceFile, lineNumber, code, message)
                }
            }
        }
    }

    private val binder = object : IV8WorkerService.Stub() {
        override fun setHostCallback(callback: IV8WorkerHostCallback?) {
            hostCallback = callback
        }

        override fun ensureReady(): Boolean {
            val breadcrumbPath = java.io.File(applicationContext.filesDir, CRASH_BREADCRUMB_FILE).absolutePath
            V8NativeBridge.configureKiwiHostProcess(breadcrumbPath)
            val ready = runCatching { V8NativeBridge.ensureReadyForWorker() }
                .onFailure { Log.e(TAG, "V8 ensureReady failed in :v8worker", it) }
                .getOrDefault(false)
            if (!ready &&
                V8NativeBridge.getV8State() == V8BridgeState.FAILED &&
                !V8NativeBridge.isNonRetryableFailure()
            ) {
                // A failed V8::Initialize() is process-global and cannot be repaired by
                // another call in the same process. Retire only the isolated :v8worker
                // process after returning the failure to the Binder caller. The main
                // browser/WebView process is never terminated by this recovery path.
                // Skip retirement when native libraries are absent or ABI is invalid,
                // because restarting :v8worker can never fix a missing .so build.
                workerBootExecutor.execute {
                    try { Thread.sleep(150L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                    if (V8NativeBridge.getV8State() == V8BridgeState.FAILED && !V8NativeBridge.isNonRetryableFailure()) {
                        Log.e(TAG, "RESTART_ISOLATED_V8_PROCESS: terminal V8 initialization failure; retiring :v8worker")
                        android.os.Process.killProcess(android.os.Process.myPid())
                    }
                }
            }
            return ready
        }

        override fun getBackendStatus(): String = when {
            V8NativeBridge.isMissingNativeLibraries() -> "NATIVE_V8_LIBS_MISSING"
            V8NativeBridge.getV8State() == V8BridgeState.READY -> "NATIVE_V8_READY"
            V8NativeBridge.getV8State() == V8BridgeState.LOADED -> "NATIVE_V8_LOADED"
            V8NativeBridge.getV8State() == V8BridgeState.LOADING -> "NATIVE_V8_LOADING"
            V8NativeBridge.getV8State() == V8BridgeState.INITIALIZING -> "NATIVE_V8_INITIALIZING"
            V8NativeBridge.getV8State() == V8BridgeState.ABI_INVALID -> "NATIVE_V8_ABI_INVALID"
            V8NativeBridge.getV8State() == V8BridgeState.FAILED -> "NATIVE_V8_FAILED"
            else -> "NATIVE_V8_STANDBY"
        }

        override fun getV8Version(): String = V8NativeBridge.getV8Version()
        override fun getRuntimeVersion(): String = V8NativeBridge.getRuntimeVersion()
        override fun getHeaderVersion(): String = V8NativeBridge.getHeaderVersion()
        override fun getV8GitRevision(): String = V8NativeBridge.getV8GitRevision()
        override fun getV8BuildInfo(): String = V8NativeBridge.getV8BuildInfo()

        override fun startWorker(
            extensionId: String,
            scriptPath: String,
            generationId: Int,
            bootstrapOrPath: String,
            bootstrapIsFile: Boolean,
            scriptOrPath: String,
            scriptIsFile: Boolean,
            isModule: Boolean,
            isPrivate: Boolean,
            moduleBlobOrPath: String,
            moduleBlobIsFile: Boolean,
            extensionRootPath: String,
            maxHeapMemoryMb: Int
        ) {
            workerBootExecutor.execute {
                synchronized(lockForExtension(extensionId)) {
                val decodedPayloads = try {
                    Triple(
                        V8IpcPayloadCodec.decode(applicationContext, bootstrapOrPath, bootstrapIsFile),
                        V8IpcPayloadCodec.decode(applicationContext, scriptOrPath, scriptIsFile),
                        V8IpcPayloadCodec.decode(applicationContext, moduleBlobOrPath, moduleBlobIsFile)
                    )
                } catch (err: Throwable) {
                    val reason = "V8_WORKER_PAYLOAD_DECODE_FAILED: ${err.message ?: err.javaClass.simpleName}"
                    Log.e(TAG, "$reason extension=$extensionId generation=$generationId", err)
                    runCatching {
                        hostCallback?.onWorkerStartupResult(extensionId, generationId, false, reason)
                    }.onFailure { callbackError ->
                        Log.e(TAG, "Failed forwarding worker payload decode failure for $extensionId", callbackError)
                    }
                    return@execute
                }
                val bootstrap = decodedPayloads.first
                val scriptContent = decodedPayloads.second
                val moduleBlob = decodedPayloads.third

                val breadcrumbPath = java.io.File(applicationContext.filesDir, CRASH_BREADCRUMB_FILE).absolutePath
                V8NativeBridge.configureKiwiHostProcess(breadcrumbPath)

                if (!V8NativeBridge.ensureReadyForWorker()) {
                    val reason = V8NativeBridge.getV8FailureReason() ?: getBackendStatus()
                    Log.e(TAG, "V8_NATIVE_INITIALIZATION_FAILED: extension=$extensionId generation=$generationId state=${V8NativeBridge.getV8State()} reason=$reason")
                    runCatching {
                        hostCallback?.onWorkerStartupResult(extensionId, generationId, false, reason)
                    }.onFailure { err ->
                        Log.e(TAG, "Failed forwarding native initialization failure for $extensionId", err)
                    }
                    // V8 initialization is process-global and terminal after a failed
                    // Initialize()/Dispose() sequence. Only retire :v8worker for genuine
                    // in-process V8 init failures — never loop when .so binaries are absent
                    // or the ABI is unsupported.
                    if (V8NativeBridge.getV8State() == V8BridgeState.FAILED &&
                        !V8NativeBridge.isNonRetryableFailure()) {
                        Log.e(TAG, "RESTART_ISOLATED_V8_PROCESS: resetting terminal native runtime state")
                        android.os.Process.killProcess(android.os.Process.myPid())
                    }
                    return@execute
                }

                try {
                    applyCachedNativePolicy(extensionId)
                } catch (policyError: Throwable) {
                    val reason = "V8_NATIVE_EXTENSION_POLICY_APPLY_FAILED: ${policyError.message ?: policyError.javaClass.simpleName}"
                    Log.e(TAG, "$reason extension=$extensionId generation=$generationId", policyError)
                    runCatching { hostCallback?.onWorkerStartupResult(extensionId, generationId, false, reason) }
                    return@execute
                }

                workerManager.startWorker(
                    extensionId = extensionId,
                    scriptPath = scriptPath,
                    generationId = generationId,
                    bootstrapScript = bootstrap,
                    scriptContent = scriptContent,
                    isModule = isModule,
                    isPrivate = isPrivate,
                    moduleSourcesBlob = moduleBlob,
                    extensionRootPath = extensionRootPath,
                    maxHeapMemoryMb = maxHeapMemoryMb
                ) { success, errorMsg ->
                    runCatching {
                        hostCallback?.onWorkerStartupResult(extensionId, generationId, success, errorMsg.orEmpty())
                    }.onFailure { err ->
                        Log.w(TAG, "Failed forwarding startup result for $extensionId", err)
                    }
                }
                }
            }
        }

        override fun evaluateEvent(
            extensionId: String,
            generationId: Int,
            eventId: String,
            eventName: String,
            payloadOrPath: String,
            isFilePath: Boolean
        ) {
            val payload = try {
                V8IpcPayloadCodec.decode(applicationContext, payloadOrPath, isFilePath)
            } catch (err: Throwable) {
                Log.e(TAG, "V8_EVENT_PAYLOAD_DECODE_FAILED: extension=$extensionId event=$eventName eventId=$eventId", err)
                runCatching { hostCallback?.onEventResult(extensionId, generationId, eventId, false) }
                runCatching {
                    hostCallback?.onConsoleLog(
                        extensionId,
                        generationId,
                        "error",
                        "V8_EVENT_PAYLOAD_DECODE_FAILED: event=$eventName eventId=$eventId: ${err.message ?: err.javaClass.simpleName}"
                    )
                }
                return
            }
            workerManager.evaluateEvent(
                extensionId = extensionId,
                generationId = generationId,
                eventName = eventName,
                payload = payload
            ) { ok ->
                runCatching {
                    hostCallback?.onEventResult(extensionId, generationId, eventId, ok)
                }
            }
        }

        private fun dispatchResolvedHostResult(
            extensionId: String,
            generationId: Int,
            requestId: String,
            resultJson: String,
            errorMsg: String,
            mode: String,
            decodeMs: Long
        ) {
            if (mode != "inline" || decodeMs >= 100L) {
                val msg = "HOST_RES_DECODE ext=$extensionId gen=$generationId req=$requestId chars=${resultJson.length} mode=$mode decodeMs=$decodeMs"
                if (decodeMs >= 100L) Log.w(TAG, msg) else Log.d(TAG, msg)
            }
            workerManager.resolveHostCall(
                extensionId = extensionId,
                generationId = generationId,
                requestId = requestId,
                resultJson = resultJson,
                errorMsg = errorMsg
            ) { delivered ->
                if (!delivered) {
                    Log.w(TAG, "HOST_CALL_NOT_DELIVERED ext=$extensionId gen=$generationId req=$requestId")
                }
                runCatching {
                    hostCallback?.onHostCallResolved(
                        extensionId,
                        generationId,
                        requestId,
                        delivered,
                        if (delivered) "" else "V8_RESOLVE_HOST_CALL_NOT_DELIVERED"
                    )
                }
            }
        }

        private fun failHostDecode(
            extensionId: String,
            generationId: Int,
            requestId: String,
            err: Throwable
        ) {
            val reason = "HOST_RESPONSE_PAYLOAD_DECODE_FAILED: ${err.message ?: err.javaClass.simpleName}"
            Log.e(TAG, "$reason extension=$extensionId generation=$generationId request=$requestId", err)
            workerManager.resolveHostCall(
                extensionId = extensionId,
                generationId = generationId,
                requestId = requestId,
                resultJson = "",
                errorMsg = reason
            ) { delivered ->
                runCatching {
                    hostCallback?.onHostCallResolved(
                        extensionId,
                        generationId,
                        requestId,
                        delivered,
                        if (delivered) "" else reason
                    )
                }
            }
        }

        override fun resolveHostCall(
            extensionId: String,
            generationId: Int,
            requestId: String,
            resultOrPath: String,
            isFilePath: Boolean,
            errorMsg: String
        ) {
            val decodeStartNs = System.nanoTime()
            val resultJson = try {
                V8IpcPayloadCodec.decode(applicationContext, resultOrPath, isFilePath)
            } catch (err: Throwable) {
                failHostDecode(extensionId, generationId, requestId, err)
                return
            }
            val decodeMs = (System.nanoTime() - decodeStartNs) / 1_000_000L
            dispatchResolvedHostResult(
                extensionId = extensionId,
                generationId = generationId,
                requestId = requestId,
                resultJson = resultJson,
                errorMsg = errorMsg,
                mode = if (isFilePath) "file" else "inline",
                decodeMs = decodeMs
            )
        }

        override fun resolveHostCallBundle(
            extensionId: String,
            generationId: Int,
            requestId: String,
            resultBundle: android.os.Bundle,
            errorMsg: String
        ) {
            val decodeStartNs = System.nanoTime()
            val (resultJson, mode) = try {
                V8IpcPayloadCodec.decodeFromBundle(applicationContext, resultBundle)
            } catch (err: Throwable) {
                failHostDecode(extensionId, generationId, requestId, err)
                return
            }
            val decodeMs = (System.nanoTime() - decodeStartNs) / 1_000_000L
            dispatchResolvedHostResult(
                extensionId = extensionId,
                generationId = generationId,
                requestId = requestId,
                resultJson = resultJson,
                errorMsg = errorMsg,
                mode = mode,
                decodeMs = decodeMs
            )
        }

        override fun scheduleNativeTimer(
            extensionId: String,
            generationId: Int,
            isInterval: Boolean,
            delayMs: Long,
            timerId: Int
        ): Boolean = workerManager.scheduleNativeTimer(extensionId, generationId, isInterval, delayMs, timerId)

        override fun clearNativeTimer(extensionId: String, generationId: Int, timerId: Int): Boolean =
            workerManager.clearNativeTimer(extensionId, generationId, timerId)

        override fun terminateWorker(extensionId: String, generationId: Int) {
            workerManager.terminateWorker(extensionId, generationId)
        }

        override fun notifyLowMemory(extensionId: String, generationId: Int) {
            workerManager.notifyLowMemory(extensionId, generationId)
        }

        override fun stopWorker(extensionId: String) {
            workerManager.stopWorker(extensionId)
        }

        override fun stopAll() {
            workerManager.stopAll()
        }

        override fun isWorkerRunning(extensionId: String): Boolean =
            workerManager.isWorkerRunning(extensionId)

        override fun getWorkerGeneration(extensionId: String): Int =
            workerManager.getWorkerGeneration(extensionId)

        override fun getHeapUsage(extensionId: String): Long =
            workerManager.getHeapUsage(extensionId)

        override fun configureExtensionPolicy(
            extensionId: String,
            permissionsJson: String,
            hostPatternsJson: String,
            manifestOrPath: String,
            manifestIsFile: Boolean,
            messagesOrPath: String,
            messagesIsFile: Boolean
        ) {
            configureExtensionPolicyWithBlocks(
                extensionId = extensionId,
                permissionsJson = permissionsJson,
                hostPatternsJson = hostPatternsJson,
                manifestOrPath = manifestOrPath,
                manifestIsFile = manifestIsFile,
                messagesOrPath = messagesOrPath,
                messagesIsFile = messagesIsFile,
                blockedHostPatternsJson = "[]",
                blockedPermissionsJson = "[]"
            )
        }

        override fun configureExtensionPolicyWithBlocks(
            extensionId: String,
            permissionsJson: String,
            hostPatternsJson: String,
            manifestOrPath: String,
            manifestIsFile: Boolean,
            messagesOrPath: String,
            messagesIsFile: Boolean,
            blockedHostPatternsJson: String,
            blockedPermissionsJson: String
        ) {
            workerBootExecutor.execute {
                val decodedPolicy = try {
                    Pair(
                        V8IpcPayloadCodec.decode(applicationContext, manifestOrPath, manifestIsFile),
                        V8IpcPayloadCodec.decode(applicationContext, messagesOrPath, messagesIsFile)
                    )
                } catch (err: Throwable) {
                    val reason = "V8_EXTENSION_POLICY_PAYLOAD_DECODE_FAILED: ${err.message ?: err.javaClass.simpleName}"
                    Log.e(TAG, "$reason extension=$extensionId", err)
                    runCatching {
                        hostCallback?.onConsoleLog(extensionId, 0, "error", reason)
                    }
                    return@execute
                }
                val manifest = decodedPolicy.first
                val messages = decodedPolicy.second
                val previous = cachedNativePolicies[extensionId]
                cachedNativePolicies[extensionId] = CachedNativeExtensionPolicy(
                    permissionsJson = permissionsJson,
                    hostPatternsJson = hostPatternsJson,
                    manifestJson = manifest,
                    messagesJson = messages,
                    allowedInPrivate = previous?.allowedInPrivate ?: false,
                    allowedFileSchemeAccess = previous?.allowedFileSchemeAccess ?: false,
                    blockedHostPatternsJson = blockedHostPatternsJson,
                    blockedPermissionsJson = blockedPermissionsJson
                )
                if (V8NativeBridge.isLoaded()) synchronized(lockForExtension(extensionId)) { applyCachedNativePolicy(extensionId) }
                else Log.d(TAG, "V8_POLICY_CACHED: extension=$extensionId; native V8 remains unloaded until worker demand")
            }
        }

        override fun updateExtensionPermissions(
            extensionId: String,
            permissionsJson: String,
            hostPatternsJson: String,
            allowedInPrivate: Boolean,
            allowedFileSchemeAccess: Boolean
        ) {
            updateExtensionPermissionsWithBlocks(
                extensionId = extensionId,
                permissionsJson = permissionsJson,
                hostPatternsJson = hostPatternsJson,
                allowedInPrivate = allowedInPrivate,
                allowedFileSchemeAccess = allowedFileSchemeAccess,
                blockedHostPatternsJson = "[]",
                blockedPermissionsJson = "[]"
            )
        }

        override fun updateExtensionPermissionsWithBlocks(
            extensionId: String,
            permissionsJson: String,
            hostPatternsJson: String,
            allowedInPrivate: Boolean,
            allowedFileSchemeAccess: Boolean,
            blockedHostPatternsJson: String,
            blockedPermissionsJson: String
        ) {
            workerBootExecutor.execute {
                val previous = cachedNativePolicies[extensionId]
                cachedNativePolicies[extensionId] = (previous ?: CachedNativeExtensionPolicy(
                    permissionsJson = permissionsJson,
                    hostPatternsJson = hostPatternsJson,
                    manifestJson = "{}",
                    messagesJson = "{}",
                    allowedInPrivate = allowedInPrivate,
                    allowedFileSchemeAccess = allowedFileSchemeAccess
                )).copy(
                    permissionsJson = permissionsJson,
                    hostPatternsJson = hostPatternsJson,
                    allowedInPrivate = allowedInPrivate,
                    allowedFileSchemeAccess = allowedFileSchemeAccess,
                    blockedHostPatternsJson = blockedHostPatternsJson,
                    blockedPermissionsJson = blockedPermissionsJson
                )
                if (V8NativeBridge.isLoaded()) synchronized(lockForExtension(extensionId)) { applyCachedNativePolicy(extensionId) }
                else Log.d(TAG, "V8_PERMISSION_POLICY_CACHED: extension=$extensionId; native V8 remains unloaded until worker demand")
            }
        }

        override fun clearExtensionPolicy(extensionId: String) {
            workerBootExecutor.execute {
                synchronized(lockForExtension(extensionId)) {
                    cachedNativePolicies.remove(extensionId)
                    if (V8NativeBridge.isLoaded()) V8NativeBridge.clearExtensionPolicy(extensionId)
                }
                extensionBootLocks.remove(extensionId)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Isolated :v8worker process service created (pid=${android.os.Process.myPid()})")
        val breadcrumbFile = java.io.File(applicationContext.filesDir, CRASH_BREADCRUMB_FILE)
        if (breadcrumbFile.exists()) {
            val prevCrash = runCatching { breadcrumbFile.readText() }.getOrDefault("").trim()
            if (prevCrash.isNotEmpty()) {
                Log.w(TAG, "Recovered previous :v8worker native crash breadcrumb: $prevCrash")
            }
        }
        V8NativeBridge.configureKiwiHostProcess(breadcrumbFile.absolutePath)
        V8IpcPayloadCodec.cleanupStaleFiles(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            V8NativeBridge.handleSystemMemoryPressure()
        }
    }

    override fun onDestroy() {
        runCatching {
            if (V8NativeBridge.isV8Initialized()) {
                workerManager.stopAll()
            }
        }
        runCatching { workerBootExecutor.shutdownNow() }
        hostCallback = null
        super.onDestroy()
    }
}
