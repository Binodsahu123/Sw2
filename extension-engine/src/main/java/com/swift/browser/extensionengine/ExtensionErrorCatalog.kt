package com.swift.browser.extensionengine

/**
 * Classifies runtime errors across V8 C++, AIDL IPC, host API routing,
 * network fetch, and headless WebView IndexedDB/Crypto proxy layers into
 * exact source coordinates (`sourceFile:lineNumber`), pipeline `stage`,
 * and an actionable `suggestedFix` for the Extension Developer Console.
 */
object ExtensionErrorCatalog {

    internal const val NO_RECEIVING_END_ERROR =
        "Could not establish connection. Receiving end does not exist."

    private val MESSAGING_PROBE_APIS = setOf(
        "tabs.sendMessage",
        "runtime.sendMessage",
        "tabs.connect",
        "runtime.connect"
    )

    /**
     * Chrome returns "Could not establish connection. Receiving end does not exist." as expected
     * control flow when broadcasting/probing tabs or extension contexts without a listener.
     * Uncaught rejections are still surfaced independently as EXCEPTION errors.
     */
    internal fun isExpectedMissingReceiverProbe(apiName: String, errorMessage: String?): Boolean {
        val trimmed = errorMessage?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return apiName.trim() in MESSAGING_PROBE_APIS && trimmed == NO_RECEIVING_END_ERROR
    }

    data class EnrichedErrorDiagnostic(
        val sourceFile: String?,
        val lineNumber: Int?,
        val columnNumber: Int?,
        val stage: String,
        val suggestedFix: String
    )

    private val fullUrlSourceRegex = Regex(
        """((?:orion|chrome-extension|swift-extension|https?|file)://[^\s:)\]]+\.(?:js|mjs|cjs|html)):(\d+)(?::(\d+))?"""
    )
    private val fileSourceRegex = Regex(
        """([\w./:@-]+\.(?:js|mjs|cjs|kt|java|cpp|h)):(\d+)(?::(\d+))?"""
    )

    fun enrich(
        message: String,
        apiName: String = "",
        explicitStage: String? = null,
        fallbackSourceFile: String? = null,
        fallbackLineNumber: Int? = null,
        throwable: Throwable? = null
    ): EnrichedErrorDiagnostic {
        val fullText = buildString {
            append(message)
            val stackText = throwable?.stackTraceToString()
            if (!stackText.isNullOrBlank()) {
                append('\n').append(stackText)
            }
        }
        val urlMatch = fullUrlSourceRegex.find(fullText)
        val fileMatch = if (urlMatch == null) fileSourceRegex.find(fullText) else null
        val match = urlMatch ?: fileMatch

        val ktFrame = if (match == null) {
            throwable?.stackTrace?.firstOrNull { frame ->
                frame.className.startsWith("com.swift.browser.") && frame.lineNumber > 0
            }
        } else null

        val sourceFile = match?.groupValues?.getOrNull(1)
            ?: ktFrame?.fileName
            ?: fallbackSourceFile
        val lineNumber = match?.groupValues?.getOrNull(2)?.toIntOrNull()
            ?: ktFrame?.lineNumber?.takeIf { it > 0 }
            ?: fallbackLineNumber
        val columnNumber = match?.groupValues?.getOrNull(3)?.takeIf { it.isNotBlank() }?.toIntOrNull()

        val stage = explicitStage?.takeIf { it.isNotBlank() } ?: inferStage(fullText, apiName)
        val fix = suggestFix(fullText, apiName, stage)

        return EnrichedErrorDiagnostic(
            sourceFile = sourceFile,
            lineNumber = lineNumber,
            columnNumber = columnNumber,
            stage = stage,
            suggestedFix = fix
        )
    }

