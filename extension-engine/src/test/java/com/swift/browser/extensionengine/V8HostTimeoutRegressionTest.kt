package com.swift.browser.extensionengine

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class V8HostTimeoutRegressionTest {

    @Test
    fun requestTimeoutReportsNonZeroElapsedLatency() {
        val registry = ServiceWorkerRegistry()
        val extId = "timeout_latency_ext"
        val worker = registry.register(extId, "sw.js", isMV3 = true)
        val latch = CountDownLatch(1)
        val recordedReason = AtomicReference<String?>(null)
        val recordedElapsedMs = AtomicLong(-1L)

        registry.onRequestTerminated = { record, reason ->
            recordedReason.set(reason)
            recordedElapsedMs.set((System.currentTimeMillis() - record.createdAt).coerceAtLeast(0L))
            latch.countDown()
        }

        val registered = registry.registerRequest(
            id = extId,
            requestId = "v8_req_latency_1",
            generation = worker.workerGenerationId,
            timeoutMs = 60L,
            owner = "runtime.fetch"
        )
        assertTrue(registered)
        assertTrue("onRequestTerminated should fire on timeout", latch.await(2, TimeUnit.SECONDS))
        assertEquals("REQUEST_TIMEOUT", recordedReason.get())
        assertTrue("Elapsed latency should reflect actual wait (>= 40ms), was ${recordedElapsedMs.get()}", recordedElapsedMs.get() >= 40L)

        registry.clear()
    }

    @Test
    fun bootstrapIncludesStructuredCloneTransactionLifecycleAndFetchAbort() {
        val js = com.swift.browser.extensionv8.V8WorkerBootstrap.buildDefaultBootstrapScript("test_ext_sc")
        assertTrue(js.contains("__orionScEncode"))
        assertTrue(js.contains("__orionScDecode"))
        assertTrue(js.contains("__orionNativeCryptoRandom"))
        assertTrue(js.contains("TransactionInactiveError"))
        assertTrue(js.contains("runtime.fetchAbort"))
    }

    @Test
    fun errorCatalogExtractsExactSourceStageAndSuggestedFixAcrossLayers() {
        ExtensionDebuggerEngine.instance.clearLogs()

        val jsDiag = ExtensionErrorCatalog.enrich(
            message = "UnhandledPromiseRejection: Error: EXTENSION_API_REQUEST_TIMEOUT: indexeddb.put (requestId=v8_req_1 bytes=-1)\n    at orion://bootstrap.js:419:13",
            apiName = "indexeddb.put"
        )
        assertEquals("orion://bootstrap.js", jsDiag.sourceFile)
        assertEquals(419, jsDiag.lineNumber)
        assertEquals(13, jsDiag.columnNumber)
        assertEquals("JS_SERIALIZE_OR_WATCHDOG", jsDiag.stage)
        assertTrue(jsDiag.suggestedFix.contains("15s V8 watchdog"))

        val nativeDiag = ExtensionErrorCatalog.enrich(
            message = "NATIVE_CPU_WATCHDOG_TIMEOUT: Execution in stage=ResolveHostCall exceeded 15000ms [kiwi_process_manager.cpp:157]",
            apiName = "NATIVE_CPU_WATCHDOG_TIMEOUT"
        )
        assertEquals("kiwi_process_manager.cpp", nativeDiag.sourceFile)
        assertEquals(157, nativeDiag.lineNumber)
        assertEquals("V8_CPU_WATCHDOG", nativeDiag.stage)

        val thrown = IllegalStateException("WEBVIEW_IDB_TIMEOUT: indexeddb.put (callId=c1 bytes=512)")
        val ktDiag = ExtensionErrorCatalog.enrich(
            message = thrown.message.orEmpty(),
            apiName = "indexeddb.put",
            throwable = thrown
        )
        assertEquals("V8HostTimeoutRegressionTest.kt", ktDiag.sourceFile)
        assertTrue((ktDiag.lineNumber ?: 0) > 0)
        assertEquals("WEBVIEW_IDB_PROXY", ktDiag.stage)
        assertTrue(ktDiag.suggestedFix.contains("15s"))

        ExtensionDebuggerEngine.instance.recordEvent(
            ExtensionDiagnosticEvent(
                extensionId = "diag_ext",
                extensionName = "Diag Ext",
                apiOrEventName = "indexeddb.put",
                category = "API",
                level = "ERROR",
                success = false,
                errorMessage = thrown.message,
                sourceFile = ktDiag.sourceFile,
                lineNumber = ktDiag.lineNumber,
                stage = ktDiag.stage,
                suggestedFix = ktDiag.suggestedFix,
                requestId = "req_diag_1"
            )
        )
        val recorded = ExtensionDebuggerEngine.instance.events.value.last()
        assertEquals("WEBVIEW_IDB_PROXY", recorded.stage)
        assertEquals(ktDiag.sourceFile, recorded.sourceFile)
        assertTrue(recorded.suggestedFix?.isNotBlank() == true)
    }
}
