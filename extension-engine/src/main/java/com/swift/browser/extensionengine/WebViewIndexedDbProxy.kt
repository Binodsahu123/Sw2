package com.swift.browser.extensionengine

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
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

    private val pendingReadyDeferreds = java.util.Collections.synchronizedList(mutableListOf<CompletableDeferred<Boolean>>())

    private val pendingCalls = ConcurrentHashMap<String, CompletableDeferred<Any?>>()

    @Volatile
    private var lastStage = "idle"

    fun debugState(): String = "pageReady=$pageReady hasWebView=${webView != null} pending=${pendingCalls.size} lastStage=$lastStage"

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

    suspend fun deleteAllForExtension(extId: String) {
        runCatching {
            dispatchAsync(extId, "deleteAllForExtension", JSONObject())
        }.onFailure {
            Log.w(TAG, "Failed to delete WebView IndexedDB databases for $extId", it)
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
                        Log.w(TAG, "IDBProxy JS error: ${consoleMessage.message()}")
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
            notifyReady(success = false)
        }
    }

    private fun handleProxyMessage(raw: String) {
        try {
            val msg = JSONObject(raw)
            if (msg.optString("type") == "ready") {
                lastStage = "ready"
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
                var s = '';
                for (var i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
                return btoa(s);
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

              function send(obj) {
                var json = JSON.stringify(obj);
                if (window.idbProxyBridge && typeof window.idbProxyBridge.postMessage === 'function') {
                  window.idbProxyBridge.postMessage(json);
                } else if (window.idbProxyLegacyBridge && typeof window.idbProxyLegacyBridge.postMessage === 'function') {
                  window.idbProxyLegacyBridge.postMessage(json);
                }
              }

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

              function serializeQuery(q) {
                if (!q || q.all) return undefined;
                if (q.type === 'key') return q.key;
                if (q.type === 'range') {
                  var hasL = q.lower !== undefined && q.lower !== null;
                  var hasU = q.upper !== undefined && q.upper !== null;
                  if (hasL && hasU) return IDBKeyRange.bound(q.lower, q.upper, !!q.lowerOpen, !!q.upperOpen);
                  if (hasL) return IDBKeyRange.lowerBound(q.lower, !!q.lowerOpen);
                  if (hasU) return IDBKeyRange.upperBound(q.upper, !!q.upperOpen);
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
                  var r = req.hasExplicitKey
                    ? store[op](req.value, req.key)
                    : store[op](req.value);
                  var k = await reqToPromise(r);
                  return { key: k === undefined ? null : k };
                }
                if (op === 'get') {
                  var val = await reqToPromise(target.get(query));
                  if (val === undefined) return { found: false };
                  return { found: true, value: val };
                }
                if (op === 'getKey') {
                  var pk = await reqToPromise(target.getKey(query));
                  if (pk === undefined) return { found: false };
                  return { found: true, primaryKey: pk };
                }
                if (op === 'getAll') {
                  var items = await reqToPromise(
                    (req.count !== undefined && req.count !== null)
                      ? target.getAll(query, Number(req.count))
                      : target.getAll(query)
                  );
                  return { items: items || [] };
                }
                if (op === 'getAllKeys') {
                  var keys = await reqToPromise(
                    (req.count !== undefined && req.count !== null)
                      ? target.getAllKeys(query, Number(req.count))
                      : target.getAllKeys(query)
                  );
                  return { items: keys || [] };
                }
                if (op === 'count') {
                  var cnt = await reqToPromise(target.count(query));
                  return { count: cnt || 0 };
                }
                if (op === 'delete') {
                  await reqToPromise(store.delete(query));
                  return { deleted: 1 };
                }
                if (op === 'clear') {
                  await reqToPromise(store.clear());
                  return { deleted: 1 };
                }
                if (op === 'cursor') {
                  return await new Promise(function(resolve, reject) {
                    var entries = [];
                    var cReq = target.openCursor(query, req.direction || 'next');
                    cReq.onsuccess = function() {
                      var cur = cReq.result;
                      if (cur) {
                        entries.push({ key: cur.key, primaryKey: cur.primaryKey, value: cur.value });
                        cur.continue();
                      } else {
                        resolve({ entries: entries });
                      }
                    };
                    cReq.onerror = function() { reject(cReq.error || new Error('cursor failed')); };
                  });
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
