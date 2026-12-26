package com.swift.browser.extensionengine

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebMessagePortCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared headless Android System WebView proxy that executes `:v8worker` IndexedDB operations
 * on Chromium's real native `window.indexedDB` (Blink + LevelDB) over a secure HTTPS virtual origin
 * (`https://appassets.androidplatform.net/idb-proxy/index.html`).
 *
 * Security & Isolation:
 * - Every database name is prefixed with `__ext_<extensionId>__` on the Kotlin side so extensions
 *   can never read or delete each other's databases.
 * - Uses Jetpack `WebViewCompat.addWebMessageListener` scoped strictly to the proxy origin.
 * - Entire MV3 Service Worker JS stays isolated inside `:v8worker`; only `indexeddb.*` RPCs
 *   transit this single shared headless WebView.
 */
class WebViewIndexedDbProxy private constructor(
    context: Context
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reqSeq = AtomicLong(0L)
    private val initLock = Any()

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var pageReady = false

    @Volatile
    private var proxyChannelPort: WebMessagePortCompat? = null

    private val pendingReadyDeferreds = java.util.Collections.synchronizedList(mutableListOf<CompletableDeferred<Boolean>>())

    private val pendingCalls = ConcurrentHashMap<String, CompletableDeferred<Any?>>()

    @Volatile
    private var lastStage = "idle"

    fun debugState(): String = "pageReady=$pageReady hasWebView=${webView != null} hasPort=${proxyChannelPort != null} pending=${pendingCalls.size} lastStage=$lastStage"

    suspend fun dispatchAsync(extId: String, op: String, req: JSONObject): Any {
        lastStage = "ensure_ready:$op"
        ensureReadyAsync()
        val callId = "idb_${reqSeq.incrementAndGet()}"
        val payload = JSONObject(req.toString()).apply {
            put("__callId", callId)
            put("__extId", sanitizeExtId(extId))
            put("__op", op)
        }
        val deferred = CompletableDeferred<Any?>()
        pendingCalls[callId] = deferred

        val jsEnvelope = payload.toString()
        val payloadLen = jsEnvelope.length
        lastStage = "posting:$op:$payloadLen"
        mainHandler.post {
            val wv = webView
            if (wv == null) {
                deferred.completeExceptionally(IllegalStateException("WEBVIEW_IDB_PROXY_UNAVAILABLE"))
                return@post
            }
            val port = proxyChannelPort
            if (port != null) {
                lastStage = "port:$op:$payloadLen"
                val posted = runCatching { port.postMessage(WebMessageCompat(jsEnvelope)) }.isSuccess
                if (posted) return@post
            }
            lastStage = "eval:$op:$payloadLen"
            wv.evaluateJavascript("window.__orionIdbProxyHandle(${JSONObject.quote(jsEnvelope)});", null)
        }

        return try {
            withTimeout(RPC_TIMEOUT_MS) {
                val res = deferred.await() ?: JSONObject()
                lastStage = "done:$op"
                res
            }
        } catch (t: kotlinx.coroutines.TimeoutCancellationException) {
            throw IllegalStateException("WEBVIEW_IDB_TIMEOUT: indexeddb.$op (callId=$callId bytes=$payloadLen ${debugState()})")
        } finally {
            pendingCalls.remove(callId)
        }
    }

    private fun recordProxyDiagnostic(
        level: String,
        code: String,
        message: String,
        sourceFile: String,
        lineNumber: Int,
        throwable: Throwable? = null,
        extensionId: String = "WEBVIEW_IDB_PROXY"
    ) {
        val enriched = ExtensionErrorCatalog.enrich(
            message = message,
            apiName = "indexeddb.proxy",
            explicitStage = "WEBVIEW_IDB_PROXY",
            fallbackSourceFile = sourceFile,
            fallbackLineNumber = lineNumber,
            throwable = throwable
        )
        ExtensionDebuggerEngine.instance.recordEvent(
            ExtensionDiagnosticEvent(
                extensionId = extensionId,
                extensionName = if (extensionId == "WEBVIEW_IDB_PROXY") "WebView IndexedDB/Crypto Proxy" else extensionId,
                context = "SERVICE_WORKER",
                apiOrEventName = code,
                category = "STORAGE",
                level = level,
                success = level != "ERROR",
                details = "stage=${enriched.stage} source=${enriched.sourceFile}:${enriched.lineNumber} $message",
                errorMessage = if (level == "ERROR") message else null,
                sourceFile = enriched.sourceFile,
                lineNumber = enriched.lineNumber,
                columnNumber = enriched.columnNumber,
                stage = enriched.stage,
                suggestedFix = enriched.suggestedFix
            )
        )
    }

    suspend fun deleteAllForExtension(extId: String) {
        runCatching {
            dispatchAsync(extId, "deleteAllForExtension", JSONObject())
        }.onFailure {
            Log.w(TAG, "Failed to delete WebView IndexedDB databases for $extId", it)
            recordProxyDiagnostic(
                level = "WARN",
                code = "WEBVIEW_IDB_DELETE_FAILED",
                message = "Failed to delete WebView IndexedDB databases for $extId: ${it.message ?: it.javaClass.simpleName}",
                sourceFile = "WebViewIndexedDbProxy.kt",
                lineNumber = 114,
                throwable = it,
                extensionId = extId
            )
        }
    }

    private suspend fun ensureReadyAsync() {
        if (pageReady && webView != null) return
        val deferred = CompletableDeferred<Boolean>()
        synchronized(initLock) {
            if (pageReady && webView != null) return
            pendingReadyDeferreds.add(deferred)
            if (webView == null) {
                mainHandler.post { initWebViewOnMain() }
            }
        }
        val ready = try {
            withTimeout(INIT_TIMEOUT_MS) { deferred.await() }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            pendingReadyDeferreds.remove(deferred)
            false
        }
        if (!ready || !pageReady) {
            throw IllegalStateException("WEBVIEW_IDB_PROXY_INIT_TIMEOUT")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebViewOnMain() {
        if (webView != null) return
        try {
            val wv = WebView(appContext)
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                @Suppress("DEPRECATION")
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = true
            }
            wv.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        val msg = consoleMessage.message().orEmpty()
                        Log.w(TAG, "IDBProxy JS error: $msg")
                        recordProxyDiagnostic(
                            level = "ERROR",
                            code = "WEBVIEW_IDB_JS_ERROR",
                            message = "IDBProxy JS error: $msg",
                            sourceFile = consoleMessage.sourceId()?.takeIf { it.isNotBlank() } ?: "WebViewIndexedDbProxy.kt",
                            lineNumber = consoleMessage.lineNumber().takeIf { it > 0 } ?: 156
                        )
                    }
                    return true
                }
            }
            wv.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    val uri = request.url ?: return null
                    if (uri.scheme == "https" && uri.host == PROXY_HOST && uri.path == PROXY_PATH) {
                        return WebResourceResponse(
                            "text/html",
                            "utf-8",
                            ByteArrayInputStream(PROXY_HTML.toByteArray(Charsets.UTF_8))
                        )
                    }
                    // Block any unexpected external requests from the headless proxy page.
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    Log.e(TAG, "IDBProxy WebView renderer exited (didCrash=${detail?.didCrash()}); resetting proxy state")
                    recordProxyDiagnostic(
                        level = "ERROR",
                        code = "WEBVIEW_IDB_RENDERER_GONE",
                        message = "WEBVIEW_IDB_RENDERER_GONE: IDBProxy WebView renderer exited (didCrash=${detail?.didCrash()})",
                        sourceFile = "WebViewIndexedDbProxy.kt",
                        lineNumber = 179
                    )
                    resetDeadWebView()
                    return true
                }
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                WebViewCompat.addWebMessageListener(
                    wv,
                    "idbProxyBridge",
                    setOf(PROXY_ORIGIN)
                ) { _, message, sourceOrigin, isMainFrame, _ ->
                    if (!isMainFrame || sourceOrigin.toString() != PROXY_ORIGIN) return@addWebMessageListener
                    handleProxyMessage(message.data ?: return@addWebMessageListener)
                }
            } else {
                wv.addJavascriptInterface(LegacyBridge { handleProxyMessage(it) }, "idbProxyLegacyBridge")
            }
            webView = wv
            wv.loadUrl(PROXY_URL)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize WebViewIndexedDbProxy", t)
            recordProxyDiagnostic(
                level = "ERROR",
                code = "WEBVIEW_IDB_PROXY_UNAVAILABLE",
                message = "WEBVIEW_IDB_PROXY_UNAVAILABLE: Failed to initialize WebViewIndexedDbProxy (${t.message ?: t.javaClass.simpleName})",
                sourceFile = "WebViewIndexedDbProxy.kt",
                lineNumber = 199,
                throwable = t
            )
            notifyReady(success = false)
        }
    }

    private fun attachWebMessageChannelOnMain() {
        val wv = webView ?: return
        if (proxyChannelPort != null) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.CREATE_WEB_MESSAGE_CHANNEL) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.POST_WEB_MESSAGE)
        ) {
            return
        }
        runCatching {
            val channel = WebViewCompat.createWebMessageChannel(wv)
            val mainPort = channel[0]
            val pagePort = channel[1]
            mainPort.setWebMessageCallback(object : WebMessagePortCompat.WebMessageCallbackCompat() {
                override fun onMessage(port: WebMessagePortCompat, message: WebMessageCompat?) {
                    val data = message?.data ?: return
                    handleProxyMessage(data)
                }
            })
            WebViewCompat.postWebMessage(
                wv,
                WebMessageCompat("__orion_init_port__", arrayOf(pagePort)),
                Uri.parse(PROXY_ORIGIN)
            )
            proxyChannelPort = mainPort
            Log.i(TAG, "Attached persistent WebMessagePortCompat channel to headless IDB proxy")
        }.onFailure { err ->
            Log.w(TAG, "Failed attaching WebMessagePortCompat channel; using evaluateJavascript fallback", err)
            recordProxyDiagnostic(
                level = "WARN",
                code = "WEBVIEW_IDB_PORT_FALLBACK",
                message = "Failed attaching WebMessagePortCompat channel; using evaluateJavascript fallback (${err.message ?: err.javaClass.simpleName})",
                sourceFile = "WebViewIndexedDbProxy.kt",
                lineNumber = 230,
                throwable = err
            )
        }
    }

    private fun resetDeadWebView() {
        val oldWebView: WebView?
        synchronized(initLock) {
            pageReady = false
            runCatching { proxyChannelPort?.close() }
            proxyChannelPort = null
            oldWebView = webView
            webView = null
            val readySnapshot = pendingReadyDeferreds.toList()
            pendingReadyDeferreds.clear()
            readySnapshot.forEach { it.complete(false) }
        }
        val keys = pendingCalls.keys.toList()
        for (callId in keys) {
            pendingCalls.remove(callId)?.completeExceptionally(IllegalStateException("WEBVIEW_IDB_RENDERER_GONE"))
        }
        if (oldWebView != null) {
            runCatching { oldWebView.destroy() }
        }
    }

    private fun handleProxyMessage(raw: String) {
        try {
            val msg = JSONObject(raw)
            if (msg.optString("type") == "ready") {
                lastStage = "ready"
                mainHandler.post { attachWebMessageChannelOnMain() }
                notifyReady(success = true)
                return
            }
            val callId = msg.optString("__callId", "")
            if (callId.isEmpty()) return
            val pending = pendingCalls.remove(callId) ?: return
            if (msg.has("error") && !msg.isNull("error")) {
                pending.completeExceptionally(IllegalStateException(msg.optString("error", "UnknownError")))
            } else {
                pending.complete(msg.opt("result") ?: JSONObject())
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Malformed IDBProxy message", t)
            recordProxyDiagnostic(
                level = "WARN",
                code = "WEBVIEW_IDB_MALFORMED_MESSAGE",
                message = "Malformed IDBProxy message: ${t.message ?: t.javaClass.simpleName}",
                sourceFile = "WebViewIndexedDbProxy.kt",
                lineNumber = 273,
                throwable = t
            )
        }
    }

    private fun notifyReady(success: Boolean) {
        synchronized(initLock) {
            pageReady = success
            val snapshot = pendingReadyDeferreds.toList()
            pendingReadyDeferreds.clear()
            snapshot.forEach { it.complete(success) }
        }
    }

    private class LegacyBridge(private val onMessage: (String) -> Unit) {
        @android.webkit.JavascriptInterface
        fun postMessage(data: String) = onMessage(data)
    }

    private fun sanitizeExtId(extId: String): String {
        return extId.lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z0-9_-]"), "_")
    }

    companion object {
        private const val TAG = "WebViewIndexedDbProxy"
        private const val PROXY_HOST = "appassets.androidplatform.net"
        private const val PROXY_ORIGIN = "https://$PROXY_HOST"
        private const val PROXY_PATH = "/idb-proxy/index.html"
        private const val PROXY_URL = "$PROXY_ORIGIN$PROXY_PATH"
        private const val INIT_TIMEOUT_MS = 10_000L
        private const val RPC_TIMEOUT_MS = 15_000L

        @Volatile
        private var INSTANCE: WebViewIndexedDbProxy? = null

        fun getInstance(context: Context): WebViewIndexedDbProxy {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: WebViewIndexedDbProxy(context.applicationContext).also { INSTANCE = it }
            }
        }

        private val PROXY_HTML = """
            <!doctype html>
            <html>
            <head><meta charset="utf-8"><title>IDBProxy</title></head>
            <body>
            <script>
            (function() {
              'use strict';
              var LOGICAL_VERSIONS_KEY = '__orion_idb_logical_versions__';
              var dbs = Object.create(null); // prefixedName -> IDBDatabase
              var pendingMeta = Object.create(null); // prefixedName -> persistent logical version tracker
              try {
                var savedMeta = JSON.parse(window.localStorage.getItem(LOGICAL_VERSIONS_KEY) || '{}');
                if (savedMeta && typeof savedMeta === 'object') {
                  Object.keys(savedMeta).forEach(function(k) {
                    var v = Number(savedMeta[k]);
                    if (v > 0) pendingMeta[k] = v;
                  });
                }
              } catch (_) {}
              function saveLogicalVersions() {
                try {
                  window.localStorage.setItem(LOGICAL_VERSIONS_KEY, JSON.stringify(pendingMeta));
                  return true;
                } catch (e) {
                  throw new DOMException('Failed to persist IndexedDB logical version metadata: ' + (e && e.message ? e.message : e), 'UnknownError');
                }
              }
              var cryptoKeys = Object.create(null); // extId -> { keyId: CryptoKey }
              var cryptoKeySeq = 0;

              function getExtKeyMap(extId) {
                if (!cryptoKeys[extId]) cryptoKeys[extId] = Object.create(null);
                return cryptoKeys[extId];
              }

              function storeCryptoKey(extId, key) {
                var id = 'ck_' + (++cryptoKeySeq);
                getExtKeyMap(extId)[id] = key;
                return {
                  __keyId: id,
                  type: key.type,
                  extractable: !!key.extractable,
                  algorithm: key.algorithm,
                  usages: Array.isArray(key.usages) ? key.usages.slice() : []
                };
              }

              function getCryptoKey(extId, keyId) {
                var map = cryptoKeys[extId];
                var key = map && map[String(keyId || '')];
                if (!key) throw new DOMException('CryptoKey handle not found or expired', 'InvalidAccessError');
                return key;
              }

              function b64ToBuf(b64) {
                if (!b64) return new Uint8Array(0).buffer;
                var bin = atob(b64);
                var bytes = new Uint8Array(bin.length);
                for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
                return bytes.buffer;
              }

              function bufToB64(buf) {
                var bytes = buf instanceof Uint8Array ? buf : new Uint8Array(buf || 0);
                var CHUNK = 0x8000;
                var parts = [];
                for (var i = 0; i < bytes.length; i += CHUNK) {
                  var sub = bytes.subarray(i, Math.min(i + CHUNK, bytes.length));
                  parts.push(String.fromCharCode.apply(null, sub));
                }
                return btoa(parts.join(''));
              }

              var __TYPED_ARRAYS = {
                Int8Array: Int8Array,
                Uint8Array: Uint8Array,
                Uint8ClampedArray: Uint8ClampedArray,
                Int16Array: Int16Array,
                Uint16Array: Uint16Array,
                Int32Array: Int32Array,
                Uint32Array: Uint32Array,
                Float32Array: Float32Array,
                Float64Array: Float64Array
              };
              if (typeof BigInt64Array === 'function') __TYPED_ARRAYS.BigInt64Array = BigInt64Array;
              if (typeof BigUint64Array === 'function') __TYPED_ARRAYS.BigUint64Array = BigUint64Array;

              function scDecode(wire) {
                var table = Object.create(null);
                function dec(node) {
                  if (node === null || typeof node !== 'object') return node;
                  if (Array.isArray(node)) {
                    var arr = new Array(node.length);
                    for (var i = 0; i < node.length; i++) arr[i] = dec(node[i]);
                    return arr;
                  }
                  var tag = node.__orionScType;
                  if (typeof tag !== 'string') {
                    var out = {};
                    var keys = Object.keys(node);
                    for (var k = 0; k < keys.length; k++) {
                      out[keys[k]] = dec(node[keys[k]]);
                    }
                    return out;
                  }
                  if (tag === 'Undef') return undefined;
                  if (tag === 'Ref') return table[node.id];
                  if (tag === 'Num') {
                    if (node.v === 'NaN') return NaN;
                    if (node.v === 'Inf') return Infinity;
                    if (node.v === '-Inf') return -Infinity;
                    if (node.v === '-0') return -0;
                    return Number(node.v);
                  }
                  if (tag === 'BigInt') return BigInt(node.v);
                  if (tag === 'Date') {
                    var d = new Date(node.t);
                    if (node.id !== undefined) table[node.id] = d;
                    return d;
                  }
                  if (tag === 'RegExp') {
                    var re = new RegExp(node.s, node.f || '');
                    if (node.id !== undefined) table[node.id] = re;
                    return re;
                  }
                  if (tag === 'ArrayBuffer') {
                    var ab = b64ToBuf(node.b64);
                    if (node.id !== undefined) table[node.id] = ab;
                    return ab;
                  }
                  if (tag === 'TypedArray') {
                    var rawBuf = b64ToBuf(node.b64);
                    var viewOut;
                    if (node.kind === 'DataView') {
                      viewOut = new DataView(rawBuf);
                    } else {
                      var Ctor = __TYPED_ARRAYS[node.kind] || Uint8Array;
                      viewOut = new Ctor(rawBuf);
                    }
                    if (node.id !== undefined) table[node.id] = viewOut;
                    return viewOut;
                  }
                  if (tag === 'Blob') {
                    var blobOut = new Blob([b64ToBuf(node.b64)], { type: node.type || '' });
                    if (node.id !== undefined) table[node.id] = blobOut;
                    return blobOut;
                  }
                  if (tag === 'Error') {
                    var errOut = new Error(node.message || '');
                    errOut.name = node.name || 'Error';
                    if (node.stack) errOut.stack = node.stack;
                    if (node.id !== undefined) table[node.id] = errOut;
                    return errOut;
                  }
                  if (tag === 'Map') {
                    var mOut = new Map();
                    if (node.id !== undefined) table[node.id] = mOut;
                    var me = node.entries || [];
                    for (var mi = 0; mi < me.length; mi++) mOut.set(dec(me[mi][0]), dec(me[mi][1]));
                    return mOut;
                  }
                  if (tag === 'Set') {
                    var sOut = new Set();
                    if (node.id !== undefined) table[node.id] = sOut;
                    var sv = node.values || [];
                    for (var si = 0; si < sv.length; si++) sOut.add(dec(sv[si]));
                    return sOut;
                  }
                  if (tag === 'Array') {
                    var aOut = new Array(Number(node.len || 0));
                    if (node.id !== undefined) table[node.id] = aOut;
                    var ae = node.entries || [];
                    for (var ai = 0; ai < ae.length; ai++) aOut[ae[ai][0]] = dec(ae[ai][1]);
                    return aOut;
                  }
                  if (tag === 'Obj' || tag === 'EscapedObject') {
                    var oOut = {};
                    if (node.id !== undefined) table[node.id] = oOut;
                    var oe = node.entries || [];
                    for (var oi = 0; oi < oe.length; oi++) oOut[oe[oi][0]] = dec(oe[oi][1]);
                    return oOut;
                  }
                  return node;
                }
                return dec(wire);
              }

              async function scEncodeAsync(root) {
                var counts = new Map();
                var stack = [root];
                while (stack.length > 0) {
                  var cur = stack.pop();
                  if (cur === null || typeof cur !== 'object') continue;
                  var c = counts.get(cur) || 0;
                  counts.set(cur, c + 1);
                  if (c > 0) continue;
                  if (cur instanceof Map) {
                    cur.forEach(function(v, k) { stack.push(k); stack.push(v); });
                  } else if (cur instanceof Set) {
                    cur.forEach(function(v) { stack.push(v); });
                  } else if (Array.isArray(cur)) {
                    for (var i = 0; i < cur.length; i++) if (i in cur) stack.push(cur[i]);
                  } else if (!(cur instanceof Date || cur instanceof RegExp || cur instanceof ArrayBuffer || ArrayBuffer.isView(cur) || cur instanceof Blob || cur instanceof Error)) {
                    var ks = Object.keys(cur);
                    for (var j = 0; j < ks.length; j++) stack.push(cur[ks[j]]);
                  }
                }
                var ids = new Map();
                var nextId = 1;
                async function enc(val) {
                  if (val === undefined) return { __orionScType: 'Undef' };
                  if (typeof val === 'number') {
                    if (Number.isNaN(val)) return { __orionScType: 'Num', v: 'NaN' };
                    if (val === Infinity) return { __orionScType: 'Num', v: 'Inf' };
                    if (val === -Infinity) return { __orionScType: 'Num', v: '-Inf' };
                    if (Object.is(val, -0)) return { __orionScType: 'Num', v: '-0' };
                    return val;
                  }
                  if (typeof val === 'bigint') return { __orionScType: 'BigInt', v: val.toString() };
                  if (val === null || typeof val !== 'object') return val;
                  var shared = (counts.get(val) || 0) > 1;
                  if (shared && ids.has(val)) return { __orionScType: 'Ref', id: ids.get(val) };
                  var id = shared ? (nextId++) : undefined;
                  if (shared) ids.set(val, id);

                  if (val instanceof Date) {
                    var dObj = { __orionScType: 'Date', t: val.getTime() };
                    if (id !== undefined) dObj.id = id;
                    return dObj;
                  }
                  if (val instanceof RegExp) {
                    var rObj = { __orionScType: 'RegExp', s: val.source, f: val.flags };
                    if (id !== undefined) rObj.id = id;
                    return rObj;
                  }
                  if (val instanceof ArrayBuffer) {
                    var abObj = { __orionScType: 'ArrayBuffer', b64: bufToB64(val) };
                    if (id !== undefined) abObj.id = id;
                    return abObj;
                  }
                  if (ArrayBuffer.isView(val)) {
                    var u8 = new Uint8Array(val.buffer, val.byteOffset, val.byteLength);
                    var kind = (val instanceof DataView) ? 'DataView' : ((val.constructor && val.constructor.name) || 'Uint8Array');
                    var taObj = { __orionScType: 'TypedArray', kind: kind, b64: bufToB64(u8) };
                    if (id !== undefined) taObj.id = id;
                    return taObj;
                  }
                  if (typeof Blob === 'function' && val instanceof Blob) {
                    var bBuf = await val.arrayBuffer();
                    var bObj = { __orionScType: 'Blob', type: val.type || '', b64: bufToB64(bBuf) };
                    if (id !== undefined) bObj.id = id;
                    return bObj;
                  }
                  if (val instanceof Error) {
                    var eObj = { __orionScType: 'Error', name: val.name || 'Error', message: val.message || '', stack: val.stack || '' };
                    if (id !== undefined) eObj.id = id;
                    return eObj;
                  }
                  if (val instanceof Map) {
                    var mEntries = [];
                    var mPairs = Array.from(val.entries());
                    for (var mi = 0; mi < mPairs.length; mi++) mEntries.push([await enc(mPairs[mi][0]), await enc(mPairs[mi][1])]);
                    var mObj = { __orionScType: 'Map', entries: mEntries };
                    if (id !== undefined) mObj.id = id;
                    return mObj;
                  }
                  if (val instanceof Set) {
                    var sVals = [];
                    var sItems = Array.from(val.values());
                    for (var si = 0; si < sItems.length; si++) sVals.push(await enc(sItems[si]));
                    var sObj = { __orionScType: 'Set', values: sVals };
                    if (id !== undefined) sObj.id = id;
                    return sObj;
                  }
                  if (Array.isArray(val)) {
                    var sparse = shared;
                    if (!sparse) {
                      for (var ai = 0; ai < val.length; ai++) {
                        if (!(ai in val)) { sparse = true; break; }
                      }
                    }
                    if (!sparse) {
                      var plainArr = new Array(val.length);
                      for (var pi = 0; pi < val.length; pi++) plainArr[pi] = await enc(val[pi]);
                      return plainArr;
                    }
                    var aEntries = [];
                    var aKeys = Object.keys(val);
                    for (var ak = 0; ak < aKeys.length; ak++) aEntries.push([aKeys[ak], await enc(val[aKeys[ak]])]);
                    var aObj = { __orionScType: 'Array', len: val.length, entries: aEntries };
                    if (id !== undefined) aObj.id = id;
                    return aObj;
                  }
                  var keys = Object.keys(val);
                  if (shared || Object.prototype.hasOwnProperty.call(val, '__orionScType')) {
                    var oEntries = [];
                    for (var ok = 0; ok < keys.length; ok++) oEntries.push([keys[ok], await enc(val[keys[ok]])]);
                    var wObj = { __orionScType: shared ? 'Obj' : 'EscapedObject', entries: oEntries };
                    if (id !== undefined) wObj.id = id;
                    return wObj;
                  }
                  var plainObj = {};
                  for (var pk = 0; pk < keys.length; pk++) {
                    plainObj[keys[pk]] = await enc(val[keys[pk]]);
                  }
                  return plainObj;
                }
                return await enc(root);
              }

              function hydrateCryptoAlg(extId, alg) {
                if (typeof alg === 'string') return alg;
                if (!alg || typeof alg !== 'object') return alg;
                var out = Object.assign({}, alg);
                if (typeof out.ivBase64 === 'string') { out.iv = b64ToBuf(out.ivBase64); delete out.ivBase64; }
                if (typeof out.counterBase64 === 'string') { out.counter = b64ToBuf(out.counterBase64); delete out.counterBase64; }
                if (typeof out.saltBase64 === 'string') { out.salt = b64ToBuf(out.saltBase64); delete out.saltBase64; }
                if (typeof out.infoBase64 === 'string') { out.info = b64ToBuf(out.infoBase64); delete out.infoBase64; }
                if (typeof out.labelBase64 === 'string') { out.label = b64ToBuf(out.labelBase64); delete out.labelBase64; }
                if (typeof out.additionalDataBase64 === 'string') { out.additionalData = b64ToBuf(out.additionalDataBase64); delete out.additionalDataBase64; }
                if (typeof out.publicKeyId === 'string') { out.public = getCryptoKey(extId, out.publicKeyId); delete out.publicKeyId; }
                return out;
              }

              async function handleCryptoOp(extId, subOp, req) {
                if (!window.crypto || !window.crypto.subtle) {
                  throw new DOMException('SubtleCrypto unavailable in WebView context', 'NotSupportedError');
                }
                var subtle = window.crypto.subtle;
                var alg = hydrateCryptoAlg(extId, req.algorithm);

                if (subOp === 'digest') {
                  var dOut = await subtle.digest(alg, b64ToBuf(req.dataBase64));
                  return { dataBase64: bufToB64(dOut) };
                }
                if (subOp === 'generateKey') {
                  var gen = await subtle.generateKey(alg, !!req.extractable, req.keyUsages || []);
                  if (gen && gen.publicKey && gen.privateKey) {
                    return {
                      isKeyPair: true,
                      publicKey: storeCryptoKey(extId, gen.publicKey),
                      privateKey: storeCryptoKey(extId, gen.privateKey)
                    };
                  }
                  return { isKeyPair: false, key: storeCryptoKey(extId, gen) };
                }
                if (subOp === 'importKey') {
                  var keyData = (req.format === 'jwk') ? req.keyData : b64ToBuf(req.keyDataBase64);
                  var imported = await subtle.importKey(req.format, keyData, alg, !!req.extractable, req.keyUsages || []);
                  return storeCryptoKey(extId, imported);
                }
                if (subOp === 'exportKey') {
                  var ek = getCryptoKey(extId, req.keyId);
                  var exported = await subtle.exportKey(req.format, ek);
                  if (req.format === 'jwk') return { jwk: exported };
                  return { dataBase64: bufToB64(exported) };
                }
                if (subOp === 'encrypt') {
                  var encKey = getCryptoKey(extId, req.keyId);
                  var encOut = await subtle.encrypt(alg, encKey, b64ToBuf(req.dataBase64));
                  return { dataBase64: bufToB64(encOut) };
                }
                if (subOp === 'decrypt') {
                  var decKey = getCryptoKey(extId, req.keyId);
                  var decOut = await subtle.decrypt(alg, decKey, b64ToBuf(req.dataBase64));
                  return { dataBase64: bufToB64(decOut) };
                }
                if (subOp === 'sign') {
                  var signKey = getCryptoKey(extId, req.keyId);
                  var sigOut = await subtle.sign(alg, signKey, b64ToBuf(req.dataBase64));
                  return { dataBase64: bufToB64(sigOut) };
                }
                if (subOp === 'verify') {
                  var verKey = getCryptoKey(extId, req.keyId);
                  var valid = await subtle.verify(alg, verKey, b64ToBuf(req.signatureBase64), b64ToBuf(req.dataBase64));
                  return { valid: !!valid };
                }
                if (subOp === 'deriveBits') {
                  var baseBitsKey = getCryptoKey(extId, req.baseKeyId);
                  var bitsOut = await subtle.deriveBits(alg, baseBitsKey, Number(req.length || 256));
                  return { dataBase64: bufToB64(bitsOut) };
                }
                if (subOp === 'deriveKey') {
                  var baseDeriveKey = getCryptoKey(extId, req.baseKeyId);
                  var derivedKeyType = hydrateCryptoAlg(extId, req.derivedKeyType);
                  var dk = await subtle.deriveKey(alg, baseDeriveKey, derivedKeyType, !!req.extractable, req.keyUsages || []);
                  return storeCryptoKey(extId, dk);
                }
                if (subOp === 'wrapKey') {
                  var wrapTarget = getCryptoKey(extId, req.keyId);
                  var wrappingKey = getCryptoKey(extId, req.wrappingKeyId);
                  var wrapAlg = hydrateCryptoAlg(extId, req.wrapAlgorithm);
                  var wrapped = await subtle.wrapKey(req.format, wrapTarget, wrappingKey, wrapAlg);
                  return { dataBase64: bufToB64(wrapped) };
                }
                if (subOp === 'unwrapKey') {
                  var unwrappingKey = getCryptoKey(extId, req.unwrappingKeyId);
                  var unwrapAlg = hydrateCryptoAlg(extId, req.unwrapAlgorithm);
                  var unwrappedKeyAlg = hydrateCryptoAlg(extId, req.unwrappedKeyAlgorithm);
                  var uk = await subtle.unwrapKey(
                    req.format,
                    b64ToBuf(req.wrappedKeyBase64),
                    unwrappingKey,
                    unwrapAlg,
                    unwrappedKeyAlg,
                    !!req.extractable,
                    req.keyUsages || []
                  );
                  return storeCryptoKey(extId, uk);
                }
                throw new DOMException('Unsupported crypto operation: ' + subOp, 'NotSupportedError');
              }

              var activeProxyPort = null;
              function send(obj) {
                var json = JSON.stringify(obj);
                if (activeProxyPort) {
                  activeProxyPort.postMessage(json);
                } else if (window.idbProxyBridge && typeof window.idbProxyBridge.postMessage === 'function') {
                  window.idbProxyBridge.postMessage(json);
                } else if (window.idbProxyLegacyBridge && typeof window.idbProxyLegacyBridge.postMessage === 'function') {
                  window.idbProxyLegacyBridge.postMessage(json);
                }
              }
              window.addEventListener('message', function(evt) {
                if (evt && evt.data === '__orion_init_port__' && evt.ports && evt.ports[0]) {
                  activeProxyPort = evt.ports[0];
                  activeProxyPort.onmessage = function(portEvt) {
                    if (portEvt && typeof portEvt.data === 'string') {
                      window.__orionIdbProxyHandle(portEvt.data);
                    }
                  };
                }
              });

              function prefixFor(extId) {
                return '__ext_' + String(extId || '') + '__';
              }

              function fullDbName(extId, dbName) {
                return prefixFor(extId) + String(dbName || '');
              }

              function formatErr(err) {
                if (!err) return 'UnknownError: IndexedDB operation failed';
                var name = err.name || 'UnknownError';
                var msg = err.message || String(err);
                if (msg.indexOf(name + ':') === 0) return msg;
                return name + ': ' + msg;
              }

              function reqToPromise(req) {
                return new Promise(function(resolve, reject) {
                  req.onsuccess = function() { resolve(req.result); };
                  req.onerror = function() { reject(req.error || new Error('IDB request failed')); };
                });
              }

              function txDonePromise(tx) {
                return new Promise(function(resolve, reject) {
                  var settled = false;
                  tx.oncomplete = function() {
                    if (!settled) { settled = true; resolve(); }
                  };
                  tx.onerror = function() {
                    if (!settled) { settled = true; reject(tx.error || new Error('Transaction failed')); }
                  };
                  tx.onabort = function() {
                    if (!settled) { settled = true; reject(tx.error || new DOMException('Transaction aborted', 'AbortError')); }
                  };
                });
              }

              function serializeQuery(q) {
                if (!q || q.all) return undefined;
                if (q.type === 'key') return scDecode(q.key);
                if (q.type === 'range') {
                  var hasL = q.lower !== undefined && q.lower !== null;
                  var hasU = q.upper !== undefined && q.upper !== null;
                  var lo = hasL ? scDecode(q.lower) : undefined;
                  var hi = hasU ? scDecode(q.upper) : undefined;
                  if (lo !== undefined && hi !== undefined) return IDBKeyRange.bound(lo, hi, !!q.lowerOpen, !!q.upperOpen);
                  if (lo !== undefined) return IDBKeyRange.lowerBound(lo, !!q.lowerOpen);
                  if (hi !== undefined) return IDBKeyRange.upperBound(hi, !!q.upperOpen);
                }
                return undefined;
              }

              function readSchema(db) {
                var stores = [];
                var names = db.objectStoreNames;
                var storeList = [];
                for (var i = 0; i < names.length; i++) storeList.push(names[i]);
                if (storeList.length === 0) return stores;
                var tx = db.transaction(storeList, 'readonly');
                for (var j = 0; j < storeList.length; j++) {
                  var s = tx.objectStore(storeList[j]);
                  var idxs = [];
                  for (var k = 0; k < s.indexNames.length; k++) {
                    var ix = s.index(s.indexNames[k]);
                    idxs.push({
                      name: ix.name,
                      keyPath: ix.keyPath === undefined ? null : ix.keyPath,
                      unique: !!ix.unique,
                      multiEntry: !!ix.multiEntry
                    });
                  }
                  stores.push({
                    name: s.name,
                    keyPath: s.keyPath === undefined ? null : s.keyPath,
                    autoIncrement: !!s.autoIncrement,
                    indexes: idxs
                  });
                }
                return stores;
              }

              function closeDb(pName) {
                var cur = dbs[pName];
                if (cur) {
                  try { cur.close(); } catch (_) {}
                  delete dbs[pName];
                }
              }

              function openRaw(pName, version, onUpgrade) {
                return new Promise(function(resolve, reject) {
                  var req = (version !== undefined && version !== null)
                    ? indexedDB.open(pName, version)
                    : indexedDB.open(pName);
                  var upgraded = false;
                  var oldVersion = 0;
                  req.onupgradeneeded = function(evt) {
                    upgraded = true;
                    oldVersion = evt.oldVersion || 0;
                    if (typeof onUpgrade === 'function') {
                      try { onUpgrade(req.result, req.transaction, evt); } catch (e) { reject(e); }
                    }
                  };
                  req.onsuccess = function() {
                    var db = req.result;
                    db.onversionchange = function() { closeDb(pName); };
                    dbs[pName] = db;
                    resolve({ db: db, upgraded: upgraded, oldVersion: oldVersion });
                  };
                  req.onerror = function() { reject(req.error || new Error('open failed')); };
                  req.onblocked = function() { reject(new Error('InvalidStateError: IndexedDB open blocked')); };
                });
              }

              async function ensureDb(pName) {
                if (dbs[pName]) return dbs[pName];
                var opened = await openRaw(pName, undefined, null);
                return opened.db;
              }

              async function runSchemaMutation(pName, mutateFn) {
                var cur = await ensureDb(pName);
                var nextVer = (cur.version || 1) + 1;
                closeDb(pName);
                var out = null;
                var opened = await openRaw(pName, nextVer, function(db, tx) {
                  out = mutateFn(db, tx);
                });
                return { db: opened.db, out: out };
              }

              async function handleOp(req) {
                var extId = req.__extId;
                var op = req.__op;
                var dbName = req.dbName || '';
                var pName = fullDbName(extId, dbName);
                var storeName = req.storeName || '';
                var indexName = req.indexName || '';

                if (op === 'databases') {
                  var pfx = prefixFor(extId);
                  if (typeof indexedDB.databases === 'function') {
                    var list = await indexedDB.databases();
                    return list
                      .filter(function(d) { return d && d.name && d.name.indexOf(pfx) === 0; })
                      .map(function(d) { return { name: d.name.slice(pfx.length), version: pendingMeta[d.name] || d.version || 1 }; });
                  }
                  return Object.keys(dbs)
                    .filter(function(n) { return n.indexOf(pfx) === 0; })
                    .map(function(n) { return { name: n.slice(pfx.length), version: pendingMeta[n] || dbs[n].version || 1 }; });
                }

                if (op.indexOf('crypto.') === 0) {
                  return await handleCryptoOp(extId, op.slice(7), req);
                }

                if (op === 'deleteAllForExtension') {
                  delete cryptoKeys[extId];
                  var delPfx = prefixFor(extId);
                  var toDelete = Object.keys(dbs).filter(function(n) { return n.indexOf(delPfx) === 0; });
                  if (typeof indexedDB.databases === 'function') {
                    var allDbs = await indexedDB.databases();
                    allDbs.forEach(function(d) {
                      if (d && d.name && d.name.indexOf(delPfx) === 0 && toDelete.indexOf(d.name) === -1) {
                        toDelete.push(d.name);
                      }
                    });
                  }
                  for (var i = 0; i < toDelete.length; i++) {
                    closeDb(toDelete[i]);
                    delete pendingMeta[toDelete[i]];
                    await reqToPromise(indexedDB.deleteDatabase(toDelete[i]));
                  }
                  saveLogicalVersions();
                  return { deleted: toDelete.length };
                }

                if (op === 'open') {
                  var reqVer = (req.version !== undefined && req.version !== null) ? Number(req.version) : undefined;
                  var curLogical = pendingMeta[pName] || 0;
                  closeDb(pName);
                  var opened = await openRaw(pName, undefined, null);
                  var stores = readSchema(opened.db);
                  var totalIndexes = 0;
                  for (var si = 0; si < stores.length; si++) {
                    totalIndexes += (stores[si].indexes ? stores[si].indexes.length : 0);
                  }
                  var legacyV1PhysicalVersion = 1 + stores.length + totalIndexes;
                  var oldVer;
                  if (opened.upgraded) {
                    oldVer = 0;
                  } else if (curLogical > 0) {
                    oldVer = curLogical;
                  } else if (stores.length === 0) {
                    oldVer = 0;
                  } else if (reqVer === 1 && opened.db.version === legacyV1PhysicalVersion) {
                    // Narrow self-heal: only recover legacy v1 DBs whose physical version exactly
                    // matches 1 + storeCount + indexCount from earlier runSchemaMutation bumps.
                    // Never bypass real downgrade checks (e.g. logical v2 -> v1).
                    oldVer = 1;
                    pendingMeta[pName] = 1;
                    saveLogicalVersions();
                  } else {
                    oldVer = opened.db.version;
                  }
                  var targetVer = (reqVer !== undefined) ? reqVer : (oldVer > 0 ? oldVer : 1);
                  if (oldVer > 0 && reqVer !== undefined && reqVer < oldVer) {
                    throw new DOMException('Requested version (' + reqVer + ') is less than existing version (' + oldVer + ')', 'VersionError');
                  }
                  return {
                    name: dbName,
                    version: targetVer,
                    oldVersion: oldVer,
                    upgraded: targetVer > oldVer,
                    stores: stores
                  };
                }

                if (op === 'commitUpgrade') {
                  pendingMeta[pName] = Math.max(1, Number(req.version) || 1);
                  saveLogicalVersions();
                  return { committed: true, version: pendingMeta[pName] };
                }

                if (op === 'deleteDatabase') {
                  closeDb(pName);
                  delete pendingMeta[pName];
                  saveLogicalVersions();
                  await reqToPromise(indexedDB.deleteDatabase(pName));
                  return { deleted: true };
                }

                if (op === 'createObjectStore') {
                  await runSchemaMutation(pName, function(db) {
                    if (db.objectStoreNames.contains(storeName)) {
                      throw new DOMException('ObjectStore already exists: ' + storeName, 'ConstraintError');
                    }
                    var opts = { autoIncrement: !!req.autoIncrement };
                    if (req.keyPath !== undefined && req.keyPath !== null) opts.keyPath = req.keyPath;
                    db.createObjectStore(storeName, opts);
                  });
                  return { name: storeName };
                }

                if (op === 'deleteObjectStore') {
                  await runSchemaMutation(pName, function(db) {
                    if (!db.objectStoreNames.contains(storeName)) {
                      throw new DOMException('ObjectStore not found: ' + storeName, 'NotFoundError');
                    }
                    db.deleteObjectStore(storeName);
                  });
                  return { deleted: true };
                }

                if (op === 'createIndex') {
                  await runSchemaMutation(pName, function(db, tx) {
                    if (!db.objectStoreNames.contains(storeName)) {
                      throw new DOMException('ObjectStore not found: ' + storeName, 'NotFoundError');
                    }
                    var st = tx.objectStore(storeName);
                    if (st.indexNames.contains(indexName)) {
                      throw new DOMException('Index already exists: ' + indexName, 'ConstraintError');
                    }
                    st.createIndex(indexName, req.keyPath, { unique: !!req.unique, multiEntry: !!req.multiEntry });
                  });
                  return { name: indexName };
                }

                if (op === 'deleteIndex') {
                  await runSchemaMutation(pName, function(db, tx) {
                    if (!db.objectStoreNames.contains(storeName)) {
                      throw new DOMException('ObjectStore not found: ' + storeName, 'NotFoundError');
                    }
                    var st = tx.objectStore(storeName);
                    if (!st.indexNames.contains(indexName)) {
                      throw new DOMException('Index not found: ' + indexName, 'NotFoundError');
                    }
                    st.deleteIndex(indexName);
                  });
                  return { deleted: true };
                }

                var db = await ensureDb(pName);
                if (!db.objectStoreNames.contains(storeName)) {
                  throw new DOMException('ObjectStore not found: ' + storeName, 'NotFoundError');
                }
                var isWrite = (op === 'put' || op === 'add' || op === 'delete' || op === 'clear');
                var tx = db.transaction(storeName, isWrite ? 'readwrite' : 'readonly');
                var store = tx.objectStore(storeName);
                var target = indexName ? store.index(indexName) : store;
                var query = serializeQuery(req.query);

                if (op === 'put' || op === 'add') {
                  var txPromise = txDonePromise(tx);
                  var decVal = scDecode(req.value);
                  var r = req.hasExplicitKey
                    ? store[op](decVal, scDecode(req.key))
                    : store[op](decVal);
                  var k = await reqToPromise(r);
                  await txPromise;
                  return { key: await scEncodeAsync(k === undefined ? null : k) };
                }
                if (op === 'get') {
                  var val = await reqToPromise(target.get(query));
                  if (val === undefined) return { found: false };
                  return { found: true, value: await scEncodeAsync(val) };
                }
                if (op === 'getKey') {
                  var pk = await reqToPromise(target.getKey(query));
                  if (pk === undefined) return { found: false };
                  return { found: true, primaryKey: await scEncodeAsync(pk) };
                }
                if (op === 'getAll') {
                  var items = await reqToPromise(
                    (req.count !== undefined && req.count !== null)
                      ? target.getAll(query, Number(req.count))
                      : target.getAll(query)
                  );
                  return { items: await scEncodeAsync(items || []) };
                }
                if (op === 'getAllKeys') {
                  var keys = await reqToPromise(
                    (req.count !== undefined && req.count !== null)
                      ? target.getAllKeys(query, Number(req.count))
                      : target.getAllKeys(query)
                  );
                  return { items: await scEncodeAsync(keys || []) };
                }
                if (op === 'count') {
                  var cnt = await reqToPromise(target.count(query));
                  return { count: cnt || 0 };
                }
                if (op === 'delete') {
                  var delTx = txDonePromise(tx);
                  await reqToPromise(store.delete(query));
                  await delTx;
                  return { deleted: 1 };
                }
                if (op === 'clear') {
                  var clrTx = txDonePromise(tx);
                  await reqToPromise(store.clear());
                  await clrTx;
                  return { deleted: 1 };
                }
                if (op === 'cursor') {
                  var rawEntries = await new Promise(function(resolve, reject) {
                    var entries = [];
                    var cReq = target.openCursor(query, req.direction || 'next');
                    cReq.onsuccess = function() {
                      var cur = cReq.result;
                      if (cur) {
                        entries.push({ key: cur.key, primaryKey: cur.primaryKey, value: cur.value });
                        cur.continue();
                      } else {
                        resolve(entries);
                      }
                    };
                    cReq.onerror = function() { reject(cReq.error || new Error('cursor failed')); };
                  });
                  var encEntries = [];
                  for (var ci = 0; ci < rawEntries.length; ci++) {
                    var re = rawEntries[ci];
                    encEntries.push({
                      key: await scEncodeAsync(re.key),
                      primaryKey: await scEncodeAsync(re.primaryKey),
                      value: await scEncodeAsync(re.value)
                    });
                  }
                  return { entries: encEntries };
                }
                throw new Error('NotSupportedError: Unsupported indexeddb operation: ' + op);
              }

              window.__orionIdbProxyHandle = function(rawJson) {
                var req;
                try {
                  req = JSON.parse(rawJson);
                } catch (e) {
                  return;
                }
                var callId = req.__callId || '';
                Promise.resolve().then(function() {
                  return handleOp(req);
                }).then(function(result) {
                  send({ __callId: callId, result: result === undefined ? null : result });
                }).catch(function(err) {
                  send({ __callId: callId, error: formatErr(err) });
                });
              };

              send({ type: 'ready' });
            })();
            </script>
            </body>
            </html>
        """.trimIndent()
    }
}
