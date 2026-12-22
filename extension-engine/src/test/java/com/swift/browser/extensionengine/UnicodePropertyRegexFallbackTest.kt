package com.swift.browser.extensionengine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.swift.browser.extensionv8.V8WorkerBootstrap
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UnicodePropertyRegexFallbackTest {

    @Test
    fun unicodePropertyCompileErrorsTriggerPerExtensionFallbackOnly() {
        val urbanVpnError =
            "importScripts compile error in ad-blocker/background.js: SyntaxError: " +
                "Invalid regular expression: /\\p{Extended_Pictographic}/gu: Invalid property name " +
                "[ad-blocker/background.js:1:94458] [retry failed: SyntaxError: " +
                "Invalid regular expression: /\\p{Emoji}/gu: Invalid property name]"

        assertTrue(V8ServiceWorkerBackend.isNativeUnavailableFailure(urbanVpnError))
        assertTrue(V8ServiceWorkerBackend.isNativeUnavailableFailure("SyntaxError: Invalid Unicode property name"))
        assertFalse(V8ServiceWorkerBackend.isNativeUnavailableFailure("ReferenceError: foo is not defined"))

        // Must remain per-extension so other extensions stay on Native V8.
        assertFalse(V8ServiceWorkerBackend.isGlobalNativeUnavailableReason(urbanVpnError))
        assertFalse(V8ServiceWorkerBackend.isGlobalNativeUnavailableReason("Invalid Unicode property"))
    }

    @Test
    fun backendSelectorIsolatesUnicodePropertyFallbackToAffectedExtension() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val v8Backend = V8ServiceWorkerBackend(context, useIsolatedWorkerProcess = false)
        val webViewFallback = WebViewServiceWorkerBackend(context)
        val selector = ServiceWorkerBackendSelector(context, v8Backend, webViewFallback)

        val urbanVpn = ParsedExtension(
            id = "ckfeonpgibgdejbipcliggdhgochcheh",
            name = "Urban VPN Proxy",
            version = "5.16.0",
            manifestVersion = 3,
            isServiceWorker = true,
            backgroundSpec = BackgroundSpec(serviceWorker = "service-worker/index.js")
        )
        val otherExt = ParsedExtension(
            id = "otherextension000000000000000001",
            name = "Other Extension",
            version = "1.0.0",
            manifestVersion = 3,
            isServiceWorker = true,
            backgroundSpec = BackgroundSpec(serviceWorker = "sw.js")
        )

        selector.activateFallbackForExtension(
            urbanVpn.id,
            "Invalid regular expression: /\\p{Emoji}/gu: Invalid property name"
        )

        assertTrue(selector.isUsingFallback(urbanVpn.id))
        assertSame(webViewFallback, selector.selectBackendForExtension(urbanVpn))
        assertFalse(selector.isUsingFallback(otherExt.id))
        assertSame(v8Backend, selector.selectBackendForExtension(otherExt))
    }

    @Test
    fun workerBootstrapInstallsUnicodePropertyRegExpFallbackWithoutKotlinInterpolationGlitches() {
        val script = V8WorkerBootstrap.buildDefaultBootstrapScript("ckfeonpgibgdejbipcliggdhgochcheh")

        assertTrue(script.contains("__orionUnicodePatched"))
        assertTrue(script.contains("__sanitizeUnicodePropPattern"))
        assertTrue(script.contains("extended_pictographic:"))
        assertTrue(script.contains("emoji:"))
        assertTrue(script.contains("latin:"))
        assertTrue(script.contains("hex_digit:"))
        // Ensure raw string emitted JS-escaped \u{...} sequences cleanly inside single-quoted literals.
        assertTrue(script.contains("'\\\\u{1F000}-\\\\u{1FAFF}"))
        // Ensure no stray unescaped $ symbols leaked into the character ranges.
        assertFalse(script.contains("\${"))
    }
}
