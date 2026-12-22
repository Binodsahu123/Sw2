package com.swift.browser.extensionengine

import android.content.Context
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns backend selection only; lifecycle policy stays in Mv3ServiceWorkerLifecycleCoordinator.
 *
 * Architecture:
 * - MV3 Service Workers prefer the isolated `:v8worker` Native V8 runtime.
 * - When Native V8 is unavailable (e.g., non-NDK build without `.so` libraries or init failure),
 *   MV3 Service Workers seamlessly fall back to [WebViewServiceWorkerBackend] using the exact same
 *   canonical `RuntimeBridge`, `ExtensionJsBridgeRouter`, `ExtensionPermissionAdapter`, and
 *   `ExtensionProxyAdapter`.
 * - MV2 background/event pages and all DOM extension UI surfaces remain owned by
 *   `BackgroundScriptManager` / WebView.
 */
class ServiceWorkerBackendSelector(
    private val context: Context,
    val v8Backend: V8ServiceWorkerBackend,
    val webViewFallbackBackend: WebViewServiceWorkerBackend? = null
) {
    companion object {
        private const val TAG = "ServiceWorkerBackendSelector"
    }

    @Volatile
    var nativeFallbackReason: String? = null
        private set

    private val fallbackExtensions = ConcurrentHashMap.newKeySet<String>()

    fun isUsingFallback(extensionId: String? = null): Boolean {
        if (webViewFallbackBackend == null) return false
        if (nativeFallbackReason != null) return true
        return extensionId != null && fallbackExtensions.contains(extensionId.lowercase().trim())
    }

    fun markNativeUnavailable(reason: String): ServiceWorkerExecutionBackend? {
        val clean = reason.ifBlank { "Native V8 runtime unavailable" }
        nativeFallbackReason = clean
        webViewFallbackBackend?.fallbackReason = clean
        Log.w(TAG, "Native V8 unavailable ($clean); activating WebView MV3 worker fallback=${webViewFallbackBackend != null}")
        return webViewFallbackBackend
    }

    fun activateFallbackForExtension(extensionId: String, reason: String): ServiceWorkerExecutionBackend? {
        val clean = reason.ifBlank { "Native V8 startup failed" }
        val key = extensionId.lowercase().trim()
        if (key.isNotBlank()) fallbackExtensions.add(key)
        webViewFallbackBackend?.fallbackReason = clean
        Log.w(TAG, "Activating WebView MV3 worker fallback for $extensionId ($clean)")
        return webViewFallbackBackend
    }

    fun clearFallbackState(extensionId: String? = null) {
        if (extensionId == null) {
            nativeFallbackReason = null
            fallbackExtensions.clear()
        } else {
            fallbackExtensions.remove(extensionId.lowercase().trim())
        }
    }

    fun getActiveBackendForExtension(extensionId: String): ServiceWorkerExecutionBackend {
        val fallback = webViewFallbackBackend ?: return v8Backend
        if (fallback.isWorkerRunning(extensionId)) return fallback
        if (v8Backend.isWorkerRunning(extensionId)) return v8Backend
        return if (isUsingFallback(extensionId)) fallback else v8Backend
    }

    fun getBackendDisplayName(extensionId: String): String {
        return if (getActiveBackendForExtension(extensionId) is WebViewServiceWorkerBackend) {
            val reason = nativeFallbackReason ?: webViewFallbackBackend?.fallbackReason
            if (!reason.isNullOrBlank()) {
                "WebView Worker Fallback ($reason)"
            } else {
                "WebView Worker Fallback"
            }
        } else {
            "Native C++ V8 Isolate"
        }
    }

    fun selectBackendForExtension(parsedExtension: ParsedExtension): ServiceWorkerExecutionBackend {
        require(parsedExtension.manifestVersion >= 3) {
            "selectBackendForExtension() is MV3-only; MV2 must use BackgroundScriptManager"
        }

        val fallback = webViewFallbackBackend
        if (fallback != null && isUsingFallback(parsedExtension.id)) {
            Log.i(TAG, "Extension ${parsedExtension.id} is MV3; selecting WebView worker fallback (${nativeFallbackReason ?: fallback.fallbackReason})")
            return fallback
        }

        val isModuleWorker = parsedExtension.backgroundSpec.type.equals("module", ignoreCase = true)
        val mode = if (isModuleWorker) "Native V8 (ES Module)" else "Native V8"
        Log.i(TAG, "Extension ${parsedExtension.id} is MV3; selecting $mode service-worker backend")
        return v8Backend
    }

    fun selectLegacyBackendForMv2(parsedExtension: ParsedExtension): ServiceWorkerExecutionBackend {
        require(parsedExtension.manifestVersion < 3) {
            "selectLegacyBackendForMv2() is MV2-only"
        }
        throw IllegalStateException("MV2 background pages are owned by BackgroundScriptManager, not ServiceWorkerBackendSelector")
    }
}
