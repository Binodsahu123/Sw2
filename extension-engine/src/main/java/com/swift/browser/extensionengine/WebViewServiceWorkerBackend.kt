package com.swift.browser.extensionengine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.swift.browser.extensionengine.origin.ExtensionUrl
import com.swift.browser.extensionengine.security.ExtensionWebMessageBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Real hidden-WebView execution backend for MV3 Extension Service Workers when the
 * isolated native `:v8worker` C++ V8 runtime is unavailable (for example, non-NDK
 * builds where `liborion_extension_v8.so` / `libNativeScript.so` are not packaged).
 *
 * Reuses the exact canonical extension infrastructure:
 * - [RuntimeBridge] (`ExtensionContextType.SERVICE_WORKER`)
 * - [ExtensionWebMessageBridge] + `SwiftExtensionBridge`
 * - [ExtensionDirectoryResolver] request interception on [ExtensionUrl.toWebViewOrigin]
 * - [ExtensionJsBridgeRouter], [ExtensionPermissionAdapter], [ExtensionProxyAdapter],
 *   [MessageBus], [PortManager], and [StorageManager]
 */
class WebViewServiceWorkerBackend(
    private val context: Context
) : ServiceWorkerExecutionBackend {

    companion object {
        private const val TAG = "WebViewSwBackend"
        private const val MODERN_BRIDGE_NAME = "__orionExtensionBridge"
        private const val STARTUP_TIMEOUT_MS = 12_000L
        private const val MODULE_POLL_INTERVAL_MS = 50L
    }

    private data class WorkerHost(
        val extension: ParsedExtension,
        val scriptPath: String,
        val generationId: Int,
        val isPrivate: Boolean,
        val isModule: Boolean,
        var webView: WebView? = null,
        var bridge: RuntimeBridge? = null,
        var documentStartHandler: ScriptHandler? = null,
        var fallbackBootstrapAttemptedUrl: String? = null,
        var running: Boolean = false,
        var disposed: Boolean = false,
        var startupDelivered: Boolean = false,
        var startupCallback: ((WorkerStartupResult, String?) -> Unit)? = null,
        var timeoutRunnable: Runnable? = null
    )

    private val main = Handler(Looper.getMainLooper())
    private val hosts = ConcurrentHashMap<String, WorkerHost>()

    private var runtimeBridgeProvider: ((Any) -> Any)? = null
    private var contextAwareRuntimeBridgeProvider: ((Any, ExtensionContextType) -> Any)? = null
    private var extensionBridgeProvider: ((Any, String, ExtensionContextType) -> Any)? = null
    private var networkPermissionChecker: ((String, String, Boolean) -> Boolean)? = null
    private var onWorkerCrashListener: ((String, String) -> Unit)? = null
    private var extensionRegistry: ExtensionRegistry? = null

    @Volatile
    var fallbackReason: String = "Native V8 runtime unavailable"
        internal set

    override fun getBackendType(): ServiceWorkerBackendType = ServiceWorkerBackendType.WEBVIEW

    fun setExtensionRegistry(registry: ExtensionRegistry) {
        this.extensionRegistry = registry
    }

    fun setExtensionBridgeProvider(provider: (Any, String, ExtensionContextType) -> Any) {
        this.extensionBridgeProvider = provider
    }

    override fun setRuntimeBridgeProvider(provider: (Any) -> Any) {
        this.runtimeBridgeProvider = provider
    }

    override fun setContextAwareRuntimeBridgeProvider(provider: (Any, ExtensionContextType) -> Any) {
        this.contextAwareRuntimeBridgeProvider = provider
    }

    override fun setNetworkPermissionChecker(checker: (String, String, Boolean) -> Boolean) {
        this.networkPermissionChecker = checker
    }

    override fun setOnWorkerCrashListener(listener: ((extensionId: String, reason: String) -> Unit)?) {
        this.onWorkerCrashListener = listener
    }

    fun updateBrowserDelegate(newDelegate: BrowserDelegate?) {
        for (host in hosts.values) {
            host.bridge?.delegate = newDelegate
        }
    }

    override fun startWorker(
        parsedExtension: ParsedExtension,
        scriptPath: String,
        generationId: Int,
        bootstrapScript: String,
        isPrivate: Boolean,
        onStartupResult: (WorkerStartupResult, String?) -> Unit
    ) {
        val extId = parsedExtension.id
        val normalizedPath = scriptPath.trim().removePrefix("/").ifBlank {
            parsedExtension.backgroundSpec.serviceWorker.trim().removePrefix("/")
        }
        if (normalizedPath.isBlank()) {
            recordDiagnostic(extId, parsedExtension.name, "error", "Startup failed: empty MV3 service_worker script path", "RUNTIME")
            onStartupResult(WorkerStartupResult.FAILED, "Missing MV3 service_worker script path")
            return
        }

        val isModule = parsedExtension.backgroundSpec.type.equals("module", ignoreCase = true)
        val extDir = ExtensionDirectoryResolver.getExtensionDir(context, extId, parsedExtension.name)
        val scriptFile = resolveExtensionScriptFile(extDir, normalizedPath)
        if (scriptFile == null || !scriptFile.isFile) {
            val msg = "Service worker script not found: $normalizedPath"
            recordDiagnostic(extId, parsedExtension.name, "error", msg, "RUNTIME")
            onStartupResult(WorkerStartupResult.FAILED, msg)
            return
        }

        val runStart = Runnable {
            // Stop any older generation for this extension before creating the replacement host.
            disposeHostInternal(extId)

            val host = WorkerHost(
                extension = parsedExtension,
                scriptPath = normalizedPath,
                generationId = generationId,
                isPrivate = isPrivate,
                isModule = isModule,
                startupCallback = onStartupResult
            )
            hosts[extId] = host

            val webView = try {
                WebView(context.applicationContext)
            } catch (t: Throwable) {
                completeStartup(host, WorkerStartupResult.FAILED, "Failed to create fallback worker WebView: ${t.message}")
                hosts.remove(extId, host)
                return@Runnable
            }
            host.webView = webView

            val timeoutRunnable = Runnable {
                if (!host.disposed && !host.startupDelivered) {
                    completeStartup(host, WorkerStartupResult.FAILED, "WebView fallback worker startup timed out ($normalizedPath)")
                    disposeHostInternal(extId)
                }
            }
            host.timeoutRunnable = timeoutRunnable
            main.postDelayed(timeoutRunnable, STARTUP_TIMEOUT_MS)

            configureWebView(webView, host, bootstrapScript)

            val origin = ExtensionUrl.toWebViewOrigin(extId)
            val generatedUrl = "$origin/_swift_mv3_sw_host.html"
            val html = buildWorkerHostHtml(extId, parsedExtension.name, normalizedPath, isModule)
            try {
                webView.loadDataWithBaseURL("$origin/", html, "text/html", "UTF-8", generatedUrl)
            } catch (t: Throwable) {
                completeStartup(host, WorkerStartupResult.FAILED, "Failed to load fallback worker host: ${t.message}")
                disposeHostInternal(extId)
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            runStart.run()
        } else {
            main.post(runStart)
        }
    }

    @SuppressLint("JavascriptInterface", "SetJavaScriptEnabled")
    private fun configureWebView(wv: WebView, host: WorkerHost, bootstrapScript: String) {
        val ext = host.extension
        val extId = ext.id
        val origin = ExtensionUrl.toWebViewOrigin(extId)

        val bridgeObj = extensionBridgeProvider?.invoke(wv, extId, ExtensionContextType.SERVICE_WORKER)
            ?: contextAwareRuntimeBridgeProvider?.invoke(wv, ExtensionContextType.SERVICE_WORKER)
            ?: runtimeBridgeProvider?.invoke(wv)
        val bridge = bridgeObj as? RuntimeBridge
        host.bridge = bridge

        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.databaseEnabled = false
        wv.settings.allowFileAccess = false
        wv.settings.allowContentAccess = false
        runCatching {
            wv.settings.allowFileAccessFromFileURLs = false
            wv.settings.allowUniversalAccessFromFileURLs = false
        }
        wv.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        runCatching {
            wv.settings.userAgentString =
                com.swift.browser.desktopengine.useragent.UserAgentManager.getMobileUserAgent(context)
        }
        wv.setBackgroundColor(Color.TRANSPARENT)
        wv.tag = bridge ?: ExtensionContextType.SERVICE_WORKER

        if (bridge != null) {
            wv.addJavascriptInterface(bridge, "SwiftExtensionBridge")
            if (ExtensionWebMessageBridge.isWebMessageListenerSupported()) {
                runCatching {
                    ExtensionWebMessageBridge.setupWebMessageListener(
                        webView = wv,
                        listenerName = MODERN_BRIDGE_NAME,
                        allowedOrigins = setOf(origin),
                        world = null
                    ) { payload, sourceOrigin, isMainFrame, _ ->
                        if (!isMainFrame || !sourceOrigin.equals(origin, ignoreCase = true)) {
                            return@setupWebMessageListener
                        }
                        runCatching {
                            val root = JSONObject(payload)
                            bridge.postWebMessage(payload, root.optString("callbackId", ""))
                        }
                    }
                }.onFailure {
                    Log.w(TAG, "Modern WebMessage bridge unavailable for fallback SW $extId", it)
                }
            }
        }

        val preamble = buildServiceWorkerShimJs(extId, origin, host.scriptPath)
        val fullBootstrap = "$preamble\n$bootstrapScript"

        host.documentStartHandler = try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(wv, fullBootstrap, setOf(origin))
            } else {
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Document-start script unavailable for fallback SW $extId", t)
            null
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                consoleMessage ?: return true
                val level = consoleMessage.messageLevel()?.name ?: "LOG"
                val message = consoleMessage.message().orEmpty()
                val formatted = "$message (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})"
                val normLevel = when (level.uppercase()) {
                    "ERROR" -> "error"
                    "WARNING" -> "warn"
                    else -> "info"
                }
                recordDiagnostic(extId, ext.name, normLevel, formatted, "CONSOLE")
                return true
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (host.documentStartHandler == null && view != null && url != null && host.fallbackBootstrapAttemptedUrl != url) {
                    host.fallbackBootstrapAttemptedUrl = url
                    runCatching { view.evaluateJavascript(fullBootstrap, null) }
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return true
                return !ExtensionUrl.isWebViewExtensionUrl(url) || !url.startsWith("$origin/")
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (!ExtensionUrl.isWebViewExtensionUrl(url)) return null
                val parsed = ExtensionUrl.parseExtensionUrl(url) ?: return null
                if (!parsed.extensionId.equals(extId, ignoreCase = true)) return null
                val initiator = request.requestHeaders?.get("Origin")
                    ?: request.requestHeaders?.get("Referer")
                return ExtensionDirectoryResolver.handleExtensionRequest(
                    context = context,
                    urlStr = url,
                    isPrivate = host.isPrivate,
                    initiatorUrlStr = initiator
                )
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view == null || host.disposed || host.startupDelivered) return
                executeWorkerEntry(host, view, bootstrapScript)
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (host.disposed) return true
                val reason = "WEBVIEW_SW_RENDER_PROCESS_GONE (didCrash=${detail?.didCrash()})"
                recordDiagnostic(extId, ext.name, "error", reason, "RUNTIME")
                if (!host.startupDelivered) {
                    completeStartup(host, WorkerStartupResult.FAILED, reason)
                }
                disposeHostInternal(extId)
                onWorkerCrashListener?.invoke(extId, reason)
                return true
            }
        }
    }

    private fun executeWorkerEntry(host: WorkerHost, webView: WebView, bootstrapScript: String) {
        val ext = host.extension
        val extId = ext.id
        val origin = ExtensionUrl.toWebViewOrigin(extId)
        val scriptPathQuoted = JSONObject.quote(host.scriptPath)
        val extIdQuoted = JSONObject.quote(extId)

        if (host.isModule) {
            val pollStart = System.currentTimeMillis()
            val pollRunnable = object : Runnable {
                override fun run() {
                    if (host.disposed || host.startupDelivered) return
                    webView.evaluateJavascript("window.__swiftSwModuleState || 'pending'") { raw ->
                        if (host.disposed || host.startupDelivered) return@evaluateJavascript
                        val state = raw?.trim()?.trim('"') ?: "pending"
                        when {
                            state == "ready" -> {
                                host.running = true
                                recordDiagnostic(
                                    extId,
                                    ext.name,
                                    "info",
                                    "WebView MV3 Service Worker started (module, gen=${host.generationId}, fallback: $fallbackReason)",
                                    "RUNTIME"
                                )
                                completeStartup(host, WorkerStartupResult.SUCCESS, null)
                            }
                            state.startsWith("error:") -> {
                                val err = state.removePrefix("error:").ifBlank { "Module execution failed" }
                                recordDiagnostic(extId, ext.name, "error", "Module SW error: $err", "RUNTIME")
                                completeStartup(host, WorkerStartupResult.FAILED, err)
                                disposeHostInternal(extId)
                            }
                            System.currentTimeMillis() - pollStart > STARTUP_TIMEOUT_MS -> {
                                completeStartup(host, WorkerStartupResult.FAILED, "Module SW startup timed out")
                                disposeHostInternal(extId)
                            }
                            else -> main.postDelayed(this, MODULE_POLL_INTERVAL_MS)
                        }
                    }
                }
            }
            val bindJs = buildContextBindingJs(extId, origin, host.scriptPath, bootstrapScript)
            webView.evaluateJavascript(bindJs) {
                if (!host.disposed && !host.startupDelivered) {
                    val moduleEntryUrl = JSONObject.quote("$origin/${host.scriptPath}")
                    val importJs = """
                        (function() {
                            window.__swiftSwModuleState = 'loading';
                            import($moduleEntryUrl).then(function() {
                                window.__swiftSwModuleState = 'ready';
                            }).catch(function(e) {
                                var msg = String((e && (e.stack || e.message)) || e || 'module import error');
                                console.error("MV3 fallback module SW error:", msg);
                                window.__swiftSwModuleState = 'error:' + msg;
                            });
                        })();
                    """.trimIndent()
                    runCatching { webView.evaluateJavascript(importJs, null) }
                    main.postDelayed(pollRunnable, MODULE_POLL_INTERVAL_MS)
                }
            }
            return
        }

        val extDir = ExtensionDirectoryResolver.getExtensionDir(context, extId, ext.name)
        val scriptFile = resolveExtensionScriptFile(extDir, host.scriptPath)
        val code = runCatching { scriptFile?.readText(Charsets.UTF_8).orEmpty() }.getOrDefault("")
        if (code.isBlank()) {
            val msg = "Service worker script empty or unreadable: ${host.scriptPath}"
            recordDiagnostic(extId, ext.name, "error", msg, "RUNTIME")
            completeStartup(host, WorkerStartupResult.FAILED, msg)
            disposeHostInternal(extId)
            return
        }

        val bindJs = buildContextBindingJs(extId, origin, host.scriptPath, bootstrapScript)
        val wrapper = """
            (function() {
                try {
                    $bindJs
                    (function() {
                        $code
                    }).call(self);
                    return JSON.stringify({ ok: true });
                } catch (e) {
                    var msg = String((e && (e.stack || e.message)) || e || 'worker script error');
                    console.error("MV3 fallback SW error in " + $scriptPathQuoted, msg);
                    try {
                        if (typeof window._orionPostMessage === 'function') {
                            window._orionPostMessage("runtime.reportCrash", [msg], "", $extIdQuoted);
                        }
                    } catch (_) {}
                    return JSON.stringify({ ok: false, error: msg });
                }
            })();
        """.trimIndent()

        try {
            webView.evaluateJavascript(wrapper) { raw ->
                if (host.disposed || host.startupDelivered) return@evaluateJavascript
                val decoded = runCatching {
                    val v = org.json.JSONTokener(raw ?: "null").nextValue()
                    if (v is String) v else raw.orEmpty()
                }.getOrDefault(raw.orEmpty())
                val obj = runCatching { JSONObject(decoded.ifBlank { "{}" }) }.getOrNull()
                if (obj?.optBoolean("ok", false) == true) {
                    host.running = true
                    recordDiagnostic(
                        extId,
                        ext.name,
                        "info",
                        "WebView MV3 Service Worker started (classic, gen=${host.generationId}, fallback: $fallbackReason)",
                        "RUNTIME"
                    )
                    completeStartup(host, WorkerStartupResult.SUCCESS, null)
                } else {
                    val err = obj?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: "Fallback classic worker evaluation failed"
                    recordDiagnostic(extId, ext.name, "error", err, "RUNTIME")
                    completeStartup(host, WorkerStartupResult.FAILED, err)
                    disposeHostInternal(extId)
                }
            }
        } catch (t: Throwable) {
            completeStartup(host, WorkerStartupResult.FAILED, "Fallback worker eval threw: ${t.message}")
            disposeHostInternal(extId)
        }
    }

    override fun evaluateEvent(
        extensionId: String,
        generationId: Int,
        eventName: String,
        payload: Any?,
        callback: ((Boolean) -> Unit)?
    ) {
        val runDispatch = Runnable {
            val host = hosts[extensionId]
            val webView = host?.webView
            if (host == null || host.disposed || !host.running || webView == null || host.generationId != generationId) {
                callback?.invoke(false)
                return@Runnable
            }
            val payloadJson = when (payload) {
                is JSONObject -> payload.toString()
                is JSONArray -> payload.toString()
                is String -> if (payload.startsWith("{") || payload.startsWith("[")) payload else JSONObject.quote(payload)
                null -> "{}"
                else -> JSONObject.wrap(payload)?.toString() ?: JSONObject.quote(payload.toString())
            }
            val extIdQuoted = JSONObject.quote(extensionId)
            val eventQuoted = JSONObject.quote(eventName)
            val js = """
                (function() {
                    try {
                        var data = $payloadJson;
                        if (typeof window._swiftDispatchEvent === 'function') {
                            window._swiftDispatchEvent($extIdQuoted, $eventQuoted, data);
                            return true;
                        }
                        return false;
                    } catch (e) {
                        console.error("MV3 fallback event dispatch failed for " + $eventQuoted, e);
                        return false;
                    }
                })();
            """.trimIndent()
            try {
                webView.evaluateJavascript(js) { raw ->
                    val ok = raw?.trim() == "true"
                    callback?.invoke(ok)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "evaluateEvent failed for $extensionId/$eventName", t)
                callback?.invoke(false)
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            runDispatch.run()
        } else {
            main.post(runDispatch)
        }
    }

    override fun stopWorker(extensionId: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            disposeHostInternal(extensionId)
        } else {
            main.post { disposeHostInternal(extensionId) }
        }
    }

    override fun stopAll() {
        val ids = hosts.keys.toList()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ids.forEach { disposeHostInternal(it) }
        } else {
            main.post { ids.forEach { disposeHostInternal(it) } }
        }
    }

    override fun isWorkerRunning(extensionId: String): Boolean {
        val host = hosts[extensionId] ?: return false
        return host.running && !host.disposed
    }

    override fun getWorkerGeneration(extensionId: String): Int = hosts[extensionId]?.generationId ?: 0

    private fun completeStartup(host: WorkerHost, result: WorkerStartupResult, error: String?) {
        if (host.startupDelivered) return
        host.startupDelivered = true
        host.timeoutRunnable?.let { main.removeCallbacks(it) }
        host.timeoutRunnable = null
        val cb = host.startupCallback
        host.startupCallback = null
        cb?.invoke(result, error)
    }

    private fun disposeHostInternal(extensionId: String) {
        val host = hosts.remove(extensionId) ?: return
        host.disposed = true
        host.running = false
        host.timeoutRunnable?.let { main.removeCallbacks(it) }
        host.timeoutRunnable = null
        if (!host.startupDelivered) {
            completeStartup(host, WorkerStartupResult.FAILED, "Worker stopped before startup completed")
        }
        runCatching { host.documentStartHandler?.remove() }
        host.documentStartHandler = null
        host.webView?.let { wv ->
            runCatching {
                if (ExtensionWebMessageBridge.isWebMessageListenerSupported()) {
                    WebViewCompat.removeWebMessageListener(wv, MODERN_BRIDGE_NAME)
                }
            }
            runCatching { wv.removeJavascriptInterface("SwiftExtensionBridge") }
            runCatching { wv.stopLoading() }
            runCatching { wv.destroy() }
        }
        host.webView = null
        runCatching { host.bridge?.dispose() }
        host.bridge = null
    }

    private fun resolveExtensionScriptFile(extDir: File, relativePath: String): File? {
        val clean = relativePath.trim().removePrefix("/")
        if (clean.isBlank() || clean.contains("..")) return null
        val canonicalBase = runCatching { extDir.canonicalFile }.getOrNull() ?: return null
        val candidate = runCatching { File(canonicalBase, clean).canonicalFile }.getOrNull() ?: return null
        if (!candidate.path.startsWith(canonicalBase.path + File.separator) && candidate.path != canonicalBase.path) {
            return null
        }
        return candidate
    }

    private fun buildWorkerHostHtml(extId: String, name: String, scriptPath: String, isModule: Boolean): String {
        val safeName = name.replace("<", "&lt;").replace(">", "&gt;")
        return """
            <!doctype html>
            <html>
            <head>
                <meta charset="utf-8">
                <title>$safeName (MV3 SW Fallback)</title>
            </head>
            <body><!-- ext=$extId script=$scriptPath module=$isModule --></body>
            </html>
        """.trimIndent()
    }

    private fun buildServiceWorkerShimJs(extId: String, origin: String, scriptPath: String): String {
        val baseDir = scriptPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        val baseUrlQuoted = JSONObject.quote("$origin/$baseDir")
        val originQuoted = JSONObject.quote(origin)
        val extIdQuoted = JSONObject.quote(extId)
        return """
            window._isServiceWorkerContext = true;
            window._swiftFallbackSwExtId = $extIdQuoted;
            if (typeof self.skipWaiting !== 'function') {
                self.skipWaiting = function() { return Promise.resolve(); };
            }
            if (typeof self.clients === 'undefined') {
                self.clients = {
                    claim: function() { return Promise.resolve(); },
                    matchAll: function() { return Promise.resolve([]); },
                    get: function() { return Promise.resolve(undefined); },
                    openWindow: function(url) {
                        var b = self.browser || self.chrome;
                        if (b && b.tabs && typeof b.tabs.create === 'function') {
                            return b.tabs.create({ url: url });
                        }
                        return Promise.resolve(null);
                    }
                };
            }
            if (typeof self.registration === 'undefined') {
                self.registration = {
                    scope: $originQuoted + '/',
                    update: function() { return Promise.resolve(); },
                    unregister: function() { return Promise.resolve(false); },
                    showNotification: function() { return Promise.resolve(); }
                };
            }
            if (typeof self.importScripts !== 'function') {
                self.importScripts = function() {
                    var base = $baseUrlQuoted;
                    for (var i = 0; i < arguments.length; i++) {
                        var raw = String(arguments[i] || '').trim();
                        if (!raw) continue;
                        var resolved = raw;
                        try { resolved = new URL(raw, base).toString(); } catch (_) {}
                        var xhr = new XMLHttpRequest();
                        xhr.open('GET', resolved, false);
                        xhr.send(null);
                        if (xhr.status >= 200 && xhr.status < 300) {
                            (0, eval)(xhr.responseText + "\n//# sourceURL=" + resolved);
                        } else {
                            throw new Error("importScripts failed (" + xhr.status + "): " + resolved);
                        }
                    }
                };
            }
        """.trimIndent()
    }

    private fun buildContextBindingJs(
        extId: String,
        origin: String,
        scriptPath: String,
        bootstrapScript: String
    ): String {
        val extIdQuoted = JSONObject.quote(extId)
        val shim = buildServiceWorkerShimJs(extId, origin, scriptPath)
        val bootstrapBlock = if (bootstrapScript.isNotBlank()) {
            """
            if (typeof window._swiftGetExtensionContext === 'undefined') {
                $bootstrapScript
            }
            """.trimIndent()
        } else ""
        return """
            $shim
            $bootstrapBlock
            window._swiftExtensionContexts = window._swiftExtensionContexts || {};
            var _extKey = $extIdQuoted;
            var browser = (typeof window._swiftGetExtensionContext === 'function')
                ? (window._swiftExtensionContexts[_extKey] || window._swiftGetExtensionContext(_extKey))
                : (window.browser || window.chrome);
            if (browser) {
                window._swiftExtensionContexts[_extKey] = browser;
                var chrome = browser;
                window.chrome = chrome;
                window.browser = browser;
                self.chrome = chrome;
                self.browser = browser;
            }
        """.trimIndent()
    }

    private fun recordDiagnostic(
        extensionId: String,
        extensionName: String,
        level: String,
        message: String,
        category: String
    ) {
        val upper = when (level.lowercase()) {
            "error" -> "ERROR"
            "warn", "warning" -> "WARN"
            else -> "INFO"
        }
        runCatching {
            ExtensionDebuggerEngine.instance.recordEvent(
                ExtensionDiagnosticEvent(
                    timestamp = System.currentTimeMillis(),
                    extensionId = extensionId,
                    extensionName = extensionName,
                    context = ExtensionContextType.SERVICE_WORKER.name,
                    apiOrEventName = if (category == "CONSOLE") "console.${level.lowercase()}" else "service_worker.fallback",
                    category = category,
                    level = upper,
                    success = upper != "ERROR",
                    details = if (upper == "ERROR") "" else message,
                    errorMessage = if (upper == "ERROR") message else null
                )
            )
        }
    }
}