    fun inferStage(message: String, apiName: String = ""): String = when {
        message.contains("HOST_CALL_PREP_ERROR", ignoreCase = true) ||
            message.contains("HOST_SERIALIZE_", ignoreCase = true) -> "JS_SERIALIZE"
        message.contains("bytes=-1") && message.contains("EXTENSION_API_REQUEST_TIMEOUT") -> "JS_SERIALIZE_OR_WATCHDOG"
        message.contains("EXTENSION_API_REQUEST_TIMEOUT") -> "JS_HOST_BRIDGE_WATCHDOG"
        message.contains("NATIVE_CPU_WATCHDOG_TIMEOUT") ||
            message.contains("V8_EXECUTION_TERMINATED") ||
            message.contains("V8_EXECUTION_TIMEOUT") -> "V8_CPU_WATCHDOG"
        message.contains("WEBVIEW_IDB_") || message.contains("IDBProxy") -> "WEBVIEW_IDB_PROXY"
        message.contains("HOST_CALL_ACK_FAILED") ||
            message.contains("HOST_API_FORWARD_FAILED") ||
            message.contains("HOST_API_PAYLOAD_DECODE_FAILED") ||
            message.contains("HOST_API_BUNDLE_DECODE_FAILED") ||
            message.contains("HOST_REQ_IPC") ||
            message.contains("HOST_REQ_RECV") -> "V8_BINDER_IPC"
        message.contains("REMOTE_V8_PROCESS_") ||
            message.contains("REMOTE_V8_BINDING_") ||
            message.contains("V8_CIRCUIT_BREAKER") ||
            message.contains("V8_STARTUP_TIMEOUT") -> "V8_WORKER_LIFECYCLE"
        message.contains("REQUEST_TIMEOUT") || message.contains("SW_REQUEST_TIMEOUT") -> "HOST_REQUEST_REGISTRY"
        apiName == "runtime.fetch" || message.contains("FETCH_") -> "HOST_NETWORK_FETCH"
        apiName.startsWith("indexeddb.") ||
            message.contains("VersionError") ||
            message.contains("NotFoundError") ||
            message.contains("ConstraintError") -> "INDEXEDDB_BACKEND"
        apiName.startsWith("runtime.crypto.") -> "SUBTLE_CRYPTO_PROXY"
        message.contains("Script compile error", ignoreCase = true) ||
            message.contains("Module instantiate", ignoreCase = true) ||
            message.contains("Module evaluate", ignoreCase = true) -> "V8_SCRIPT_EVAL"
        message.contains("Event listener error", ignoreCase = true) ||
            apiName.startsWith("runtime.on") ||
            apiName.startsWith("port.on") -> "EVENT_LISTENER_DISPATCH"
        message.contains("UnhandledPromiseRejection") -> "JS_ASYNC_PROMISE"
        else -> "HOST_API_DISPATCH"
    }

