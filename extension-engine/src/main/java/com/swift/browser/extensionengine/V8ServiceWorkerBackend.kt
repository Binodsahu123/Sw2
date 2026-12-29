package com.swift.browser.extensionengine

import android.content.Context
import android.util.Log
import com.swift.browser.extensionv8.RemoteV8WorkerClient
import com.swift.browser.extensionv8.V8NativeBridge
import com.swift.browser.extensionv8.V8Runtime
import com.swift.browser.extensionv8.V8WorkerBootstrap
import com.swift.browser.extensionv8.V8RuntimeConfig
import com.swift.browser.extensionv8.V8RuntimeInterface
import com.swift.browser.extensionv8.NativeV8RuntimeCoordinator
import com.swift.browser.extensionv8.withLogging
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * ServiceWorkerExecutionBackend implementation for MV3 Service Workers.
 *
 * Executes Native V8 strictly inside the isolated `:v8worker` process via [RemoteV8WorkerClient]
 * on physical Android devices (and via `V8RuntimeInterface` in Robolectric/unit tests) so
 * MV3 Service Workers never fall back to DOM WebView runtimes and `libNativeScript.so` never
 * loads into the main UI/WebView process.
 */
class V8ServiceWorkerBackend(
    private val context: Context,
    private val v8RuntimeProvider: () -> V8RuntimeInterface = { V8Runtime(context, V8RuntimeConfig()).withLogging() },
    private val useIsolatedWorkerProcess: Boolean = isAndroidDeviceRuntime()
) : ServiceWorkerExecutionBackend, MessageListener, PortConnectionListener {

    companion object {
        private const val TAG = "OrionV8"
        private const val MAX_WORKER_FETCH_BYTES = 64L * 1024L * 1024L
        // Kiwi-style OS architecture: zero size threshold — ANY disk-backed extension
        // (10 KB, 0.5 MB, 1 MB, or 50 MB) is streamed directly in native C++ inside :v8worker.
        private const val DISK_STREAM_SCRIPT_THRESHOLD_BYTES = 0L

        internal fun isAndroidDeviceRuntime(): Boolean {
            val fp = try {
                android.os.Build.FINGERPRINT
            } catch (_: Throwable) {
                null
            }
            return !fp.isNullOrBlank() && !fp.equals("robolectric", ignoreCase = true)
        }

        /**
         * Returns true when a V8 startup failure indicates the native runtime itself is
         * unavailable (missing `.so` libs, unsupported ABI, bind failure, or init failure)
         * rather than a bug inside the extension's JavaScript.
         */
        fun isNativeUnavailableFailure(reason: String?): Boolean {
            val r = reason.orEmpty()
            return r.contains("NATIVE_V8_LIBS_MISSING", ignoreCase = true) ||
                r.contains("NATIVE_V8_ABI_INVALID", ignoreCase = true) ||
                r.contains("NATIVE_V8_FAILED", ignoreCase = true) ||
                r.contains("NATIVE_V8_BIND_FAILED", ignoreCase = true) ||
                r.contains("Isolated :v8worker unavailable", ignoreCase = true) ||
                r.contains("Unable to bind isolated :v8worker", ignoreCase = true) ||
                r.contains("No usable Native V8 runtime available", ignoreCase = true) ||
                r.contains("Native V8 libraries", ignoreCase = true) ||
                r.contains("not packaged", ignoreCase = true) ||
                r.contains("Invalid property name", ignoreCase = true) ||
                r.contains("Invalid Unicode property", ignoreCase = true)
        }

        fun isGlobalNativeUnavailableReason(reason: String?): Boolean {
            val r = reason.orEmpty()
            return r.contains("NATIVE_V8_LIBS_MISSING", ignoreCase = true) ||
                r.contains("NATIVE_V8_ABI_INVALID", ignoreCase = true) ||
                r.contains("not packaged", ignoreCase = true) ||
                r.contains("Native V8 libraries", ignoreCase = true)
        }
    }

    @Volatile
    private var runtimeInstantiated: Boolean = false

    private val remoteClientHolder by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val client = RemoteV8WorkerClient(context, V8RuntimeConfig())
        client.onHostApiCall = { extensionId, generationId, apiName, requestId, payloadJson ->
            runCatching {
                handleHostApiCall(extensionId, generationId, apiName, requestId, payloadJson)
            }.onFailure { err ->
                Log.e(TAG, "Uncaught error handling host API call ext=$extensionId api=$apiName req=$requestId", err)
                recordApiDiagnostic(
                    extensionId = extensionId,
                    apiName = apiName,
                    requestId = requestId,
                    generationId = generationId,
                    success = false,
                    errorMessage = err.message ?: err.javaClass.simpleName,
                    fallbackSourceFile = "V8ServiceWorkerBackend.kt",
                    fallbackLineNumber = 94,
                    throwable = err
                )
                resolveHostCall(
                    extensionId,
                    generationId,
                    requestId,
                    "",
                    err.message ?: "HOST_API_ERROR",
                    throwable = err,
                    fallbackSourceFile = "V8ServiceWorkerBackend.kt",
                    fallbackLineNumber = 94
                )
            }
        }
        client.onConsoleLog = { extensionId, _, level, message ->
            recordWorkerConsoleEvent(extensionId, level, message)
        }
        client.onRuntimeDiagnostic = { extensionId, generationId, level, stage, sourceFile, lineNumber, code, message ->
            recordRuntimeDiagnostic(
                extensionId = extensionId,
                generationId = generationId,
                level = level,
                stage = stage,
                sourceFile = sourceFile,
                lineNumber = lineNumber,
                code = code,
                message = message
            )
        }
        client.onWorkerCrash = { extensionId, reason ->
            val breadcrumb = runCatching {
                java.io.File(context.filesDir, "v8_crash_breadcrumb.log")
                    .takeIf { it.isFile }?.readText()?.trim().orEmpty()
            }.getOrDefault("")
            val fullReason = if (breadcrumb.isNotBlank()) "$reason ($breadcrumb)" else reason
            recordWorkerConsoleEvent(extensionId, "error", "Worker crashed: $fullReason", category = "RUNTIME")
            val worker = serviceWorkerRegistry?.getWorker(extensionId)
            serviceWorkerRegistry?.terminatePendingRequests(extensionId, "V8_WORKER_PROCESS_CRASHED", worker?.workerGenerationId)
            worker?.keepaliveReasons?.clear()
            portManager?.cleanupForExtension(extensionId)
            closeWebSocketsForExtension(extensionId)
            disposeWorkerBridge(extensionId)
            if (!startingV8Extensions.contains(extensionId)) {
                onWorkerCrashListener?.invoke(extensionId, fullReason)
            }
        }
        runtimeInstantiated = true
        client
    }

    private val v8RuntimeHolder by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val rt = v8RuntimeProvider()
        rt.workerManager.onHostApiCall = { extensionId, generationId, apiName, requestId, payloadJson ->
            runCatching {
                handleHostApiCall(extensionId, generationId, apiName, requestId, payloadJson)
            }.onFailure { err ->
                Log.e(TAG, "Uncaught error handling local V8 host API call ext=$extensionId api=$apiName req=$requestId", err)
                recordApiDiagnostic(
                    extensionId = extensionId,
                    apiName = apiName,
                    requestId = requestId,
                    generationId = generationId,
                    success = false,
                    errorMessage = err.message ?: err.javaClass.simpleName,
                    fallbackSourceFile = "V8ServiceWorkerBackend.kt",
                    fallbackLineNumber = 129,
                    throwable = err
                )
                resolveHostCall(
                    extensionId,
                    generationId,
                    requestId,
                    "",
                    err.message ?: "HOST_API_ERROR",
                    throwable = err,
                    fallbackSourceFile = "V8ServiceWorkerBackend.kt",
                    fallbackLineNumber = 129
                )
            }
        }
        rt.workerManager.onConsoleLog = { extensionId, _, level, message ->
            recordWorkerConsoleEvent(extensionId, level, message)
        }
        rt.workerManager.onRuntimeDiagnostic = { extensionId, generationId, level, stage, sourceFile, lineNumber, code, message ->
            recordRuntimeDiagnostic(
                extensionId = extensionId,
                generationId = generationId,
                level = level,
                stage = stage,
                sourceFile = sourceFile,
                lineNumber = lineNumber,
                code = code,
                message = message
            )
        }
        rt.workerManager.onWorkerCrash = { extensionId, reason ->
            recordWorkerConsoleEvent(extensionId, "error", "Worker crashed: $reason", category = "RUNTIME")
            val generation = serviceWorkerRegistry?.getWorkerGeneration(extensionId) ?: 0
            // Clear NativeV8RuntimeCoordinator ownership before the higher-level lifecycle
            // manager decides whether the worker should enter restart backoff.
            if (generation > 0) {
                nativeRuntimeCoordinator.onWorkerCrashed(extensionId, generation)
            }
            val worker = serviceWorkerRegistry?.getWorker(extensionId)
            serviceWorkerRegistry?.terminatePendingRequests(extensionId, "V8_WORKER_CRASHED", generation.takeIf { it > 0 })
            worker?.keepaliveReasons?.clear()
            portManager?.cleanupForExtension(extensionId)
            closeWebSocketsForExtension(extensionId)
            disposeWorkerBridge(extensionId)
            onWorkerCrashListener?.invoke(extensionId, reason)
        }
        runtimeInstantiated = true
        rt
    }

    val v8Runtime: V8RuntimeInterface
        get() = v8RuntimeHolder

    private val nativeRuntimeCoordinator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        NativeV8RuntimeCoordinator(v8Runtime)
    }

    private fun activeConfig(): V8RuntimeConfig {
        return if (useIsolatedWorkerProcess) remoteClientHolder.config else v8Runtime.config
    }

    private data class PendingMessageBusResponse(val extensionId: String, val generationId: Int)
    private val pendingMessageBusResponses = java.util.concurrent.ConcurrentHashMap<String, PendingMessageBusResponse>()

    private val startingV8Extensions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private data class ActiveWorkerSocket(
        val socketId: String,
        val extensionId: String,
        val generationId: Int,
        val webSocket: okhttp3.WebSocket
    )
    private val activeWebSockets = java.util.concurrent.ConcurrentHashMap<String, ActiveWorkerSocket>()

    private fun closeWebSocketsForExtension(extensionId: String) {
        val norm = extensionId.lowercase().trim()
        val toClose = activeWebSockets.entries.filter { it.value.extensionId.equals(norm, ignoreCase = true) }
        for ((key, active) in toClose) {
            activeWebSockets.remove(key)
            runCatching { active.webSocket.close(1001, "Worker terminated") }
        }
    }

    fun isV8Available(): Boolean = synchronized(this) {
        if (!isRuntimeInstantiated()) return false
        return try {
            if (useIsolatedWorkerProcess) {
                val status = remoteClientHolder.backendStatus()
                status.contains("READY", ignoreCase = true) || status.contains("LOADED", ignoreCase = true)
            } else {
                v8Runtime.isV8Supported()
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun getRemoteBackendStatus(): String =
        if (useIsolatedWorkerProcess && isRuntimeInstantiated()) {
            remoteClientHolder.backendStatus()
        } else if (isRuntimeInstantiated()) {
            v8Runtime.backendStatus()
        } else {
            "NATIVE_V8_STANDBY"
        }

    fun isRuntimeInstantiated(): Boolean = runtimeInstantiated

    fun clearQuarantine(extensionId: String) {
        if (useIsolatedWorkerProcess && isRuntimeInstantiated()) {
            remoteClientHolder.clearQuarantine(extensionId)
        }
    }

    private val backendJob = SupervisorJob()
    private val backendScope = CoroutineScope(
        Dispatchers.IO + backendJob + kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
            Log.e(TAG, "Uncaught coroutine exception in V8ServiceWorkerBackend", t)
        }
    )
    // Separate OkHttp timeouts kept strictly below ServiceWorkerRegistry's 30s sweep
    // and V8WorkerBootstrap's 35s JS watchdog so network stalls fail fast with clear
    // diagnostics instead of lingering as generic REQUEST_TIMEOUT / watchdog errors.
    // OkHttp's readTimeout covers both response-header wait and stalled body reads;
    // callTimeout enforces the hard end-to-end request deadline.
    private val sharedOkHttpClient: OkHttpClient by lazy {
        ExtensionProxyAdapter.registerManagedOkHttpClient(
            ExtensionProxyAdapter.applyToOkHttpBuilder(
                OkHttpClient.Builder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .writeTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(45, TimeUnit.SECONDS)
                    .callTimeout(55, TimeUnit.SECONDS)
                    .pingInterval(15, TimeUnit.SECONDS)
            ).build()
        )
    }
    private val activeFetchCalls = java.util.concurrent.ConcurrentHashMap<String, okhttp3.Call>()
    private val clientAbortedFetchIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private var runtimeBridgeProvider: ((Any) -> Any)? = null
    private var contextAwareRuntimeBridgeProvider: ((Any, ExtensionContextType) -> Any)? = null
    private var extensionBridgeProvider: ((Any, String, ExtensionContextType) -> Any)? = null
    private var networkPermissionChecker: ((String, String, Boolean) -> Boolean)? = null
    private var webRequestAdapter: ExtensionWebRequestAdapter? = null
    private var permissionAdapter: ExtensionPermissionAdapter? = null
    private var onWorkerCrashListener: ((String, String) -> Unit)? = null
    private var eventManager: EventManager? = null
    private val workerPrivateModes = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val workerBridges = java.util.concurrent.ConcurrentHashMap<String, RuntimeBridge>()
    private val permissionChangeObserver: (String) -> Unit = { changedExtId ->
        syncExtensionPermissionsLive(changedExtId)
    }

    /** Optional hook for telemetry and Robolectric tests verifying live C++ permission pushes. */
    var onPermissionsSyncedToV8: ((String, List<String>, List<String>, Boolean, Boolean) -> Unit)? = null
    /** Optional hook for verifying live C++ blocked host pattern & API permission pushes. */
    var onBlockedPolicySyncedToV8: ((String, List<String>, List<String>) -> Unit)? = null

    var messageRouter: ExtensionMessageRouter? = null
    var messageBus: MessageBus? = null
        private set
    var portManager: PortManager? = null
        private set
    var serviceWorkerRegistry: ServiceWorkerRegistry? = null
        private set
    var wakeController: ServiceWorkerWakeController? = null
        private set
    var extensionRegistry: ExtensionRegistry? = null
        private set

    init {
        Log.i(TAG, "V8_BACKEND_CREATED: V8ServiceWorkerBackend descriptor created (V8 runtime deferred)")
    }

    fun updateBrowserDelegate(newDelegate: BrowserDelegate?) {
        for (bridge in workerBridges.values) {
            bridge.delegate = newDelegate
        }
    }

    fun setPermissionAdapter(adapter: ExtensionPermissionAdapter) {
        permissionAdapter?.removePermissionChangeListener(permissionChangeObserver)
        permissionAdapter = adapter
        adapter.addPermissionChangeListener(permissionChangeObserver)
    }

    /**
     * Pushes effective granted permissions, host patterns, Incognito flag, and `file://` flag
     * live into `:v8worker`'s native C++ `KiwiPermissionGate` without restarting the worker.
     */
    fun syncExtensionPermissionsLive(extensionId: String) {
        val cleanId = extensionId.lowercase().trim()
        if (cleanId.isBlank()) return
        val adapter = permissionAdapter ?: return
        val isPrivate = workerPrivateModes[cleanId] ?: false
        val effective = adapter.getAll(cleanId, isPrivate)
        val allowedInPrivate = adapter.isAllowedInPrivate(cleanId)
        val allowedFileScheme = adapter.isAllowedFileSchemeAccess(cleanId)
        val blockedHosts = adapter.getBlockedHostPatterns(cleanId, isPrivate)
        val blockedPerms = adapter.getBlockedApiPermissions(cleanId, isPrivate)
        val permsJson = JSONArray(effective.permissions).toString()
        val hostsJson = JSONArray(effective.origins).toString()
        val blockedHostsJson = JSONArray(blockedHosts).toString()
        val blockedPermsJson = JSONArray(blockedPerms).toString()

        if (useIsolatedWorkerProcess) {
            if (isRuntimeInstantiated()) {
                remoteClientHolder.updateExtensionPermissions(
                    extensionId = cleanId,
                    permissionsJson = permsJson,
                    hostPatternsJson = hostsJson,
                    allowedInPrivate = allowedInPrivate,
                    allowedFileSchemeAccess = allowedFileScheme,
                    blockedHostPatternsJson = blockedHostsJson,
                    blockedPermissionsJson = blockedPermsJson
                )
            }
        } else {
            V8NativeBridge.updateExtensionPermissions(
                extensionId = cleanId,
                permissionsJson = permsJson,
                hostPatternsJson = hostsJson,
                allowedInPrivate = allowedInPrivate,
                allowedFileSchemeAccess = allowedFileScheme,
                blockedHostPatternsJson = blockedHostsJson,
                blockedPermissionsJson = blockedPermsJson
            )
        }
        runCatching {
            onPermissionsSyncedToV8?.invoke(
                cleanId,
                effective.permissions,
                effective.origins,
                allowedInPrivate,
                allowedFileScheme
            )
        }
        runCatching {
            onBlockedPolicySyncedToV8?.invoke(
                cleanId,
                blockedHosts,
                blockedPerms
            )
        }
    }

    private fun resolveEffectivePolicy(
        parsedExtension: ParsedExtension,
        isPrivate: Boolean
    ): Triple<List<String>, List<String>, Pair<Boolean, Boolean>> {
        val adapter = permissionAdapter
        return if (adapter != null) {
            val effective = adapter.getAll(parsedExtension.id, isPrivate)
            // Canonical permission adapter is the single source of truth; do NOT fall back
            // to parsedExtension.permissions when the user has blocked all permissions.
            Triple(
                effective.permissions,
                effective.origins,
                adapter.isAllowedInPrivate(parsedExtension.id) to adapter.isAllowedFileSchemeAccess(parsedExtension.id)
            )
        } else {
            Triple(
                parsedExtension.permissions,
                parsedExtension.hostPermissions,
                parsedExtension.allowedInPrivate to false
            )
        }
    }

    fun setMessagingInfrastructure(
        messageBus: MessageBus,
        portManager: PortManager,
        serviceWorkerRegistry: ServiceWorkerRegistry,
        wakeController: ServiceWorkerWakeController,
        extensionRegistry: ExtensionRegistry? = null,
        eventManager: EventManager? = null,
        messageRouter: ExtensionMessageRouter? = null
    ) {
        this.messageBus = messageBus
        this.portManager = portManager
        this.serviceWorkerRegistry = serviceWorkerRegistry
        this.wakeController = wakeController
        this.extensionRegistry = extensionRegistry
        this.eventManager = eventManager
        this.messageRouter = messageRouter
        // The request registry is the authority for host-call lifetime. When a
        // request expires or its extension is removed, reject the matching V8
        // Promise instead of silently dropping it (which leaves extension popups
        // spinning forever).
        serviceWorkerRegistry.onRequestTerminated = { request, reason ->
            pendingMessageBusResponses.remove(request.requestId)
            activeFetchCalls.remove(request.requestId)?.cancel()
            val elapsedMs = (System.currentTimeMillis() - request.createdAt).coerceAtLeast(0L)
            Log.w(
                TAG,
                "REQUEST_TERMINATED ext=${request.extensionId} gen=${request.workerGeneration} api=${request.owner} req=${request.requestId} reason=$reason elapsedMs=$elapsedMs"
            )
            recordApiDiagnostic(
                extensionId = request.extensionId,
                apiName = request.owner,
                requestId = request.requestId,
                generationId = request.workerGeneration,
                success = false,
                errorMessage = reason,
                latencyMs = elapsedMs,
                explicitStage = "HOST_REQUEST_REGISTRY",
                fallbackSourceFile = "ServiceWorkerRegistry.kt",
                fallbackLineNumber = 238
            )
            resolveHostCall(
                request.extensionId,
                request.workerGeneration,
                request.requestId,
                "",
                "${reason}: ${request.owner} (requestId=${request.requestId})",
                fallbackSourceFile = "ServiceWorkerRegistry.kt",
                fallbackLineNumber = 238
            )
        }
        messageBus.registerListener(this)
        messageBus.registerPortListener(this)
    }

    override fun getBackendType(): ServiceWorkerBackendType = ServiceWorkerBackendType.V8

    private fun recordWorkerConsoleEvent(
        extensionId: String,
        level: String,
        message: String,
        category: String = "SERVICE_WORKER"
    ) {
        val normLevel = level.uppercase().let {
            when (it) {
                "ERROR", "WARN", "INFO" -> it
                else -> "INFO"
            }
        }
        val extName = extensionRegistry?.getExtension(extensionId)?.name ?: extensionId
        val apiMatch = Regex("""(?:API\s+|Error on\s+|api=)([A-Za-z][\w.]+)""")
            .find(message)
        val diagnosticName = apiMatch?.groupValues?.getOrNull(1)
            ?: if (normLevel == "ERROR") "javascript.exception" else "v8worker.$level"
        val enriched = ExtensionErrorCatalog.enrich(
            message = message,
            apiName = diagnosticName
        )
        val sourceFile = enriched.sourceFile
        val lineNumber = enriched.lineNumber
        val columnNumber = enriched.columnNumber
        val detailText = buildString {
            append("stage=").append(enriched.stage)
            if (sourceFile != null && lineNumber != null) {
                append(" source=").append(sourceFile).append(':').append(lineNumber)
                if (columnNumber != null) append(':').append(columnNumber)
            }
            append(' ').append(message)
        }
        val isError = normLevel == "ERROR"
        ExtensionDebuggerEngine.instance.recordEvent(
            ExtensionDiagnosticEvent(
                extensionId = extensionId,
                extensionName = extName,
                category = if (isError && category == "SERVICE_WORKER") "EXCEPTION" else category,
                apiOrEventName = diagnosticName,
                context = "SERVICE_WORKER",
                success = !isError,
                level = normLevel,
                errorMessage = if (isError) message else null,
                details = detailText,
                sourceFile = sourceFile,
                lineNumber = lineNumber,
                columnNumber = columnNumber,
                stage = enriched.stage,
                suggestedFix = if (isError || normLevel == "WARN") enriched.suggestedFix else null
            )
        )
    }

    private fun recordRuntimeDiagnostic(
        extensionId: String,
        generationId: Int,
        level: String,
        stage: String,
        sourceFile: String,
        lineNumber: Int,
        code: String,
        message: String,
        throwable: Throwable? = null,
        latencyMs: Long = 0L
    ) {
        val normLevel = level.uppercase().let {
            when (it) {
                "ERROR", "WARN", "INFO" -> it
                else -> "ERROR"
            }
        }
        val extName = extensionRegistry?.getExtension(extensionId)?.name ?: extensionId
        val enriched = ExtensionErrorCatalog.enrich(
            message = "$code: $message",
            apiName = code,
            explicitStage = stage,
            fallbackSourceFile = sourceFile,
            fallbackLineNumber = lineNumber.takeIf { it > 0 },
            throwable = throwable
        )
        val reqMatch = Regex("""(?:req|requestId)=([A-Za-z0-9_-]+)""").find(message)
        val category = when {
            code.contains("IPC", ignoreCase = true) || stage.contains("IPC") -> "API"
            code.contains("IDB", ignoreCase = true) -> "STORAGE"
            code.contains("SLOW", ignoreCase = true) -> "PERFORMANCE"
            normLevel == "ERROR" -> "SERVICE_WORKER"
            else -> "PERFORMANCE"
        }
        val isError = normLevel == "ERROR"
        ExtensionDebuggerEngine.instance.recordEvent(
            ExtensionDiagnosticEvent(
                extensionId = extensionId,
                extensionName = extName,
                context = "SERVICE_WORKER",
                apiOrEventName = code,
                category = category,
                level = normLevel,
                latencyMs = latencyMs.coerceAtLeast(0L),
                success = !isError,
                details = "generation=$generationId stage=${enriched.stage} source=${enriched.sourceFile ?: sourceFile}:${enriched.lineNumber ?: lineNumber} $message",
                errorMessage = if (isError) message else null,
                sourceFile = enriched.sourceFile,
                lineNumber = enriched.lineNumber,
                columnNumber = enriched.columnNumber,
                requestId = reqMatch?.groupValues?.getOrNull(1),
                stage = enriched.stage,
                suggestedFix = enriched.suggestedFix
            )
        )
    }

    internal fun recordApiDiagnostic(
        extensionId: String,
        apiName: String,
        requestId: String,
        generationId: Int,
        success: Boolean,
        errorMessage: String? = null,
        latencyMs: Long = 0L,
        explicitStage: String? = null,
        fallbackSourceFile: String? = null,
        fallbackLineNumber: Int? = null,
        throwable: Throwable? = null
    ) {
        val error = errorMessage?.takeIf { it.isNotBlank() }
        val normalizedApiName = apiName.ifBlank { "unknown" }
        val isExpectedNoReceiver = !success &&
            ExtensionErrorCatalog.isExpectedMissingReceiverProbe(normalizedApiName, error)
        val extName = extensionRegistry?.getExtension(extensionId)?.name ?: extensionId
        val enriched = if ((!success || error != null) && !isExpectedNoReceiver) {
            ExtensionErrorCatalog.enrich(
                message = error.orEmpty(),
                apiName = normalizedApiName,
                explicitStage = explicitStage,
                fallbackSourceFile = fallbackSourceFile ?: "V8ServiceWorkerBackend.kt",
                fallbackLineNumber = fallbackLineNumber,
                throwable = throwable
            )
        } else null
        val sourceFile = enriched?.sourceFile
        val lineNumber = enriched?.lineNumber
        val columnNumber = enriched?.columnNumber
        ExtensionDebuggerEngine.instance.recordEvent(
            ExtensionDiagnosticEvent(
                extensionId = extensionId,
                extensionName = extName,
                category = if (!isExpectedNoReceiver &&
                    (error?.contains("PERMISSION", ignoreCase = true) == true ||
                        error?.contains("NOT_ALLOWED", ignoreCase = true) == true)
                ) "PERMISSION" else "API",
                apiOrEventName = normalizedApiName,
                context = "SERVICE_WORKER",
                level = if (success || isExpectedNoReceiver) "INFO" else "ERROR",
                latencyMs = latencyMs.coerceAtLeast(0L),
                success = success || isExpectedNoReceiver,
                details = buildString {
                    append("requestId=").append(requestId)
                    append(" generation=").append(generationId)
                    if (isExpectedNoReceiver) {
                        append(" stage=HOST_API_DISPATCH status=NO_RECEIVER")
                    } else {
                        if (enriched != null) append(" stage=").append(enriched.stage)
                        if (sourceFile != null && lineNumber != null) {
                            append(" source=").append(sourceFile).append(':').append(lineNumber)
                            if (columnNumber != null) append(':').append(columnNumber)
                        }
                        if (error != null) append(" error=").append(error)
                    }
                },
                errorMessage = if (isExpectedNoReceiver) null else error,
                sourceFile = sourceFile,
                lineNumber = lineNumber,
                columnNumber = columnNumber,
                requestId = requestId,
                stage = if (isExpectedNoReceiver) "HOST_API_DISPATCH" else enriched?.stage,
                suggestedFix = if (isExpectedNoReceiver) null else enriched?.suggestedFix
            )
        )
    }

    private fun failV8Startup(
        extensionId: String,
        reason: String,
        onStartupResult: (WorkerStartupResult, String?) -> Unit
    ) {
        Log.e(TAG, "V8_WORKER_FAILED: Extension $extensionId failed to start in V8: $reason")
        recordWorkerConsoleEvent(extensionId, "error", "Startup failed: $reason", category = "RUNTIME")
        onStartupResult(WorkerStartupResult.FAILED, reason)
    }

    override fun startWorker(
        parsedExtension: ParsedExtension,
        scriptPath: String,
        generationId: Int,
        bootstrapScript: String,
        isPrivate: Boolean,
        onStartupResult: (WorkerStartupResult, String?) -> Unit
    ) {
        Log.i(TAG, "V8_WORKER_REQUEST: Extension ${parsedExtension.id} requested V8 worker start (isolatedProcess=$useIsolatedWorkerProcess)")
        val hasServiceWorkerEntry = parsedExtension.isServiceWorker || parsedExtension.backgroundSpec.serviceWorker.isNotBlank()
        if (parsedExtension.manifestVersion < 3 || !hasServiceWorkerEntry) {
            failV8Startup(
                extensionId = parsedExtension.id,
                reason = "Native V8 runtime is restricted strictly to MV3 Service Workers",
                onStartupResult = onStartupResult
            )
            return
        }

        val extensionId = parsedExtension.id
        ExtensionContextMenusAdapter.onWorkerGenerationStarted(extensionId, generationId)
        if (useIsolatedWorkerProcess) {
            backendScope.launch {
                try {
                    val remote = remoteClientHolder
                    if (remote.isQuarantined(extensionId)) {
                        failV8Startup(
                            extensionId = extensionId,
                            reason = "V8_CIRCUIT_BREAKER_QUARANTINED: Extension $extensionId quarantined after repeated :v8worker crashes",
                            onStartupResult = onStartupResult
                        )
                        return@launch
                    }
                    if (!remote.ensureReady()) {
                        val detailed = remote.getLastFailureReason()
                            ?.takeIf { it.isNotBlank() }
                            ?: "Isolated :v8worker unavailable (${remote.backendStatus()})"
                        failV8Startup(
                            extensionId = extensionId,
                            reason = detailed,
                            onStartupResult = onStartupResult
                        )
                        return@launch
                    }

                    workerPrivateModes[extensionId] = isPrivate
                    val isModule = parsedExtension.backgroundSpec.type.equals("module", ignoreCase = true)
                    val diskEntry = resolveDiskScriptFile(parsedExtension, scriptPath)
                    val effectiveScriptPath = diskEntry?.first ?: scriptPath
                    val scriptContent: String
                    val moduleSourcesBlob: String
                    if (isModule) {
                        if (diskEntry != null) {
                            scriptContent = ""
                            moduleSourcesBlob = ""
                        } else {
                            scriptContent = loadExtensionScript(parsedExtension, scriptPath)
                            moduleSourcesBlob = buildModuleSourcesBlob(parsedExtension, scriptPath, scriptContent)
                        }
                    } else {
                        moduleSourcesBlob = ""
                        scriptContent = if (shouldStreamScriptFromDisk(diskEntry)) {
                            ""
                        } else {
                            loadExtensionScript(parsedExtension, scriptPath)
                        }
                    }
                    val extDir = ExtensionDirectoryResolver.getExtensionDir(context, parsedExtension.id, parsedExtension.name)
                    val messagesJson = runCatching {
                        ExtensionLocaleResolver.loadMessagesJson(extDir, parsedExtension.defaultLocale)
                    }.getOrDefault("{}")
                    val localizedManifestJson = ExtensionLocaleResolver.resolveManifestJson(
                        manifestJson = parsedExtension.manifestJson,
                        messagesJson = messagesJson
                    )
                    val extensionRootPath = extDir.canonicalPath
                    val (effectivePerms, effectiveHosts, accessFlags) = resolveEffectivePolicy(parsedExtension, isPrivate)
                    val permissionsJson = JSONArray(effectivePerms).toString()
                    val hostPatternsJson = JSONArray(effectiveHosts).toString()
                    val blockedHostsJson = JSONArray(
                        permissionAdapter?.getBlockedHostPatterns(extensionId, isPrivate).orEmpty()
                    ).toString()
                    val blockedPermsJson = JSONArray(
                        permissionAdapter?.getBlockedApiPermissions(extensionId, isPrivate).orEmpty()
                    ).toString()
                    val workerBootstrap = V8WorkerBootstrap.buildDefaultBootstrapScript(
                        extensionId = extensionId,
                        manifestJson = localizedManifestJson,
                        messagesJson = messagesJson,
                        grantedPermissionsJson = permissionsJson
                    )
                    remote.configureExtensionPolicy(
                        extensionId = extensionId,
                        permissionsJson = permissionsJson,
                        hostPatternsJson = hostPatternsJson,
                        manifestJson = localizedManifestJson,
                        messagesJson = messagesJson,
                        blockedHostPatternsJson = blockedHostsJson,
                        blockedPermissionsJson = blockedPermsJson
                    )
                    remote.updateExtensionPermissions(
                        extensionId = extensionId,
                        permissionsJson = permissionsJson,
                        hostPatternsJson = hostPatternsJson,
                        allowedInPrivate = accessFlags.first,
                        allowedFileSchemeAccess = accessFlags.second,
                        blockedHostPatternsJson = blockedHostsJson,
                        blockedPermissionsJson = blockedPermsJson
                    )

                    Log.i(TAG, "V8_WORKER_START: Launching isolated :v8worker isolate for extension $extensionId (gen=$generationId)")
                    startingV8Extensions.add(extensionId)
                    remote.startWorker(
                        extensionId = extensionId,
                        scriptPath = effectiveScriptPath,
                        generationId = generationId,
                        bootstrapScript = workerBootstrap,
                        scriptContent = scriptContent,
                        isModule = isModule,
                        isPrivate = isPrivate,
                        moduleSourcesBlob = moduleSourcesBlob,
                        extensionRootPath = extensionRootPath
                    ) { success, errorMsg ->
                        startingV8Extensions.remove(extensionId)
                        if (success) {
                            Log.i(TAG, "V8_WORKER_READY: Extension $extensionId worker ready in isolated :v8worker")
                            recordWorkerConsoleEvent(extensionId, "info", "V8 Service Worker started (gen=$generationId)")
                            onStartupResult(WorkerStartupResult.SUCCESS, null)
                        } else {
                            failV8Startup(
                                extensionId = extensionId,
                                reason = "Isolated :v8worker startup failed (${errorMsg ?: "unknown"})",
                                onStartupResult = onStartupResult
                            )
                        }
                    }
                } catch (t: Throwable) {
                    startingV8Extensions.remove(extensionId)
                    failV8Startup(
                        extensionId = extensionId,
                        reason = "Isolated :v8worker exception (${t.message})",
                        onStartupResult = onStartupResult
                    )
                }
            }
            return
        }

        val runtimeResult = try {
            nativeRuntimeCoordinator.ensureWorkerRuntime(
                parsedExtension.id,
                generationId
            )
        } catch (t: Throwable) {
            Result.failure(t)
        }
        if (runtimeResult.isFailure) {
            val failureReason = runtimeResult.exceptionOrNull()?.message ?: v8Runtime.backendStatus()
            failV8Startup(
                extensionId = extensionId,
                reason = "No usable Native V8 runtime available ($failureReason)",
                onStartupResult = onStartupResult
            )
            return
        }

        workerPrivateModes[extensionId] = isPrivate
        val requestedModule = parsedExtension.backgroundSpec.type.equals("module", ignoreCase = true)

        try {
            val isModule = requestedModule
            val diskEntry = resolveDiskScriptFile(parsedExtension, scriptPath)
            val effectiveScriptPath = diskEntry?.first ?: scriptPath
            val scriptContent: String
            val moduleSourcesBlob: String
            if (isModule) {
                if (diskEntry != null) {
                    scriptContent = ""
                    moduleSourcesBlob = ""
                } else {
                    val rawScriptContent = loadExtensionScript(parsedExtension, scriptPath)
                    scriptContent = rawScriptContent
                    moduleSourcesBlob = buildModuleSourcesBlob(parsedExtension, scriptPath, rawScriptContent)
                }
            } else {
                moduleSourcesBlob = ""
                scriptContent = if (shouldStreamScriptFromDisk(diskEntry)) {
                    ""
                } else {
                    loadExtensionScript(parsedExtension, scriptPath)
                }
            }
            val extDir = ExtensionDirectoryResolver.getExtensionDir(context, parsedExtension.id, parsedExtension.name)
            val messagesJson = runCatching {
                ExtensionLocaleResolver.loadMessagesJson(extDir, parsedExtension.defaultLocale)
            }.getOrDefault("{}")
            val localizedManifestJson = ExtensionLocaleResolver.resolveManifestJson(
                manifestJson = parsedExtension.manifestJson,
                messagesJson = messagesJson
            )

            Log.i(TAG, "V8_WORKER_START: Launching V8 isolate for extension $extensionId (gen=$generationId)")
            val extensionRootPath = extDir.canonicalPath
            val (effectivePerms, effectiveHosts, accessFlags) = resolveEffectivePolicy(parsedExtension, isPrivate)
            val permissionsJson = JSONArray(effectivePerms).toString()
            val hostPatternsJson = JSONArray(effectiveHosts).toString()
            val blockedHostsJson = JSONArray(
                permissionAdapter?.getBlockedHostPatterns(extensionId, isPrivate).orEmpty()
            ).toString()
            val blockedPermsJson = JSONArray(
                permissionAdapter?.getBlockedApiPermissions(extensionId, isPrivate).orEmpty()
            ).toString()
            val workerBootstrap = V8WorkerBootstrap.buildDefaultBootstrapScript(
                extensionId = extensionId,
                manifestJson = localizedManifestJson,
                messagesJson = messagesJson,
                grantedPermissionsJson = permissionsJson
            )
            V8NativeBridge.configureExtensionPolicy(
                extensionId = extensionId,
                permissionsJson = permissionsJson,
                hostPatternsJson = hostPatternsJson,
                manifestJson = localizedManifestJson,
                messagesJson = messagesJson,
                blockedHostPatternsJson = blockedHostsJson,
                blockedPermissionsJson = blockedPermsJson
            )
            V8NativeBridge.updateExtensionPermissions(
                extensionId = extensionId,
                permissionsJson = permissionsJson,
                hostPatternsJson = hostPatternsJson,
                allowedInPrivate = accessFlags.first,
                allowedFileSchemeAccess = accessFlags.second,
                blockedHostPatternsJson = blockedHostsJson,
                blockedPermissionsJson = blockedPermsJson
            )
            v8Runtime.workerManager.startWorker(
                extensionId = extensionId,
                scriptPath = effectiveScriptPath,
                generationId = generationId,
                bootstrapScript = workerBootstrap,
                scriptContent = scriptContent,
                isModule = isModule,
                isPrivate = isPrivate,
                moduleSourcesBlob = moduleSourcesBlob,
                extensionRootPath = extensionRootPath,
                onStartupResult = { success, errorMsg ->
                    if (success) {
                        Log.i(TAG, "V8_WORKER_READY: Extension $extensionId worker successfully started and ready in V8 isolate")
                        onStartupResult(WorkerStartupResult.SUCCESS, null)
                    } else {
                        failV8Startup(
                            extensionId = extensionId,
                            reason = errorMsg ?: "V8 worker startup failed",
                            onStartupResult = onStartupResult
                        )
                    }
                }
            )
        } catch (t: Throwable) {
            failV8Startup(
                extensionId = extensionId,
                reason = t.message ?: "Failed to prepare V8 worker script",
                onStartupResult = onStartupResult
            )
        }
    }

    override fun evaluateEvent(
        extensionId: String,
        generationId: Int,
        eventName: String,
        payload: Any?,
        callback: ((Boolean) -> Unit)?
    ) {
        if (!isRuntimeInstantiated()) {
            callback?.invoke(false)
            return
        }
        try {
            if (useIsolatedWorkerProcess) {
                remoteClientHolder.evaluateEvent(
                    extensionId = extensionId,
                    generationId = generationId,
                    eventName = eventName,
                    payload = payload,
                    callback = callback
                )
            } else {
                v8Runtime.workerManager.evaluateEvent(
                    extensionId = extensionId,
                    generationId = generationId,
                    eventName = eventName,
                    payload = payload,
                    callback = callback
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "V8_EVAL_EVENT_ERROR: evaluateEvent failed for $extensionId/$eventName", t)
            recordRuntimeDiagnostic(
                extensionId = extensionId,
                generationId = generationId,
                level = "ERROR",
                stage = "V8_EVENT_DISPATCH",
                sourceFile = "V8ServiceWorkerBackend.kt",
                lineNumber = 824,
                code = "V8_EVAL_EVENT_ERROR",
                message = "evaluateEvent($eventName) failed: ${t.message ?: t.javaClass.simpleName}",
                throwable = t
            )
            callback?.invoke(false)
        }
    }

    private fun disposeWorkerBridge(extensionId: String) {
        val cleanId = extensionId.lowercase().trim()
        workerBridges.remove(cleanId)?.let { bridge ->
            runCatching { bridge.dispose() }
        }
    }

    private fun disposeAllWorkerBridges() {
        val bridges = workerBridges.values.toList()
        workerBridges.clear()
        bridges.forEach { bridge -> runCatching { bridge.dispose() } }
    }

    override fun stopWorker(extensionId: String) {
        startingV8Extensions.remove(extensionId)
        workerPrivateModes.remove(extensionId)
        disposeWorkerBridge(extensionId)
        val worker = serviceWorkerRegistry?.getWorker(extensionId)
        worker?.keepaliveReasons?.clear()
        portManager?.cleanupForExtension(extensionId)
        if (isRuntimeInstantiated()) {
            if (useIsolatedWorkerProcess) {
                remoteClientHolder.stopWorker(extensionId)
            } else {
                val generation = serviceWorkerRegistry?.getWorkerGeneration(extensionId) ?: 0
                nativeRuntimeCoordinator.onWorkerStopped(extensionId, generation)
                v8Runtime.workerManager.stopWorker(extensionId)
            }
        }
    }

    override fun notifyLowMemory(extensionId: String) {
        if (!isRuntimeInstantiated()) return
        val generation = serviceWorkerRegistry?.getWorkerGeneration(extensionId) ?: 0
        if (useIsolatedWorkerProcess) {
            remoteClientHolder.notifyLowMemory(extensionId, generation)
        } else {
            v8Runtime.workerManager.notifyLowMemory(extensionId, generation)
        }
    }

    override fun stopAll() {
        startingV8Extensions.clear()
        workerPrivateModes.clear()
        disposeAllWorkerBridges()
        if (isRuntimeInstantiated()) {
            if (useIsolatedWorkerProcess) {
                remoteClientHolder.stopAll()
            } else {
                v8Runtime.workerManager.stopAll()
            }
        }
    }

    /** Releases backend-owned asynchronous bridge work without forcing Native V8 to load. */
    fun shutdown() {
        backendJob.cancelChildren()
        startingV8Extensions.clear()
        workerPrivateModes.clear()
        disposeAllWorkerBridges()
        if (isRuntimeInstantiated()) {
            if (useIsolatedWorkerProcess) {
                runCatching { remoteClientHolder.shutdown() }
            } else {
                runCatching { v8Runtime.workerManager.stopAll() }
            }
        }
        runCatching { messageBus?.unregisterListener(this) }
        runCatching { messageBus?.unregisterPortListener(this) }
    }

    override fun isWorkerRunning(extensionId: String): Boolean {
        if (!isRuntimeInstantiated()) return false
        return if (useIsolatedWorkerProcess) {
            remoteClientHolder.isWorkerRunning(extensionId)
        } else {
            v8Runtime.workerManager.isWorkerRunning(extensionId)
        }
    }

    override fun getWorkerGeneration(extensionId: String): Int {
        if (!isRuntimeInstantiated()) return 0
        return if (useIsolatedWorkerProcess) {
            remoteClientHolder.getWorkerGeneration(extensionId)
        } else {
            v8Runtime.workerManager.getWorkerGeneration(extensionId)
        }
    }

    override fun setRuntimeBridgeProvider(provider: (Any) -> Any) {
        this.runtimeBridgeProvider = provider
    }

    override fun setContextAwareRuntimeBridgeProvider(provider: (Any, ExtensionContextType) -> Any) {
        this.contextAwareRuntimeBridgeProvider = provider
    }

    fun setExtensionBridgeProvider(provider: (Any, String, ExtensionContextType) -> Any) {
        this.extensionBridgeProvider = provider
    }

    override fun setNetworkPermissionChecker(checker: (String, String, Boolean) -> Boolean) {
        this.networkPermissionChecker = checker
    }

    /** Connects the real V8 fetch executor to the existing DNR/WebRequest pipeline. */
    fun setWebRequestAdapter(adapter: ExtensionWebRequestAdapter) {
        this.webRequestAdapter = adapter
    }

    private fun applyHeaderRules(
        original: Map<String, String>,
        rules: List<DnrHeader>
    ): MutableMap<String, String> {
        val result = original.toMutableMap()
        for (rule in rules) {
            val existingKey = result.keys.firstOrNull { it.equals(rule.header, ignoreCase = true) }
            when (rule.operation.lowercase()) {
                "remove" -> if (existingKey != null) result.remove(existingKey)
                "set" -> {
                    if (existingKey != null) result.remove(existingKey)
                    result[rule.header] = rule.value.orEmpty()
                }
                "append" -> {
                    val value = rule.value.orEmpty()
                    if (existingKey == null) result[rule.header] = value
                    else result[existingKey] = listOf(result[existingKey].orEmpty(), value).filter { it.isNotEmpty() }.joinToString(", ")
                }
            }
        }
        return result
    }

    private fun headersToJson(headers: Map<String, String>, field: String): JSONObject {
        val array = JSONArray()
        headers.forEach { (name, value) ->
            array.put(JSONObject().put("name", name).put("value", value))
        }
        return JSONObject().put(field, array)
    }

    override fun setOnWorkerCrashListener(listener: ((String, String) -> Unit)?) {
        this.onWorkerCrashListener = listener
    }

    // MessageListener implementation for incoming extension messages
    override fun onStructuredMessageReceived(
        sender: ExtensionSender,
        message: JSONObject,
        callbackId: String?,
        targetTabId: String?
    ) {
        dispatchIncomingRuntimeMessage(
            structuredSender = sender,
            extensionId = sender.extensionId,
            senderTabId = sender.tabId,
            message = message,
            callbackId = callbackId,
            targetTabId = targetTabId
        )
    }

    override fun onMessageReceived(
        extensionId: String,
        senderTabId: String?,
        message: JSONObject,
        callbackId: String?,
        targetTabId: String?
    ) {
        dispatchIncomingRuntimeMessage(
            structuredSender = null,
            extensionId = extensionId,
            senderTabId = senderTabId,
            message = message,
            callbackId = callbackId,
            targetTabId = targetTabId
        )
    }

    private fun dispatchIncomingRuntimeMessage(
        structuredSender: ExtensionSender?,
        extensionId: String,
        senderTabId: String?,
        message: JSONObject,
        callbackId: String?,
        targetTabId: String?
    ) {
        val targetExtId = message.optString("__targetExtensionId__", message.optString("__targetExtensionId", extensionId)).lowercase().trim()
        val explicitTargetTabId = targetTabId
            ?: message.optString("__targetTabId__", "").takeIf { it.isNotBlank() }
            ?: message.optString("__targetTabId", "").takeIf { it.isNotBlank() }
        val explicitTargetContextId = message.optString("__targetContextId__", "").trim()
        val explicitTargetContextType = message.optString("__targetContextType__", "").trim()
        // Tab-targeted messages (tabs.sendMessage) belong to content scripts, never the background SW.
        if (explicitTargetTabId != null || explicitTargetContextType == ExtensionContextType.CONTENT_SCRIPT.name) {
            return
        }
        // A Client.postMessage target is an extension page/offscreen document. It
        // must not be re-dispatched to the background worker that originated it.
        if (explicitTargetContextId.isNotBlank() && explicitTargetContextId != "sw_$targetExtId") return
        // Chrome runtime.sendMessage from a Service Worker never echoes back to the same Service Worker.
        if (structuredSender != null &&
            explicitTargetContextType.isBlank() &&
            explicitTargetContextId.isBlank() &&
            structuredSender.extensionId.equals(targetExtId, ignoreCase = true) &&
            structuredSender.contextType == ExtensionContextType.SERVICE_WORKER
        ) {
            return
        }
        val unwrappedMessage = if (message.has("__payload__")) {
            message.opt("__payload__")
        } else if (message.has("__payload")) {
            message.opt("__payload")
        } else {
            message
        }
        val deliveredMessage = if (unwrappedMessage is JSONObject &&
            unwrappedMessage.optBoolean("__is_wrapped__", false) &&
            unwrappedMessage.has("value")
        ) {
            unwrappedMessage.opt("value")
        } else {
            unwrappedMessage
        }
        val effectiveSenderId = structuredSender?.extensionId?.takeIf { it.isNotBlank() }
            ?: message.optString("__senderExtensionId__", message.optString("__senderExtensionId", targetExtId))
        val senderJson = buildRuntimeSenderJson(
            structuredSender = structuredSender,
            effectiveSenderId = effectiveSenderId,
            senderTabId = senderTabId,
            message = message
        )
        val payload = JSONObject().apply {
            put("message", deliveredMessage)
            put("callbackId", callbackId)
            put("sender", senderJson)
            val gen = message.optString("__targetGenerationId__", message.optString("__targetGenerationId", ""))
            if (gen.isNotBlank()) put("targetGenerationId", gen)
        }
        if (!isWorkerRunning(targetExtId)) {
            wakeController?.wakeAndExecute(
                targetExtId,
                QueuedServiceWorkerEvent(
                    eventId = callbackId ?: "msg_${System.currentTimeMillis()}",
                    eventName = "runtime.onMessage",
                    payload = payload
                )
            )
            return
        }
        val worker = serviceWorkerRegistry?.getWorker(targetExtId) ?: return
        val genId = worker.workerGenerationId
        if (callbackId != null) {
            worker.addKeepalive("MESSAGE_RESPONSE", callbackId)
        }
        evaluateEvent(targetExtId, genId, "runtime.onMessage", payload)
    }

    private fun buildRuntimeSenderJson(
        structuredSender: ExtensionSender?,
        effectiveSenderId: String,
        senderTabId: String?,
        message: JSONObject
    ): JSONObject {
        val rawEmbedded = message.optJSONObject("__sender__")
        val json = when {
            structuredSender != null -> structuredSender.toJSONObject()
            rawEmbedded != null -> JSONObject(rawEmbedded.toString())
            else -> JSONObject()
        }
        json.put("id", effectiveSenderId)
        if (!json.has("frameId")) {
            json.put("frameId", structuredSender?.frameId ?: rawEmbedded?.optInt("frameId", 0) ?: 0)
        }

        val currentUrl = json.optString("url", "").trim().takeIf { it.isNotBlank() && it != "about:blank" }
        val parsedExt = currentUrl?.let { com.swift.browser.extensionengine.origin.ExtensionUrl.parseExtensionUrl(it) }
        var canonicalUrl = if (parsedExt != null && parsedExt.isWebViewUrl && currentUrl != null) {
            val suffixIdx = currentUrl.indexOfAny(charArrayOf('?', '#'))
            if (suffixIdx >= 0) parsedExt.canonicalUrl + currentUrl.substring(suffixIdx) else parsedExt.canonicalUrl
        } else {
            currentUrl
        }

        val effectiveSenderTabId = structuredSender?.tabId
            ?: senderTabId?.takeIf { it.isNotBlank() }
            ?: message.optString("__senderTabId__", "").takeIf { it.isNotBlank() }
        val ctxTypeName = json.optString("contextType", structuredSender?.contextType?.name ?: "")

        if (canonicalUrl == null && effectiveSenderTabId == null) {
            val cleanSenderId = effectiveSenderId.lowercase().trim()
            canonicalUrl = if (ctxTypeName == ExtensionContextType.SERVICE_WORKER.name) {
                val swPath = extensionRegistry?.getExtension(cleanSenderId)?.backgroundSpec?.serviceWorker
                    ?.trim()?.removePrefix("/")?.ifBlank { "background.js" } ?: "background.js"
                "chrome-extension://$cleanSenderId/$swPath"
            } else {
                "chrome-extension://$cleanSenderId/"
            }
        }
        if (canonicalUrl != null) {
            json.put("url", canonicalUrl)
            val currentOrigin = json.optString("origin", "").trim().takeIf { it.isNotBlank() && it != "about:blank" }
            val resolvedOrigin = when {
                currentOrigin != null && !currentOrigin.contains(com.swift.browser.extensionengine.origin.ExtensionUrl.WEBVIEW_HOST_SUFFIX) -> currentOrigin
                else -> com.swift.browser.extensionengine.origin.ExtensionUrl.extractOrigin(canonicalUrl)
            }
            if (!resolvedOrigin.isNullOrBlank()) {
                json.put("origin", resolvedOrigin)
            }
        }
        if (effectiveSenderTabId != null) {
            val tabObj = json.optJSONObject("tab") ?: JSONObject().apply {
                put("id", TabIdMapper.getIntId(effectiveSenderTabId))
                put("windowId", structuredSender?.windowId?.toIntOrNull() ?: 1)
            }
            if (canonicalUrl != null && !tabObj.has("url")) {
                tabObj.put("url", canonicalUrl)
            }
            json.put("tab", tabObj)
        }
        return json
    }

    override fun onResponseReceived(extensionId: String, callbackId: String, response: Any) {
        if (!isRuntimeInstantiated()) return
        val fallbackOwner = pendingMessageBusResponses.remove(callbackId)
        if (fallbackOwner != null) {
            val fallbackJson = when (response) {
                is JSONObject, is JSONArray -> response.toString()
                is String -> JSONObject.quote(response)
                is Number, is Boolean -> response.toString()
                null -> "null"
                else -> JSONObject.wrap(response)?.toString() ?: "null"
            }
            resolveHostCall(fallbackOwner.extensionId, fallbackOwner.generationId, callbackId, fallbackJson, "")
            return
        }
        val worker = serviceWorkerRegistry?.getWorker(extensionId)
        val genId = worker?.workerGenerationId ?: 1
        worker?.removeKeepalive(callbackId)
        val responseJson = when (response) {
            is JSONObject, is JSONArray -> response.toString()
            else -> JSONObject().put("response", response).toString()
        }
        resolveHostCall(
            extensionId = extensionId,
            generationId = genId,
            requestId = callbackId,
            resultJson = responseJson,
            errorMsg = ""
        )
    }

    private fun isSelfOriginatedWorkerUiPort(
        channelId: String,
        targetExtensionId: String?,
        targetContextType: ExtensionContextType?
    ): Boolean {
        if (targetContextType != null || targetExtensionId.isNullOrBlank()) return false
        val conn = portManager?.registry?.get(channelId) ?: return false
        return conn.sender?.contextType == ExtensionContextType.SERVICE_WORKER &&
            conn.senderId.equals(targetExtensionId, ignoreCase = true) &&
            conn.targetId.equals(targetExtensionId, ignoreCase = true)
    }

    // PortConnectionListener implementation for incoming port connections and messages
    override fun onPortConnect(
        extensionId: String,
        channelId: String,
        portName: String,
        senderId: String,
        targetContextType: ExtensionContextType?,
        targetTabId: String?,
        targetFrameId: Int?,
        targetDocumentId: String?
    ) {
        if (targetContextType != null &&
            targetContextType != ExtensionContextType.SERVICE_WORKER &&
            targetContextType != ExtensionContextType.BACKGROUND
        ) {
            return
        }
        if (isSelfOriginatedWorkerUiPort(channelId, extensionId, targetContextType)) {
            return
        }
        val conn = portManager?.registry?.get(channelId)
        val senderJson = conn?.sender?.toJSONObject() ?: JSONObject().apply {
            put("id", senderId)
            if (targetTabId != null) {
                put("tabId", targetTabId)
                put("tab", JSONObject().apply {
                    put("id", TabIdMapper.getIntId(targetTabId))
                    put("windowId", 1)
                })
            }
            if (targetFrameId != null) put("frameId", targetFrameId)
            if (!targetDocumentId.isNullOrBlank()) put("documentId", targetDocumentId)
        }
        val connectEventName = when {
            conn?.sender?.contextType == ExtensionContextType.USER_SCRIPT -> "runtime.onUserScriptConnect"
            !senderId.equals(extensionId, ignoreCase = true) -> "runtime.onConnectExternal"
            else -> "runtime.onConnect"
        }
        if (!isWorkerRunning(extensionId)) {
            val wake = wakeController
            if (wake != null) {
                val payload = JSONObject().apply {
                    put("channelId", channelId)
                    put("name", portName)
                    put("sender", senderJson)
                }
                wake.wakeAndExecute(
                    extensionId,
                    QueuedServiceWorkerEvent(
                        eventId = "port_connect_$channelId",
                        eventName = connectEventName,
                        payload = payload
                    )
                )
            }
            return
        }
        val worker = serviceWorkerRegistry?.getWorker(extensionId) ?: return
        val genId = worker.workerGenerationId
        worker.addKeepalive("PORT_CONNECTION", channelId)
        val payload = JSONObject().apply {
            put("channelId", channelId)
            put("name", portName)
            put("sender", senderJson)
        }
        evaluateEvent(extensionId, genId, connectEventName, payload)
    }

    override fun onPortMessage(
        channelId: String,
        message: JSONObject,
        targetExtensionId: String?,
        targetContextType: ExtensionContextType?,
        targetTabId: String?,
        targetFrameId: Int?,
        targetDocumentId: String?
    ) {
        if (targetContextType != null &&
            targetContextType != ExtensionContextType.SERVICE_WORKER &&
            targetContextType != ExtensionContextType.BACKGROUND
        ) {
            return
        }
        if (isSelfOriginatedWorkerUiPort(channelId, targetExtensionId, targetContextType)) {
            return
        }
        val extId = targetExtensionId ?: return
        if (!isWorkerRunning(extId)) {
            val wake = wakeController
            if (wake != null) {
                val payload = JSONObject().apply {
                    put("channelId", channelId)
                    put("message", message)
                }
                wake.wakeAndExecute(
                    extId,
                    QueuedServiceWorkerEvent(
                        eventId = "port_msg_${System.nanoTime()}",
                        eventName = "port.onMessage",
                        payload = payload
                    )
                )
            }
            return
        }
        val worker = serviceWorkerRegistry?.getWorker(extId) ?: return
        val genId = worker.workerGenerationId
        val payload = JSONObject().apply {
            put("channelId", channelId)
            put("message", message)
        }
        evaluateEvent(extId, genId, "port.onMessage", payload)
    }

    override fun onPortDisconnect(
        channelId: String,
        targetExtensionId: String?,
        targetContextType: ExtensionContextType?,
        targetTabId: String?,
        targetFrameId: Int?,
        targetDocumentId: String?
    ) {
        if (targetContextType != null &&
            targetContextType != ExtensionContextType.SERVICE_WORKER &&
            targetContextType != ExtensionContextType.BACKGROUND
        ) {
            return
        }
        if (isSelfOriginatedWorkerUiPort(channelId, targetExtensionId, targetContextType)) {
            return
        }
        val extId = targetExtensionId ?: return
        val worker = serviceWorkerRegistry?.getWorker(extId)
        worker?.removeKeepalive(channelId)
        if (isWorkerRunning(extId)) {
            val genId = worker?.workerGenerationId ?: 1
            val payload = JSONObject().apply {
                put("channelId", channelId)
            }
            evaluateEvent(extId, genId, "port.onDisconnect", payload)
        }
    }

    /** Maps sensitive event families to the Chrome permission required to observe them. */
    private fun requiredEventPermission(eventName: String): String? {
        return when {
            eventName.startsWith("bookmarks.") -> "bookmarks"
            eventName.startsWith("history.") -> "history"
            eventName.startsWith("downloads.") -> "downloads"
            eventName.startsWith("cookies.") -> "cookies"
            eventName.startsWith("webRequest.") -> "webRequest"
            eventName.startsWith("declarativeNetRequest.") -> "declarativeNetRequest"
            eventName.startsWith("management.") -> "management"
            eventName.startsWith("notifications.") -> "notifications"
            eventName.startsWith("idle.") -> "idle"
            eventName.startsWith("sessions.") -> "sessions"
            eventName.startsWith("tabGroups.") -> "tabGroups"
            eventName.startsWith("topSites.") -> "topSites"
            eventName.startsWith("commands.") -> null
            eventName.startsWith("tts.") -> "tts"
            eventName.startsWith("omnibox.") -> null
            eventName.startsWith("tabs.") -> null
            eventName.startsWith("windows.") -> null
            eventName.startsWith("runtime.") -> null
            eventName.startsWith("storage.") -> "storage"
            eventName.startsWith("action.") || eventName.startsWith("browserAction.") || eventName.startsWith("pageAction.") -> null
            eventName.startsWith("contextMenus.") -> null
            else -> null
        }
    }

    private fun resolveHostCall(
        extensionId: String,
        generationId: Int,
        requestId: String,
        resultJson: String,
        errorMsg: String,
        throwable: Throwable? = null,
        fallbackSourceFile: String? = null,
        fallbackLineNumber: Int? = null
    ) {
        // Record every completed host request against the real API name, not the
        // generic v8worker.error label. This includes specialized adapters and
        // failures that happen before the general RuntimeBridge dispatcher.
        val pendingApiRequest = serviceWorkerRegistry?.getWorker(extensionId)?.pendingRequests?.get(requestId)
        if (pendingApiRequest != null) {
            recordApiDiagnostic(
                extensionId = extensionId,
                apiName = pendingApiRequest.owner,
                requestId = requestId,
                generationId = generationId,
                success = errorMsg.isBlank(),
                errorMessage = errorMsg.takeIf { it.isNotBlank() },
                latencyMs = System.currentTimeMillis() - pendingApiRequest.createdAt,
                fallbackSourceFile = fallbackSourceFile,
                fallbackLineNumber = fallbackLineNumber,
                throwable = throwable
            )
        }
        if (errorMsg.isNotBlank()) pendingMessageBusResponses.remove(requestId)
        // Never call back into native V8 on the same JNI stack that invoked HostApiCallback.
        // V8WorkerManager / RemoteV8WorkerClient posts the response onto the worker scheduler,
        // and only then calls the completion callback.
        try {
            val onDelivered: (Boolean) -> Unit = { delivered ->
                serviceWorkerRegistry?.getWorker(extensionId)?.let {
                    it.lastActiveTimestamp = System.currentTimeMillis()
                }
                serviceWorkerRegistry?.completeRequest(
                    extensionId,
                    requestId,
                    delivered && errorMsg.isBlank()
                )
            }
            if (useIsolatedWorkerProcess) {
                remoteClientHolder.resolveHostCall(
                    extensionId, generationId, requestId, resultJson, errorMsg, onDelivered
                )
            } else {
                v8Runtime.workerManager.resolveHostCall(
                    extensionId, generationId, requestId, resultJson, errorMsg, onDelivered
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Deferred V8 host response failed for $extensionId/$requestId", t)
            recordRuntimeDiagnostic(
                extensionId = extensionId,
                generationId = generationId,
                level = "ERROR",
                stage = "V8_BINDER_IPC",
                sourceFile = "V8ServiceWorkerBackend.kt",
                lineNumber = 1233,
                code = "HOST_RESOLVE_IPC_FAILED",
                message = "Deferred V8 host response failed req=$requestId: ${t.message ?: t.javaClass.simpleName}",
                throwable = t
            )
            serviceWorkerRegistry?.completeRequest(extensionId, requestId, false)
        }
    }

    private fun handleHostApiCall(
        extensionId: String,
        generationId: Int,
        apiName: String,
        requestId: String,
        payloadJson: String
    ) {
        val requestRegistered = serviceWorkerRegistry?.registerRequest(
            extensionId,
            requestId,
            generationId,
            activeConfig().hostCallTimeoutMs,
            apiName
        ) ?: false
        if (!requestRegistered) {
            val reason = if (serviceWorkerRegistry == null) {
                "SERVICE_WORKER_REQUEST_REGISTRY_UNAVAILABLE"
            } else {
                "WORKER_GENERATION_MISMATCH_OR_NOT_REGISTERED"
            }
            recordApiDiagnostic(
                extensionId = extensionId,
                apiName = apiName,
                requestId = requestId,
                generationId = generationId,
                success = false,
                errorMessage = reason,
                explicitStage = "HOST_REQUEST_REGISTRY",
                fallbackSourceFile = "V8ServiceWorkerBackend.kt",
                fallbackLineNumber = 1258
            )
            resolveHostCall(extensionId, generationId, requestId, "", reason)
            return
        }
        val rawPayload = if (payloadJson.isNotBlank()) {
            try { JSONObject(payloadJson) } catch (_: Throwable) { null }
        } else null
        val args = when {
            rawPayload == null -> JSONArray()
            rawPayload.has("args") -> rawPayload.optJSONArray("args") ?: JSONArray()
            else -> JSONArray().put(rawPayload)
        }

        // 0. Event listener registration. This is intentionally synchronous so a
        // Service Worker that registers listeners at top-level is visible to the
        // host before external events are dispatched.
        if (apiName == "runtime.registerEventListener" || apiName == "runtime.unregisterEventListener") {
            val eventName = args.optString(0)
            if (eventName.isBlank()) {
                resolveHostCall(extensionId, generationId, requestId, "null", "Missing event name")
                return
            }
            if (apiName == "runtime.registerEventListener") {
                val requiredPermission = requiredEventPermission(eventName)
                val ext = extensionRegistry?.getExtension(extensionId)
                val granted = if (requiredPermission == null) {
                    true
                } else {
                    val reg = extensionRegistry
                    if (ext == null || reg == null || !reg.isExtensionEnabled(extensionId)) {
                        false
                    } else {
                        val acceptedPermissions = if (requiredPermission == "declarativeNetRequest") {
                            setOf(
                                "declarativeNetRequest",
                                "declarativeNetRequestWithHostAccess",
                                "declarativeNetRequestFeedback"
                            )
                        } else {
                            setOf(requiredPermission)
                        }
                        val manifestGranted = ext.permissions.any { perm ->
                            acceptedPermissions.any { it.equals(perm, ignoreCase = true) }
                        } || ext.hostPermissions.any { perm ->
                            acceptedPermissions.any { it.equals(perm, ignoreCase = true) }
                        }
                        manifestGranted
                    }
                }
                if (!granted) {
                    resolveHostCall(
                        extensionId, generationId, requestId, "",
                        "Permission denied for event $eventName"
                    )
                    return
                }
                eventManager?.addLazyListener(eventName, extensionId)
                if (eventName.startsWith("webRequest.")) {
                    val filterJson = args.optJSONObject(1)
                    val extraArr = args.optJSONArray(2)
                    val extraSpecs = mutableListOf<String>()
                    if (extraArr != null) {
                        for (i in 0 until extraArr.length()) {
                            val spec = extraArr.optString(i, "")
                            if (spec.isNotBlank()) extraSpecs.add(spec)
                        }
                    }
                    val webFilter = WebRequestFilter.fromJsonObject(filterJson)
                    webRequestAdapter?.subscriptionRegistry?.addSubscription(
                        extensionId = extensionId,
                        eventName = eventName,
                        filter = webFilter,
                        extraInfoSpec = extraSpecs,
                        listenerId = "v8_${extensionId}_$eventName"
                    )
                }
            } else {
                eventManager?.removeLazyListener(eventName, extensionId)
                if (eventName.startsWith("webRequest.")) {
                    webRequestAdapter?.subscriptionRegistry?.removeSubscription(
                        extensionId = extensionId,
                        eventName = eventName
                    )
                }
            }
            resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
            return
        }

        // 1. Keepalive management
        if (apiName == "runtime.keepalive") {
            val action = args.optString(0)
            val handle = args.optString(1)
            val reason = args.optString(2)
            val worker = serviceWorkerRegistry?.getWorker(extensionId)
            val keepaliveTimeoutMs = activeConfig().eventKeepaliveTimeoutMs
            when (action) {
                "startWaitUntil" -> serviceWorkerRegistry?.addTimedKeepalive(
                    extensionId, "WAIT_UNTIL", handle, keepaliveTimeoutMs
                )
                "endWaitUntil" -> worker?.removeKeepalive(handle)
                "startMessageResponse" -> serviceWorkerRegistry?.addTimedKeepalive(
                    extensionId, "MESSAGE_RESPONSE", handle, keepaliveTimeoutMs
                )
                "endMessageResponse" -> worker?.removeKeepalive(handle)
                "startKeepalive" -> serviceWorkerRegistry?.addTimedKeepalive(
                    extensionId, reason.ifBlank { "MANUAL" }, handle, keepaliveTimeoutMs
                )
                "endKeepalive" -> worker?.removeKeepalive(handle)
            }
            resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
            return
        }

        // 2. Message response from JS
        if (apiName == "runtime.sendResponse" || apiName == "runtime.response") {
            val callbackId = if (args.length() > 2) args.optString(1) else args.optString(0)
            val messageId = if (args.length() > 2) args.optString(0) else ""
            val response = if (args.length() > 2) (args.opt(2) ?: JSONObject()) else (args.opt(1) ?: JSONObject())
            if (callbackId.isNotBlank()) {
                messageRouter?.handleSendResponse(extensionId, callbackId, response)
                messageBus?.broadcastResponse(extensionId, callbackId, response)
            }
            val worker = serviceWorkerRegistry?.getWorker(extensionId)
            if (callbackId.isNotBlank()) worker?.removeKeepalive(callbackId)
            if (messageId.isNotBlank()) worker?.removeKeepalive(messageId)
            resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
            return
        }

        // 2b. Fast receiving-end-does-not-exist signal from V8 listener dispatch
        if (apiName == "runtime.noReceiver") {
            val callbackId = args.optString(0, "").trim()
            if (callbackId.isNotBlank()) {
                val worker = serviceWorkerRegistry?.getWorker(extensionId)
                worker?.removeKeepalive(callbackId)
                messageRouter?.scheduleNoReceiver(extensionId, callbackId)
                messageBus?.broadcastResponse(
                    extensionId,
                    callbackId,
                    JSONObject().put("__orionNoReceiver", true)
                )
            }
            resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
            return
        }

        // 3. Port connections (dispatched off Binder thread so IPC/listener work never stalls)
        if (apiName == "runtime.portConnect") {
            val targetId = args.optString(0).ifBlank { extensionId }
            val channelId = args.optString(1)
            val portName = args.optString(2)
            backendScope.launch {
                runCatching {
                    val swPath = extensionRegistry?.getExtension(extensionId)?.backgroundSpec?.serviceWorker
                        ?.trim()?.removePrefix("/")?.ifBlank { "background.js" } ?: "background.js"
                    val swSender = ExtensionSender(
                        extensionId = extensionId,
                        url = "chrome-extension://$extensionId/$swPath",
                        origin = "chrome-extension://$extensionId",
                        contextType = ExtensionContextType.SERVICE_WORKER
                    )
                    val targetContext = if (targetId.equals(extensionId, ignoreCase = true)) {
                        // Outbound runtime.connect from a Service Worker targets extension UI/offscreen
                        // surfaces rather than echoing back into the same Service Worker isolate.
                        ExtensionContextType.EXTENSION_PAGE
                    } else {
                        val targetExt = extensionRegistry?.getExtension(targetId)
                        if (targetExt?.isServiceWorker == true) {
                            ExtensionContextType.SERVICE_WORKER
                        } else {
                            ExtensionContextType.BACKGROUND
                        }
                    }
                    portManager?.connect(
                        extensionId = targetId,
                        channelId = channelId,
                        portName = portName,
                        senderId = extensionId,
                        sender = swSender,
                        targetContextType = targetContext
                    )
                    serviceWorkerRegistry?.getWorker(extensionId)?.addKeepalive("PORT_CONNECTION", channelId)
                    resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
                }.onFailure { err ->
                    resolveHostCall(extensionId, generationId, requestId, "", err.message ?: "PORT_CONNECT_FAILED")
                }
            }
            return
        }

        if (apiName == "runtime.portPostMessage") {
            val channelId = args.optString(0)
            val rawMsg = args.opt(1)
            val messageObj = when (rawMsg) {
                is JSONObject -> rawMsg
                else -> JSONObject().put("__is_wrapped__", true).put("value", rawMsg)
            }
            backendScope.launch {
                runCatching {
                    portManager?.postMessage(
                        channelId = channelId,
                        message = messageObj,
                        senderExtensionId = extensionId,
                        senderContextType = ExtensionContextType.SERVICE_WORKER
                    )
                    resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
                }.onFailure { err ->
                    resolveHostCall(extensionId, generationId, requestId, "", err.message ?: "PORT_POST_FAILED")
                }
            }
            return
        }

        if (apiName == "runtime.portDisconnect") {
            val channelId = args.optString(0)
            backendScope.launch {
                runCatching {
                    portManager?.disconnect(
                        channelId = channelId,
                        senderExtensionId = extensionId,
                        senderContextType = ExtensionContextType.SERVICE_WORKER
                    )
                    serviceWorkerRegistry?.getWorker(extensionId)?.removeKeepalive(channelId)
                    resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
                }.onFailure { err ->
                    resolveHostCall(extensionId, generationId, requestId, "", err.message ?: "PORT_DISCONNECT_FAILED")
                }
            }
            return
        }

        // 3b. Image bitmap decoding for Worker createImageBitmap(Blob / ArrayBuffer)
        if (apiName == "runtime.decodeImageBitmap") {
            val rawBase64 = args.optString(0, "").trim()
            if (rawBase64.isEmpty()) {
                resolveHostCall(extensionId, generationId, requestId, "", "DOMException: Empty image payload")
                return
            }
            backendScope.launch {
                try {
                    val bytes = android.util.Base64.decode(rawBase64, android.util.Base64.DEFAULT)
                    val decoded = decodeBitmapRgba(bytes)
                    if (decoded == null) {
                        resolveHostCall(extensionId, generationId, requestId, "", "DOMException: The source image could not be decoded.")
                    } else {
                        resolveHostCall(extensionId, generationId, requestId, decoded.toString(), "")
                    }
                } catch (t: Throwable) {
                    resolveHostCall(extensionId, generationId, requestId, "", t.message ?: "Image decode failed")
                }
            }
            return
        }

        // 4. Real host-backed fetch abort cancellation hook (AbortSignal / timeout cleanup).
        if (apiName == "runtime.fetchAbort") {
            val targetRequestId = args.optString(0, "").trim()
            if (targetRequestId.isNotEmpty()) {
                clientAbortedFetchIds.add(targetRequestId)
            }
            val activeCall = if (targetRequestId.isNotEmpty()) activeFetchCalls.remove(targetRequestId) else null
            val aborted = if (activeCall != null) {
                activeCall.cancel()
                Log.d(TAG, "FETCH_ABORTED_BY_CLIENT ext=$extensionId gen=$generationId targetReq=$targetRequestId")
                true
            } else {
                targetRequestId.isNotEmpty()
            }
            resolveHostCall(extensionId, generationId, requestId, JSONObject().put("aborted", aborted).toString(), "")
            return
        }

        // 4. Real host-backed fetch for native worker contexts.
        // Supports extension-local packaged resources (chrome-extension://<id>/..., relative paths),
        // data: URIs, and DNR/WebRequest-gated http(s) network fetches.
        if (apiName == "runtime.fetch") {
            val fetchEnqueuedAt = System.currentTimeMillis()
            val req = args.optJSONObject(0) ?: JSONObject()
            val initialUrl = req.optString("url", "").trim()
            if (initialUrl.isEmpty()) {
                resolveHostCall(extensionId, generationId, requestId, "", "Fetch URL is empty")
                return
            }

            // 4a. Extension-local packaged resources (critical for adblockers loading rulesets/JSON/WASM)
            if (isExtensionLocalFetchUrl(initialUrl)) {
                backendScope.launch {
                    val localResult = readLocalExtensionResource(extensionId, initialUrl)
                    if (localResult.errorMessage != null) {
                        resolveHostCall(extensionId, generationId, requestId, "", localResult.errorMessage)
                    } else {
                        resolveHostCall(extensionId, generationId, requestId, localResult.responseJson!!.toString(), "")
                    }
                }
                return
            }

            // 4b. data: URI support
            if (initialUrl.startsWith("data:", ignoreCase = true)) {
                backendScope.launch {
                    val dataResult = readDataUriResource(initialUrl)
                    if (dataResult.errorMessage != null) {
                        resolveHostCall(extensionId, generationId, requestId, "", dataResult.errorMessage)
                    } else {
                        resolveHostCall(extensionId, generationId, requestId, dataResult.responseJson!!.toString(), "")
                    }
                }
                return
            }

            if (!(initialUrl.startsWith("https://", true) || initialUrl.startsWith("http://", true))) {
                resolveHostCall(extensionId, generationId, requestId, "", "Only http(s), extension-local, and data: fetch URLs are supported")
                return
            }
            val isPrivate = workerPrivateModes[extensionId] == true
            if (networkPermissionChecker?.invoke(extensionId, initialUrl, isPrivate) != true) {
                resolveHostCall(extensionId, generationId, requestId, "", "Network request blocked by extension host permissions")
                return
            }
            val method = req.optString("method", "GET").uppercase()
            val redirectMode = req.optString("redirect", "follow").trim().lowercase()
            val headers = req.optJSONObject("headers") ?: JSONObject()
            val originalHeaders = mutableMapOf<String, String>()
            val headerNames = headers.names()
            if (headerNames != null) {
                for (i in 0 until headerNames.length()) {
                    val key = headerNames.optString(i, "")
                    if (key.isNotBlank()) originalHeaders[key] = headers.optString(key, "")
                }
            }
            val bodyText = if (req.isNull("body")) null else req.optString("body", "")
            val bodyBase64 = if (req.isNull("bodyBase64")) null else req.optString("bodyBase64", "").takeIf { it.isNotEmpty() }
            // Run DNR/WebRequest interception and OkHttp execution off the Binder thread so
            // slow rules or network I/O never stall incoming host API calls.
            backendScope.launch {
                val startedAt = System.currentTimeMillis()
                val queueMs = startedAt - fetchEnqueuedAt
                val adapter = webRequestAdapter
                val stableRequestId = adapter?.idMapper?.getOrCreateRequestId("service-worker:$extensionId:$generationId:$requestId") ?: requestId
                var currentUrl = initialUrl
                var currentHeaders = originalHeaders
                val redirectChain = mutableListOf(initialUrl)
                var redirectCount = 0
                var requestContext = ExtensionNetworkRequestContext(
                    requestId = stableRequestId,
                    url = currentUrl,
                    method = method,
                    resourceType = "xmlhttprequest",
                    tabId = -1,
                    frameId = 0,
                    parentFrameId = -1,
                    documentId = null,
                    documentUrl = "chrome-extension://$extensionId",
                    isPrivate = isPrivate,
                    privateSessionId = null,
                    requestHeaders = currentHeaders,
                    isForMainFrame = false,
                    initiator = "chrome-extension://$extensionId",
                    origin = "chrome-extension://$extensionId",
                    redirectChain = redirectChain,
                    windowId = if (isPrivate) 2 else 1
                )
                var modifyRules = emptyList<DnrHeader>()
                var responseRules = emptyList<DnrHeader>()
                var decision: WebRequestInterceptResult = adapter?.interceptRequest(requestContext) ?: WebRequestInterceptResult.Continue
                while (decision is WebRequestInterceptResult.Redirect) {
                    val target = decision.redirectUrl
                    if (target.isBlank() || target == currentUrl || redirectChain.contains(target) || redirectCount >= 10) {
                        adapter?.notifyEvent("onErrorOccurred", requestContext, JSONObject().put("error", "DNR_REDIRECT_LOOP"))
                        resolveHostCall(extensionId, generationId, requestId, "", "DNR redirect loop")
                        return@launch
                    }
                    adapter?.notifyEvent("onBeforeRedirect", requestContext, JSONObject().put("redirectUrl", target).put("extensionRedirect", true))
                    redirectCount++
                    redirectChain.add(target)
                    currentUrl = target
                    requestContext = requestContext.copy(url = currentUrl, redirectChain = redirectChain.toList())
                    decision = adapter?.interceptRequest(requestContext) ?: WebRequestInterceptResult.Continue
                }
                if (decision is WebRequestInterceptResult.Blocked) {
                    adapter?.notifyEvent("onErrorOccurred", requestContext, JSONObject().put("error", "net::ERR_BLOCKED_BY_CLIENT"))
                    resolveHostCall(extensionId, generationId, requestId, "", "Network request blocked by declarativeNetRequest")
                    return@launch
                }
                if (decision is WebRequestInterceptResult.ModifyHeaders) {
                    modifyRules = decision.requestHeaders
                    responseRules = decision.responseHeaders
                    currentHeaders = applyHeaderRules(currentHeaders, modifyRules)
                    requestContext = requestContext.copy(requestHeaders = currentHeaders)
                }
                var call: okhttp3.Call? = null
                try {
                    val builder = Request.Builder().url(currentUrl)
                    currentHeaders.forEach { (key, value) -> builder.header(key, value) }
                    val contentType = originalHeaders.entries
                        .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                        ?.value
                    val requestBody = when {
                        method in setOf("GET", "HEAD") -> null
                        bodyBase64 != null -> {
                            val bytes = android.util.Base64.decode(bodyBase64, android.util.Base64.DEFAULT)
                            bytes.toRequestBody((contentType ?: "application/octet-stream").toMediaTypeOrNull())
                        }
                        bodyText != null -> {
                            bodyText.toRequestBody((contentType ?: "text/plain; charset=utf-8").toMediaTypeOrNull())
                        }
                        else -> ByteArray(0).toRequestBody(contentType?.toMediaTypeOrNull())
                    }
                    builder.method(method, requestBody)
                    val finalRequest = builder.build()
                    adapter?.notifyEvent("onBeforeSendHeaders", requestContext, headersToJson(currentHeaders, "requestHeaders"))
                    adapter?.notifyEvent("onSendHeaders", requestContext, headersToJson(currentHeaders, "requestHeaders"))
                    val fetchClient = if (redirectMode == "follow") {
                        sharedOkHttpClient.newBuilder()
                            .followRedirects(true)
                            .followSslRedirects(true)
                            .build()
                    } else {
                        sharedOkHttpClient
                    }
                    call = fetchClient.newCall(finalRequest)
                    activeFetchCalls[requestId] = call
                    if (clientAbortedFetchIds.remove(requestId)) {
                        call.cancel()
                        Log.d(TAG, "FETCH_ABORTED_BY_CLIENT_PREEXEC ext=$extensionId gen=$generationId req=$requestId queueMs=$queueMs")
                        resolveHostCall(extensionId, generationId, requestId, "{\"aborted\":true}", "")
                        return@launch
                    }
                    val stillPending = serviceWorkerRegistry?.getWorker(extensionId)?.pendingRequests?.containsKey(requestId) ?: true
                    if (!stillPending) {
                        call.cancel()
                        Log.d(TAG, "FETCH_SKIPPED_TERMINATED ext=$extensionId gen=$generationId req=$requestId queueMs=$queueMs")
                        return@launch
                    }
                    call.execute().use { response ->
                        if (redirectMode == "error" && response.isRedirect) {
                            adapter?.notifyEvent("onErrorOccurred", requestContext, JSONObject().put("error", "FETCH_REDIRECT_ERROR"))
                            resolveHostCall(extensionId, generationId, requestId, "", "FETCH_REDIRECT_ERROR")
                            return@launch
                        }
                        val responseHeaderMap = response.headers.toMultimap().mapValues { it.value.joinToString(", ") }
                        val finalResponseHeaders = applyHeaderRules(responseHeaderMap, responseRules)
                        adapter?.notifyEvent("onHeadersReceived", requestContext, headersToJson(finalResponseHeaders, "responseHeaders").put("statusCode", response.code))
                        adapter?.notifyEvent("onResponseStarted", requestContext)
                        val responseBody = response.body
                        val declaredLength = responseBody?.contentLength() ?: 0L
                        if (declaredLength > MAX_WORKER_FETCH_BYTES) {
                            throw IllegalStateException("Extension worker fetch response exceeds 64 MiB limit")
                        }
                        val bodyBytes = if (responseBody == null) {
                            ByteArray(0)
                        } else {
                            val out = java.io.ByteArrayOutputStream()
                            responseBody.byteStream().use { input ->
                                val buffer = ByteArray(8192)
                                var total = 0L
                                while (true) {
                                    if (call.isCanceled()) {
                                        throw java.io.IOException("Canceled")
                                    }
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    total += read
                                    if (total > MAX_WORKER_FETCH_BYTES) {
                                        throw IllegalStateException("Extension worker fetch response exceeds 64 MiB limit")
                                    }
                                    out.write(buffer, 0, read)
                                }
                            }
                            out.toByteArray()
                        }
                        val body = String(bodyBytes, Charsets.UTF_8)
                        val base64 = android.util.Base64.encodeToString(bodyBytes, android.util.Base64.NO_WRAP)
                        val responseHeaders = JSONObject()
                        finalResponseHeaders.forEach { (key, value) -> responseHeaders.put(key, value) }
                        val out = JSONObject().apply {
                            put("ok", response.isSuccessful)
                            put("status", response.code)
                            put("statusText", response.message)
                            put("url", response.request.url.toString())
                            put("redirected", response.priorResponse != null)
                            put("body", body)
                            put("bodyBase64", base64)
                            put("headers", responseHeaders)
                        }
                        val execMs = System.currentTimeMillis() - startedAt
                        if (execMs >= 2000L || queueMs >= 200L) {
                            Log.i(TAG, "FETCH_DONE ext=$extensionId gen=$generationId req=$requestId status=${response.code} bytes=${bodyBytes.size} queueMs=$queueMs execMs=$execMs")
                        }
                        adapter?.notifyEvent("onCompleted", requestContext, JSONObject().put("statusCode", response.code))
                        resolveHostCall(extensionId, generationId, requestId, out.toString(), "")
                    }
                } catch (t: Throwable) {
                    val execMs = System.currentTimeMillis() - startedAt
                    val canceled = call?.isCanceled() == true || (t is java.io.IOException && t.message?.contains("Canceled", ignoreCase = true) == true)
                    val clientAborted = clientAbortedFetchIds.remove(requestId)
                    if (clientAborted) {
                        Log.d(TAG, "FETCH_CLIENT_ABORT_COMPLETE ext=$extensionId gen=$generationId req=$requestId canceled=$canceled queueMs=$queueMs execMs=$execMs")
                        resolveHostCall(extensionId, generationId, requestId, "{\"aborted\":true}", "")
                    } else {
                        val errText = if (canceled) "FETCH_ABORTED" else (t.message ?: "fetch failed")
                        Log.w(TAG, "FETCH_FAILED ext=$extensionId gen=$generationId req=$requestId canceled=$canceled queueMs=$queueMs execMs=$execMs error=$errText")
                        adapter?.notifyEvent("onErrorOccurred", requestContext, JSONObject().put("error", errText))
                        resolveHostCall(
                            extensionId,
                            generationId,
                            requestId,
                            "",
                            errText,
                            throwable = t,
                            fallbackSourceFile = "V8ServiceWorkerBackend.kt",
                            fallbackLineNumber = 1661
                        )
                    }
                } finally {
                    clientAbortedFetchIds.remove(requestId)
                    if (call != null) {
                        activeFetchCalls.remove(requestId, call)
                    }
                }
            }
            return
        }

        // 5. Real OkHttp-backed WebSocket bridge for MV3 Service Workers (VPN control channels / live filters).
        if (apiName == "runtime.wsConnect") {
            val spec = args.optJSONObject(0) ?: JSONObject()
            val socketId = spec.optString("id", "").trim()
            val wsUrl = spec.optString("url", "").trim()
            if (socketId.isEmpty() || !(wsUrl.startsWith("wss://", true) || wsUrl.startsWith("ws://", true))) {
                resolveHostCall(extensionId, generationId, requestId, "", "Invalid WebSocket URL")
                return
            }
            val protocols = spec.optJSONArray("protocols")
            val reqBuilder = Request.Builder().url(wsUrl)
            if (protocols != null && protocols.length() > 0) {
                val protoList = (0 until protocols.length()).mapNotNull {
                    protocols.optString(it, "").trim().takeIf { p -> p.isNotEmpty() }
                }
                if (protoList.isNotEmpty()) {
                    reqBuilder.header("Sec-WebSocket-Protocol", protoList.joinToString(", "))
                }
            }
            val normExt = extensionId.lowercase().trim()
            val socketKey = "$normExt:$socketId"
            val ws = sharedOkHttpClient.newWebSocket(reqBuilder.build(), object : okhttp3.WebSocketListener() {
                override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                    val payload = JSONObject().apply {
                        put("id", socketId)
                        put("type", "open")
                        put("protocol", response.header("Sec-WebSocket-Protocol") ?: "")
                    }
                    evaluateEvent(extensionId, generationId, "runtime.wsEvent", payload)
                }

                override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                    val payload = JSONObject().apply {
                        put("id", socketId)
                        put("type", "message")
                        put("data", text)
                        put("isBinary", false)
                    }
                    evaluateEvent(extensionId, generationId, "runtime.wsEvent", payload)
                }

                override fun onMessage(webSocket: okhttp3.WebSocket, bytes: okio.ByteString) {
                    val payload = JSONObject().apply {
                        put("id", socketId)
                        put("type", "message")
                        put("dataBase64", bytes.base64())
                        put("isBinary", true)
                    }
                    evaluateEvent(extensionId, generationId, "runtime.wsEvent", payload)
                }

                override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                    activeWebSockets.remove(socketKey)
                    val payload = JSONObject().apply {
                        put("id", socketId)
                        put("type", "close")
                        put("code", code)
                        put("reason", reason)
                        put("wasClean", true)
                    }
                    evaluateEvent(extensionId, generationId, "runtime.wsEvent", payload)
                }

                override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
                    activeWebSockets.remove(socketKey)
                    val errPayload = JSONObject().apply {
                        put("id", socketId)
                        put("type", "error")
                        put("message", t.message ?: "WebSocket connection failed")
                    }
                    evaluateEvent(extensionId, generationId, "runtime.wsEvent", errPayload)
                    val closePayload = JSONObject().apply {
                        put("id", socketId)
                        put("type", "close")
                        put("code", 1006)
                        put("reason", t.message ?: "Abnormal closure")
                        put("wasClean", false)
                    }
                    evaluateEvent(extensionId, generationId, "runtime.wsEvent", closePayload)
                }
            })
            activeWebSockets[socketKey] = ActiveWorkerSocket(socketId, normExt, generationId, ws)
            resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"connecting\"}", "")
            return
        }

        if (apiName == "runtime.wsSend") {
            val spec = args.optJSONObject(0) ?: JSONObject()
            val socketId = spec.optString("id", "").trim()
            val normExt = extensionId.lowercase().trim()
            val active = activeWebSockets["$normExt:$socketId"]
            if (active == null) {
                resolveHostCall(extensionId, generationId, requestId, "", "WebSocket is not open")
                return
            }
            val isBinary = spec.optBoolean("isBinary", false)
            val sent = if (isBinary) {
                val b64 = spec.optString("dataBase64", "")
                val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                active.webSocket.send(okio.ByteString.of(*bytes))
            } else {
                active.webSocket.send(spec.optString("data", ""))
            }
            resolveHostCall(extensionId, generationId, requestId, "{\"sent\":$sent}", "")
            return
        }

        if (apiName == "runtime.wsClose") {
            val spec = args.optJSONObject(0) ?: JSONObject()
            val socketId = spec.optString("id", "").trim()
            val code = spec.optInt("code", 1000).coerceIn(1000, 4999)
            val reason = spec.optString("reason", "")
            val normExt = extensionId.lowercase().trim()
            val active = activeWebSockets.remove("$normExt:$socketId")
            active?.webSocket?.close(code, reason)
            resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"closed\"}", "")
            return
        }

        // 6. Worker timers. Native V8 has no browser event loop, so timers are owned by the
        // Android worker scheduler and only re-enter the isolate through nativeFireTimer().
        if (apiName == "runtime.setTimer") {
            val isInterval = args.optBoolean(0, false)
            val delayMs = args.optLong(1, 0L).coerceAtLeast(0L)
            val timerId = args.optInt(2, 0)
            val ok = if (useIsolatedWorkerProcess) {
                remoteClientHolder.scheduleNativeTimer(
                    extensionId = extensionId,
                    generationId = generationId,
                    isInterval = isInterval,
                    delayMs = delayMs,
                    timerId = timerId
                )
            } else {
                v8Runtime.workerManager.scheduleNativeTimer(
                    extensionId = extensionId,
                    generationId = generationId,
                    isInterval = isInterval,
                    delayMs = delayMs,
                    timerId = timerId
                )
            }
            resolveHostCall(
                extensionId, generationId, requestId,
                if (ok) "{\"status\":\"ok\"}" else "",
                if (ok) "" else "Worker generation mismatch"
            )
            return
        }

        if (apiName == "runtime.clearTimer") {
            val timerId = args.optInt(0, 0)
            val ok = if (useIsolatedWorkerProcess) {
                remoteClientHolder.clearNativeTimer(extensionId, generationId, timerId)
            } else {
                v8Runtime.workerManager.clearNativeTimer(extensionId, generationId, timerId)
            }
            resolveHostCall(
                extensionId, generationId, requestId,
                if (ok) "{\"status\":\"ok\"}" else "",
                if (ok) "" else "Worker generation mismatch"
            )
            return
        }

        // 6. General Chrome API calls via cached per-extension RuntimeBridge off the Main thread
        val cleanExtId = extensionId.lowercase().trim()
        val bridge = workerBridges[cleanExtId] ?: run {
            val created = extensionBridgeProvider?.invoke(this, extensionId, ExtensionContextType.SERVICE_WORKER)
                ?: contextAwareRuntimeBridgeProvider?.invoke(this, ExtensionContextType.SERVICE_WORKER)
                ?: runtimeBridgeProvider?.invoke(this)
            (created as? RuntimeBridge)?.also { candidate ->
                val swPath = extensionRegistry?.getExtension(extensionId)?.backgroundSpec?.serviceWorker
                    ?.trim()?.removePrefix("/")?.ifBlank { "background.js" } ?: "background.js"
                candidate.updateCurrentUrl("chrome-extension://$extensionId/$swPath")
                val raced = workerBridges.putIfAbsent(cleanExtId, candidate)
                if (raced != null && raced !== candidate) {
                    runCatching { candidate.dispose() }
                }
            }
            workerBridges[cleanExtId]
        }

        if (apiName == "runtime.postMessageToContext" && bridge is RuntimeBridge) {
            val targetContextId = args.optString(0, "").trim()
            if (targetContextId.isBlank()) {
                resolveHostCall(extensionId, generationId, requestId, "", "CLIENT_ID_REQUIRED")
                return
            }
            val bus = messageBus
            if (bus == null) {
                resolveHostCall(extensionId, generationId, requestId, "", "MESSAGE_BUS_UNAVAILABLE")
                return
            }
            val rawMessage = args.opt(1)
            val message = if (rawMessage is JSONObject) rawMessage
                else JSONObject().put("__is_wrapped__", true).put("value", rawMessage)
            val envelope = JSONObject().apply {
                put("__targetExtensionId__", extensionId)
                put("__targetContextId__", targetContextId)
                put("__senderExtensionId__", extensionId)
                put("__payload__", message)
            }
            backendScope.launch {
                runCatching {
                    bus.broadcastMessage(bridge.buildSender(extensionId), envelope, null)
                    resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"sent\"}", "")
                }.onFailure { err ->
                    resolveHostCall(extensionId, generationId, requestId, "", err.message ?: "POST_MESSAGE_FAILED")
                }
            }
            return
        }

        if (apiName == "runtime.sendMessage" && bridge is RuntimeBridge) {
            val rawSender = bridge.buildSender(extensionId)
            val sender = if (rawSender.url.isNullOrBlank()) {
                val swPath = extensionRegistry?.getExtension(extensionId)?.backgroundSpec?.serviceWorker
                    ?.trim()?.removePrefix("/")?.ifBlank { "background.js" } ?: "background.js"
                rawSender.copy(
                    url = "chrome-extension://$extensionId/$swPath",
                    origin = "chrome-extension://$extensionId",
                    contextType = ExtensionContextType.SERVICE_WORKER
                )
            } else {
                rawSender
            }
            val targetExtId = args.optString(0, extensionId).ifBlank { extensionId }
            val rawMsg = if (args.length() > 1) args.opt(1) else args.opt(0)
            val message = if (rawMsg is JSONObject) rawMsg else JSONObject().put("__is_wrapped__", true).put("value", rawMsg)
            backendScope.launch {
                runCatching {
                    val router = messageRouter
                    if (router != null) {
                        router.handleSendMessage(
                            sender = sender,
                            targetExtensionId = targetExtId,
                            payload = message,
                            callbackId = requestId,
                            expectsResponse = true
                        ) { response, error ->
                            if (error != null) {
                                resolveHostCall(extensionId, generationId, requestId, "", error)
                            } else {
                                val json = when (response) {
                                    is JSONObject, is JSONArray -> response.toString()
                                    null -> "null"
                                    is String -> JSONObject.quote(response)
                                    is Number, is Boolean -> response.toString()
                                    else -> JSONObject.wrap(response)?.toString() ?: "null"
                                }
                                resolveHostCall(extensionId, generationId, requestId, json, "")
                            }
                        }
                    } else {
                        val bus = messageBus
                        if (bus == null) {
                            resolveHostCall(extensionId, generationId, requestId, "", "MESSAGE_ROUTER_AND_MESSAGE_BUS_UNAVAILABLE")
                        } else {
                            // The responder's extension ID is supplied by MessageBus; retain the
                            // original caller so onResponseReceived resolves the correct V8 worker.
                            pendingMessageBusResponses[requestId] = PendingMessageBusResponse(extensionId, generationId)
                            // Do not resolve with null here. MessageBus responses arrive through
                            // onResponseReceived(callbackId), which completes this same request.
                            // The ServiceWorkerRegistry timeout rejects it if no listener responds.
                            bus.broadcastMessage(sender, message, requestId)
                        }
                    }
                }.onFailure { err ->
                    pendingMessageBusResponses.remove(requestId)
                    resolveHostCall(extensionId, generationId, requestId, "", err.message ?: "SEND_MESSAGE_FAILED")
                }
            }
            return
        }

        if (bridge is RuntimeBridge) {
            val sender = bridge.buildSender(extensionId)
            val enqueuedAt = System.currentTimeMillis()
            val payloadBytes = payloadJson.length
            backendScope.launch {
                val startedAt = System.currentTimeMillis()
                try {
                    val result = if (apiName.startsWith("indexeddb.") || apiName.startsWith("runtime.crypto.")) {
                        kotlinx.coroutines.withTimeout(22_000L) {
                            bridge.jsRouter.handleCall(
                                sender = sender,
                                api = apiName,
                                args = args,
                                isPrivate = sender.isPrivate,
                                privateSessionId = sender.privateSessionId,
                                browserDelegate = bridge.delegate
                            )
                        }
                    } else {
                        bridge.jsRouter.handleCall(
                            sender = sender,
                            api = apiName,
                            args = args,
                            isPrivate = sender.isPrivate,
                            privateSessionId = sender.privateSessionId,
                            browserDelegate = bridge.delegate
                        )
                    }
                    val resultJson = ApiErrorFormatter.serializeResult(result)
                    val queueMs = startedAt - enqueuedAt
                    val execMs = System.currentTimeMillis() - startedAt
                    if (apiName.startsWith("indexeddb.") || apiName.startsWith("runtime.crypto.")) {
                        if (queueMs >= 200L || execMs >= 500L) {
                            val slowMsg = "HOST_API_SLOW ext=$extensionId gen=$generationId api=$apiName req=$requestId bytes=$payloadBytes queueMs=$queueMs execMs=$execMs"
                            Log.w(TAG, slowMsg)
                            recordRuntimeDiagnostic(
                                extensionId = extensionId,
                                generationId = generationId,
                                level = "WARN",
                                stage = "HOST_API_EXECUTION",
                                sourceFile = "V8ServiceWorkerBackend.kt",
                                lineNumber = 1975,
                                code = "HOST_API_SLOW",
                                message = slowMsg,
                                latencyMs = execMs
                            )
                        }
                    }
                    resolveHostCall(
                        extensionId = extensionId,
                        generationId = generationId,
                        requestId = requestId,
                        resultJson = resultJson,
                        errorMsg = ""
                    )
                } catch (e: Throwable) {
                    val queueMs = startedAt - enqueuedAt
                    val execMs = System.currentTimeMillis() - startedAt
                    val diagSuffix = if (apiName.startsWith("indexeddb.") || apiName.startsWith("runtime.crypto.")) {
                        " [bytes=$payloadBytes queueMs=$queueMs execMs=$execMs]"
                    } else ""
                    val chromeError = ApiErrorFormatter.toChromeError(apiName, e) + diagSuffix
                    Log.w(TAG, "Host API call failed: ext=$extensionId api=$apiName code=${ApiErrorFormatter.errorCodeFor(e)} error=$chromeError", e)
                    resolveHostCall(
                        extensionId = extensionId,
                        generationId = generationId,
                        requestId = requestId,
                        resultJson = "",
                        errorMsg = chromeError,
                        throwable = e,
                        fallbackSourceFile = "V8ServiceWorkerBackend.kt",
                        fallbackLineNumber = 1992
                    )
                }
            }
        } else {
            Log.e(TAG, "Host API call failed: Bridge not available for extensionId=$extensionId, api=$apiName")
            recordApiDiagnostic(
                extensionId = extensionId,
                apiName = apiName,
                requestId = requestId,
                generationId = generationId,
                success = false,
                errorMessage = "BRIDGE_UNAVAILABLE",
                explicitStage = "HOST_BRIDGE_UNAVAILABLE",
                fallbackSourceFile = "V8ServiceWorkerBackend.kt",
                fallbackLineNumber = 2003
            )
            resolveHostCall(
                extensionId = extensionId,
                generationId = generationId,
                requestId = requestId,
                resultJson = "",
                errorMsg = "Bridge not available"
            )
        }
    }

    /**
     * Collect statically imported extension modules for native V8's real ES-module resolver.
     * V8, not this regex, performs the actual parsing/linking/evaluation; the regex only finds
     * file dependencies so the embedder can provide their bytes synchronously to the resolver.
     */
    private fun buildModuleSourcesBlob(parsedExtension: ParsedExtension, entryPath: String, entrySource: String): String {
        val root = ExtensionDirectoryResolver.getExtensionDir(context, parsedExtension.id, parsedExtension.name)
        val seen = LinkedHashMap<String, String>()
        val queue = ArrayDeque<String>()
        queue.add(normalizeModuleKey(entryPath))

        while (queue.isNotEmpty()) {
            val key = queue.removeFirst()
            if (seen.containsKey(key)) continue
            val file = ExtensionDirectoryResolver.findFileCaseInsensitive(root, key) ?: continue
            if (!file.isFile) continue
            val source = try { file.readText() } catch (_: Throwable) { continue }
            seen[key] = source

            val imports = linkedSetOf<String>()
            val patterns = listOf(
                Regex("""\bimport\s+(?:[\s\S]*?\s+from\s*)?["']([^"']+)["']"""),
                Regex("""\bexport\s+(?:\*|\{[\s\S]*?\})\s+from\s+["']([^"']+)["']"""),
                Regex("""\bimport\s*\(\s*["']([^"']+)["']\s*\)""")
            )
            for (pattern in patterns) {
                pattern.findAll(source).forEach { m ->
                    val spec = m.groupValues.getOrNull(1).orEmpty()
                    if (spec.isNotBlank()) imports += spec
                }
            }
            for (specifier in imports) {
                resolveModuleKey(key, specifier)?.let { resolved ->
                    if (!seen.containsKey(resolved)) queue.add(resolved)
                }
            }
        }

        // Always use the source passed by the caller as the authoritative entry bytes.
        seen[normalizeModuleKey(entryPath)] = entrySource

        val out = StringBuilder()
        for ((key, source) in seen) {
            out.append(key.length).append(':').append(key)
            out.append(source.toByteArray(Charsets.UTF_8).size).append(':').append(source)
        }
        return out.toString()
    }

    private fun normalizeModuleKey(path: String): String {
        return path.replace('\\', '/').trimStart('/').replace(Regex("/+/"), "/")
    }

    private fun resolveModuleKey(referrer: String, specifier: String): String? {
        val raw = specifier.trim().substringBefore('#').substringBefore('?')
        if (raw.isEmpty()) return null
        if (raw.startsWith("chrome-extension://", ignoreCase = true) ||
            raw.startsWith("swift-extension://", ignoreCase = true) ||
            raw.startsWith("moz-extension://", ignoreCase = true)
        ) {
            val idx = raw.indexOf('/', raw.indexOf("://") + 3)
            return if (idx >= 0) normalizeModuleKey(raw.substring(idx + 1)) else null
        }
        if (raw.startsWith("/")) return normalizeModuleKey(raw)
        if (raw.startsWith(".")) {
            val base = referrer.substringBeforeLast('/', "")
            val combined = if (base.isBlank()) raw else "$base/$raw"
            val parts = ArrayList<String>()
            for (part in combined.replace('\\', '/').split('/')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex) else return null
                    else -> parts += part
                }
            }
            return parts.joinToString("/")
        }
        // Bare specifiers are not valid extension-relative module URLs.
        return null
    }

    internal fun shouldStreamScriptFromDisk(diskEntry: Pair<String, java.io.File>?): Boolean {
        return diskEntry != null && diskEntry.second.length() >= DISK_STREAM_SCRIPT_THRESHOLD_BYTES
    }

    internal fun resolveDiskScriptFile(parsedExtension: ParsedExtension, scriptPath: String): Pair<String, java.io.File>? {
        val extDir = ExtensionDirectoryResolver.getExtensionDir(context, parsedExtension.id, parsedExtension.name)
        val file = ExtensionDirectoryResolver.findFileCaseInsensitive(extDir, scriptPath) ?: return null
        if (!file.exists() || !file.isFile) return null
        val canonicalRoot = extDir.canonicalFile.path.trimEnd(java.io.File.separatorChar) + java.io.File.separator
        val canonicalFile = file.canonicalFile
        if (!canonicalFile.path.startsWith(canonicalRoot)) return null
        val rel = canonicalFile.path.removePrefix(canonicalRoot).replace('\\', '/')
        if (rel.isBlank()) return null
        return rel to canonicalFile
    }

    private fun loadExtensionScript(parsedExtension: ParsedExtension, scriptPath: String): String {
        val extDir = ExtensionDirectoryResolver.getExtensionDir(context, parsedExtension.id, parsedExtension.name)
        val file = ExtensionDirectoryResolver.findFileCaseInsensitive(extDir, scriptPath)
        return if (file != null && file.exists()) {
            try { file.readText() } catch (e: Exception) { "" }
        } else ""
    }

    internal data class LocalFetchResult(
        val responseJson: JSONObject? = null,
        val errorMessage: String? = null
    )

    internal fun isExtensionLocalFetchUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("chrome-extension://", ignoreCase = true) ||
            trimmed.startsWith("swift-extension://", ignoreCase = true)
        ) {
            return true
        }
        if (trimmed.startsWith("/")) return true
        if (trimmed.startsWith("./") || trimmed.startsWith("../")) return true
        // Relative path without any URI scheme (exclude http:, https:, data:, blob:, file:, javascript:, etc.)
        val schemeIdx = trimmed.indexOf(':')
        if (schemeIdx < 0) return true
        val slashIdx = trimmed.indexOf('/')
        return slashIdx >= 0 && slashIdx < schemeIdx
    }

    internal fun readLocalExtensionResource(extensionId: String, rawUrl: String): LocalFetchResult {
        return try {
            val trimmed = rawUrl.trim()
            val cleanExtId = extensionId.trim()
            val rawPath = when {
                trimmed.startsWith("chrome-extension://", ignoreCase = true) ||
                    trimmed.startsWith("swift-extension://", ignoreCase = true) -> {
                    val afterScheme = trimmed.substringAfter("://")
                    val slashIdx = afterScheme.indexOf('/')
                    val host = if (slashIdx >= 0) afterScheme.substring(0, slashIdx) else afterScheme
                    if (!host.equals(cleanExtId, ignoreCase = true)) {
                        return LocalFetchResult(
                            errorMessage = "Cross-extension fetch is not allowed (target=$host, caller=$cleanExtId, url=$trimmed)"
                        )
                    }
                    if (slashIdx >= 0) afterScheme.substring(slashIdx + 1) else ""
                }
                else -> trimmed
            }

            val withoutFragment = rawPath.substringBefore('#')
            val withoutQuery = withoutFragment.substringBefore('?')
            val decoded = android.net.Uri.decode(withoutQuery) ?: withoutQuery
            val normalizedRelative = decoded.replace('\\', '/').trimStart('/')

            if (normalizedRelative.isBlank() || !PathSanitizer.isSafeRelativePath(normalizedRelative)) {
                return LocalFetchResult(errorMessage = "Invalid extension resource path: $rawUrl")
            }

            val ext = extensionRegistry?.getExtension(cleanExtId)
            val extDir = ExtensionDirectoryResolver.getExtensionDir(context, cleanExtId, ext?.name)
            val canonicalUrl = "chrome-extension://$cleanExtId/$normalizedRelative"
            val targetFile = ExtensionDirectoryResolver.findFileCaseInsensitive(extDir, normalizedRelative)

            if (targetFile == null || !targetFile.exists() || !targetFile.isFile) {
                val notFound = JSONObject().apply {
                    put("ok", false)
                    put("status", 404)
                    put("statusText", "Not Found")
                    put("url", canonicalUrl)
                    put("body", "")
                    put("bodyBase64", "")
                    put("headers", JSONObject())
                }
                return LocalFetchResult(responseJson = notFound)
            }

            val canonicalRoot = extDir.canonicalFile.path.trimEnd(java.io.File.separatorChar) + java.io.File.separator
            val canonicalTarget = targetFile.canonicalFile.path
            if (!canonicalTarget.startsWith(canonicalRoot)) {
                return LocalFetchResult(errorMessage = "Extension resource escapes extension root")
            }

            if (targetFile.length() > MAX_WORKER_FETCH_BYTES) {
                return LocalFetchResult(errorMessage = "Extension worker fetch resource exceeds 64 MiB limit")
            }

            val bytes = targetFile.readBytes()
            val bodyText = String(bytes, Charsets.UTF_8)
            val bodyBase64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            val mimeType = inferLocalMimeType(normalizedRelative)
            val headers = JSONObject().apply {
                put("content-type", mimeType)
                put("content-length", bytes.size.toString())
            }
            val out = JSONObject().apply {
                put("ok", true)
                put("status", 200)
                put("statusText", "OK")
                put("url", canonicalUrl)
                put("body", bodyText)
                put("bodyBase64", bodyBase64)
                put("headers", headers)
            }
            LocalFetchResult(responseJson = out)
        } catch (t: Throwable) {
            LocalFetchResult(errorMessage = t.message ?: "Failed to read extension resource")
        }
    }

    internal fun readDataUriResource(dataUrl: String): LocalFetchResult {
        return try {
            val commaIdx = dataUrl.indexOf(',')
            if (commaIdx < 0) {
                return LocalFetchResult(errorMessage = "Malformed data: URI")
            }
            val meta = dataUrl.substring(5, commaIdx)
            val payload = dataUrl.substring(commaIdx + 1)
            val isBase64 = meta.endsWith(";base64", ignoreCase = true)
            val mimeType = meta.removeSuffix(";base64").removeSuffix(";BASE64").ifBlank { "text/plain;charset=utf-8" }
            val bytes = if (isBase64) {
                android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
            } else {
                (android.net.Uri.decode(payload) ?: payload).toByteArray(Charsets.UTF_8)
            }
            if (bytes.size.toLong() > MAX_WORKER_FETCH_BYTES) {
                return LocalFetchResult(errorMessage = "data: URI exceeds 64 MiB limit")
            }
            val out = JSONObject().apply {
                put("ok", true)
                put("status", 200)
                put("statusText", "OK")
                put("url", dataUrl)
                put("body", String(bytes, Charsets.UTF_8))
                put("bodyBase64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                put("headers", JSONObject().put("content-type", mimeType))
            }
            LocalFetchResult(responseJson = out)
        } catch (t: Throwable) {
            LocalFetchResult(errorMessage = t.message ?: "Failed to decode data: URI")
        }
    }

    private fun decodeBitmapRgba(bytes: ByteArray): JSONObject? {
        if (bytes.isEmpty()) return null
        val bmp = runCatching {
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
        if (bmp != null) {
            return try {
                val width = bmp.width.coerceAtLeast(1)
                val height = bmp.height.coerceAtLeast(1)
                val argb = IntArray(width * height)
                bmp.getPixels(argb, 0, width, 0, 0, width, height)
                val rgba = ByteArray(argb.size * 4)
                var outIdx = 0
                for (px in argb) {
                    rgba[outIdx++] = ((px ushr 16) and 0xFF).toByte()
                    rgba[outIdx++] = ((px ushr 8) and 0xFF).toByte()
                    rgba[outIdx++] = (px and 0xFF).toByte()
                    rgba[outIdx++] = ((px ushr 24) and 0xFF).toByte()
                }
                JSONObject()
                    .put("width", width)
                    .put("height", height)
                    .put("rgbaBase64", android.util.Base64.encodeToString(rgba, android.util.Base64.NO_WRAP))
            } finally {
                runCatching { bmp.recycle() }
            }
        }
        val header = String(bytes, 0, minOf(bytes.size, 1024), Charsets.UTF_8).trim()
        if (header.contains("<svg", ignoreCase = true)) {
            val w = Regex("""\bwidth\s*=\s*["']([0-9]+)""", RegexOption.IGNORE_CASE)
                .find(header)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 512) ?: 32
            val h = Regex("""\bheight\s*=\s*["']([0-9]+)""", RegexOption.IGNORE_CASE)
                .find(header)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 512) ?: w
            val rgba = ByteArray(w * h * 4)
            return JSONObject()
                .put("width", w)
                .put("height", h)
                .put("rgbaBase64", android.util.Base64.encodeToString(rgba, android.util.Base64.NO_WRAP))
        }
        return null
    }

    override fun canReceiveTabMessage(targetTabId: String): Boolean = false

    override fun canReceiveRuntimeMessage(targetExtensionId: String, sender: ExtensionSender): Boolean {
        val cleanTarget = targetExtensionId.lowercase().trim()
        if (sender.contextType == ExtensionContextType.SERVICE_WORKER &&
            sender.extensionId.lowercase().trim() == cleanTarget
        ) {
            return false
        }
        return extensionRegistry?.getExtension(cleanTarget)?.isServiceWorker == true
    }

    private fun inferLocalMimeType(path: String): String {
        return when (path.substringAfterLast('.', "").lowercase()) {
            "json" -> "application/json; charset=utf-8"
            "js", "mjs" -> "text/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "html", "htm" -> "text/html; charset=utf-8"
            "txt", "list" -> "text/plain; charset=utf-8"
            "xml" -> "application/xml; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "wasm" -> "application/wasm"
            else -> "application/octet-stream"
        }
    }
}
