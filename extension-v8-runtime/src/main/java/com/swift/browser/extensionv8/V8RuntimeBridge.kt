package com.swift.browser.extensionv8

import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object V8RuntimeBridge {
    private const val TAG = "V8RuntimeBridge"
    private const val SLOW_STAGE_WARN_MS = 150L
    private const val HOST_API_CORE_THREADS = 2
    private const val HOST_API_MAX_THREADS = 4

    interface HostApiHandler {
        fun onHostApiCall(extensionId: String, generationId: Int, apiName: String, requestId: String, payloadJson: String)
    }

    interface WorkerEventListener {
        fun onWorkerStarted(extensionId: String, generationId: Int, success: Boolean)
        fun onWorkerError(extensionId: String, generationId: Int, error: String)
        fun onEventHandled(extensionId: String, generationId: Int, eventName: String, success: Boolean)
        fun onConsoleLog(extensionId: String, generationId: Int, level: String, message: String)
    }

    data class PerWorkerCallbacks(
        val hostApiHandler: (apiName: String, requestId: String, payloadJson: String) -> Unit,
        val consoleHandler: (level: String, message: String) -> Unit,
        val timerSetHandler: (isInterval: Boolean, delayMs: Long, timerId: Int) -> Unit,
        val timerClearHandler: (timerId: Int) -> Unit
    )

    @Volatile private var hostApiHandler: HostApiHandler? = null
    @Volatile private var workerEventListener: WorkerEventListener? = null
    private val workerCallbacks = java.util.concurrent.ConcurrentHashMap<String, PerWorkerCallbacks>()
    private val hostApiThreadCounter = AtomicInteger(1)

    // Native callbacks must not synchronously re-enter the V8 isolate while it holds
    // its context mutex. Fast control-plane calls (listener registration, keepalive, timers)
    // run inline without blocking. General Chrome host API calls are dispatched off the JNI
    // stack onto a bounded multi-thread pool so a slow payload spill or stalled Binder call
    // can never head-of-line block unrelated indexeddb/storage/fetch calls.
    private val callbackExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OrionV8Bridge").apply { isDaemon = true }
    }
    private val hostApiExecutor: ExecutorService = ThreadPoolExecutor(
        HOST_API_CORE_THREADS,
        HOST_API_MAX_THREADS,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        { r -> Thread(r, "OrionV8HostApi-${hostApiThreadCounter.getAndIncrement()}").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }

    private fun workerKey(extensionId: String, generationId: Int): String = "$extensionId#$generationId"

    fun registerWorkerCallbacks(extensionId: String, generationId: Int, callbacks: PerWorkerCallbacks) {
        workerCallbacks[workerKey(extensionId, generationId)] = callbacks
    }

    fun unregisterWorkerCallbacks(extensionId: String, generationId: Int) {
        workerCallbacks.remove(workerKey(extensionId, generationId))
    }

    fun setHostApiHandler(handler: HostApiHandler?) {
        this.hostApiHandler = handler
    }

    fun setWorkerEventListener(listener: WorkerEventListener?) {
        this.workerEventListener = listener
    }

    @JvmStatic
    fun onHostApiCallFromNative(extensionId: String, generationId: Int, apiName: String, requestId: String, payloadJson: String) {
        val enqueuedNs = System.nanoTime()
        val payloadBytes = payloadJson.length
        val perWorker = workerCallbacks[workerKey(extensionId, generationId)]
        val isSyncControlCall = apiName == "runtime.registerEventListener" ||
            apiName == "runtime.unregisterEventListener" ||
            apiName == "runtime.keepalive" ||
            apiName == "runtime.setTimer" ||
            apiName == "runtime.clearTimer"

        val dispatch = {
            val startedNs = System.nanoTime()
            val queueMs = (startedNs - enqueuedNs) / 1_000_000L
            runCatching {
                when (apiName) {
                    "runtime.setTimer" -> {
                        val args = runCatching { org.json.JSONObject(payloadJson).optJSONArray("args") }.getOrNull()
                        if (perWorker != null && args != null && args.length() >= 3) {
                            perWorker.timerSetHandler(
                                args.optBoolean(0, false),
                                args.optLong(1, 0L),
                                args.optInt(2, 0)
                            )
                            return@runCatching
                        }
                    }
                    "runtime.clearTimer" -> {
                        val args = runCatching { org.json.JSONObject(payloadJson).optJSONArray("args") }.getOrNull()
                        if (perWorker != null && args != null && args.length() >= 1) {
                            perWorker.timerClearHandler(args.optInt(0, 0))
                            return@runCatching
                        }
                    }
                }
                if (perWorker != null) {
                    perWorker.hostApiHandler(apiName, requestId, payloadJson)
                }
                hostApiHandler?.onHostApiCall(extensionId, generationId, apiName, requestId, payloadJson)
            }.onFailure { err ->
                Log.e(TAG, "Host API dispatch failed for $extensionId/$apiName/$requestId", err)
            }
            val execMs = (System.nanoTime() - startedNs) / 1_000_000L
            if (!isSyncControlCall && (queueMs >= SLOW_STAGE_WARN_MS || execMs >= SLOW_STAGE_WARN_MS ||
                    apiName.startsWith("indexeddb.") || apiName == "runtime.fetch")) {
                val logMsg = "HOST_INGRESS ext=$extensionId gen=$generationId api=$apiName req=$requestId bytes=$payloadBytes queueMs=$queueMs execMs=$execMs"
                if (queueMs >= SLOW_STAGE_WARN_MS || execMs >= SLOW_STAGE_WARN_MS) Log.w(TAG, logMsg) else Log.d(TAG, logMsg)
            }
            Unit
        }

        if (isSyncControlCall) {
            dispatch()
        } else {
            hostApiExecutor.execute(dispatch)
        }
    }

    @JvmStatic
    fun onWorkerStartedFromNative(extensionId: String, generationId: Int, success: Boolean) {
        callbackExecutor.execute {
            runCatching { workerEventListener?.onWorkerStarted(extensionId, generationId, success) }
        }
    }

    @JvmStatic
    fun onWorkerErrorFromNative(extensionId: String, generationId: Int, error: String) {
        callbackExecutor.execute {
            Log.e(TAG, "Worker error from native: ext=$extensionId, gen=$generationId, err=$error")
            V8RuntimeDiagnostics.recordError(extensionId, error)
            runCatching { workerEventListener?.onWorkerError(extensionId, generationId, error) }
        }
    }

    @JvmStatic
    fun onEventHandledFromNative(extensionId: String, generationId: Int, eventName: String, success: Boolean) {
        callbackExecutor.execute {
            runCatching { workerEventListener?.onEventHandled(extensionId, generationId, eventName, success) }
        }
    }

    @JvmStatic
    fun onConsoleLogFromNative(extensionId: String, generationId: Int, level: String, message: String) {
        val perWorker = workerCallbacks[workerKey(extensionId, generationId)]
        callbackExecutor.execute {
            Log.i(TAG, "[$level] [$extensionId:$generationId] $message")
            runCatching { perWorker?.consoleHandler?.invoke(level, message) }
            runCatching { workerEventListener?.onConsoleLog(extensionId, generationId, level, message) }
        }
    }
}