    fun suggestFix(message: String, apiName: String = "", stage: String = ""): String = when {
        message.contains("HOST_CALL_PREP_ERROR") ||
            (message.contains("bytes=-1") && message.contains("EXTENSION_API_REQUEST_TIMEOUT")) ->
            "JS argument/JSON serialization aborted before entering native host bridge (often O(N^2) object scan triggering the 15s V8 watchdog). Use fast acyclic JSON serialization or smaller write chunks."
        message.contains("PAYLOAD_TOO_LARGE") ->
            "Serialized host IPC payload exceeds 16 MiB limit (KiwiExtensionApiDispatcher / V8WorkerBootstrap). Split large IndexedDB or storage writes into smaller records."
        message.contains("NATIVE_CPU_WATCHDOG_TIMEOUT") ||
            message.contains("V8_EXECUTION_TERMINATED") ||
            message.contains("V8_EXECUTION_TIMEOUT") ->
            "V8 JS turn exceeded CPU watchdog timeout and was halted by TerminateExecution(). Yield long loops or move heavy transforms off a single synchronous microtask."
        message.contains("EXTENSION_API_REQUEST_TIMEOUT") ->
            "35s JS watchdog fired waiting for host reply. Inspect matching stage/API error or queueMs/execMs latency for upstream stall (WebView IDB proxy, Binder ACK, or network fetch)."
        message.contains("WEBVIEW_IDB_RENDERER_GONE") ->
            "Headless Android System WebView renderer exited/crashed; proxy auto-resets pending transactions. Retry IDB operation and inspect device RAM pressure."
        message.contains("WEBVIEW_IDB_TIMEOUT") ->
            "Headless WebView IndexedDB RPC timed out after 15s waiting for Chromium transaction completion. Check bytes, lastStage in debugState, and large payload size."
        message.contains("WEBVIEW_IDB_PROXY_UNAVAILABLE") ||
            message.contains("WEBVIEW_IDB_PROXY_INIT_TIMEOUT") ->
            "Headless WebView IDB proxy failed ready handshake; calls fell back to SQLite ExtensionIndexedDbStore. Check WebView initialization on Main thread."
        message.contains("IDBProxy JS error") ->
            "Uncaught JS error inside headless WebView proxy HTML (WebViewIndexedDbProxy.kt). Inspect structured-clone wire format or DOM IDB constraint."
        message.contains("VersionError") ->
            "Requested IndexedDB version is lower than stored schema version. Verify logical version persistence or open without downgrading version."
        message.contains("NotFoundError") ->
            "IndexedDB store/index missing for transaction. Ensure schema upgrades ran inside onupgradeneeded before transaction access."
        message.contains("HOST_CALL_ACK_FAILED") ||
            message.contains("HOST_API_FORWARD_FAILED") ||
            message.contains("HOST_API_PAYLOAD_DECODE_FAILED") ||
            message.contains("HOST_API_BUNDLE_DECODE_FAILED") ||
            message.contains("HOST_API_HANDLER_UNAVAILABLE") ||
            message.contains("HOST_API_DISPATCH_FAILED") ->
            "Binder/SharedMemory IPC failure between :v8worker and main app process. Check V8IpcPayloadCodec mode, Binder transaction size, or stale worker generation."
        message.contains("REMOTE_V8_PROCESS_DIED") ||
            message.contains("REMOTE_V8_PROCESS_DISCONNECTED") ||
            message.contains("REMOTE_V8_BINDING_DIED") ||
            message.contains("V8_CIRCUIT_BREAKER_QUARANTINED") ->
            "Isolated :v8worker OS process terminated unexpectedly. Inspect v8_crash_breadcrumb.log and clear quarantine / reload extension."
        message.contains("HOST_API_SLOW") ||
            message.contains("HOST_SERIALIZE_SLOW") ||
            message.contains("HOST_REQ_IPC") ||
            message.contains("HOST_REQ_RECV") ->
            "High latency in V8 serialization, SharedMemory IPC, or host queue. Monitor queueMs/execMs to prevent 15s/30s/35s watchdog cascade."
        message.contains("REQUEST_TIMEOUT") || message.contains("SW_REQUEST_TIMEOUT") ->
            "ServiceWorkerRegistry expired pending request at host timeout. Check active OkHttp call, proxy tunnel, or WebView IDB stall."
        message.contains("FETCH_ABORTED") ->
            "Fetch canceled via AbortController signal or host request expiry."
        apiName == "runtime.fetch" || message.contains("FETCH_FAILED") ->
            "OkHttp fetch failed in V8ServiceWorkerBackend. Verify network connectivity, DNS, TLS trust, proxy bypass rules, or target server status."
        message.contains("Event listener error") &&
            (message.contains("port.onDisconnect") || message.contains("runtime.onConnect")) ->
            "Port listener threw during connect/disconnect dispatch. Verify sender metadata (tab/frameId/url/origin) and listener map state before accessing port fields."
        message.contains("Event listener error") ->
            "Extension event listener threw an uncaught exception during dispatch. Inspect stack trace sourceFile/lineNumber and event payload shape."
        message.contains("UnhandledPromiseRejection") ->
            "Extension Promise rejected without a .catch() handler. Attach error handling at call site or inspect underlying API error message."
        message.contains("PERMISSION") || message.contains("NOT_ALLOWED") ->
            "Extension lacks manifest permission or host_permissions for this API/origin."
        stage == "V8_SCRIPT_EVAL" ->
            "Fix script syntax, ES module import path, or runtime polyfill mismatch at the reported file:line."
        else ->
            "Inspect reported sourceFile:lineNumber and requestId trace in Extension Developer Console."
    }
}
