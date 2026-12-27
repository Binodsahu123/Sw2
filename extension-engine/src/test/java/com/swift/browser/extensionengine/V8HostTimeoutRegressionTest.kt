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

    @Test
    fun errorCatalogClassifiesEventListenerAndPortDisconnectErrors() {
        val diag = ExtensionErrorCatalog.enrich(
            message = "Event listener error [port.onDisconnect] args=(object): TypeError: Cannot read properties of undefined (reading 'values')\n    at service-worker/index.js:20573:46",
            apiName = "port.onDisconnect"
        )
        assertEquals("EVENT_LISTENER_DISPATCH", diag.stage)
        assertEquals("service-worker/index.js", diag.sourceFile)
        assertEquals(20573, diag.lineNumber)
        assertEquals(46, diag.columnNumber)
        assertTrue(diag.suggestedFix.contains("Port listener"))
    }

    @Test
    fun portManagerCleanupForTabTargetsServiceWorkerDisconnectAndPreservesBroadcast() {
        val bus = MessageBus()
        val portManager = PortManager(bus)
        data class DisconnectRecord(
            val channelId: String,
            val targetExtensionId: String?,
            val targetContextType: ExtensionContextType?,
            val targetTabId: String?
        )
        val disconnects = java.util.concurrent.CopyOnWriteArrayList<DisconnectRecord>()
        bus.registerPortListener(object : PortConnectionListener {
            override fun onPortConnect(
                extensionId: String,
                channelId: String,
                portName: String,
                senderId: String,
                targetContextType: ExtensionContextType?,
                targetTabId: String?,
                targetFrameId: Int?,
                targetDocumentId: String?
            ) {}

            override fun onPortMessage(
                channelId: String,
                message: org.json.JSONObject,
                targetExtensionId: String?,
                targetContextType: ExtensionContextType?,
                targetTabId: String?,
                targetFrameId: Int?,
                targetDocumentId: String?
            ) {}

            override fun onPortDisconnect(
                channelId: String,
                targetExtensionId: String?,
                targetContextType: ExtensionContextType?,
                targetTabId: String?,
                targetFrameId: Int?,
                targetDocumentId: String?
            ) {
                disconnects.add(
                    DisconnectRecord(channelId, targetExtensionId, targetContextType, targetTabId)
                )
            }
        })

        // 1. SW -> Content script port (tabs.connect); closing tab notifies SW with targetExtensionId + SERVICE_WORKER.
        val swSender = ExtensionSender(
            extensionId = "ext_port_clean",
            contextType = ExtensionContextType.SERVICE_WORKER
        )
        portManager.connect(
            extensionId = "ext_port_clean",
            channelId = "ch_sw_to_tab",
            portName = "urban_bg",
            senderId = "ext_port_clean",
            sender = swSender,
            targetContextType = ExtensionContextType.CONTENT_SCRIPT,
            targetTabId = "tab-uuid-42",
            targetFrameId = 0
        )
        portManager.cleanupForTab("tab-uuid-42")
        assertEquals(1, disconnects.size)
        assertEquals("ch_sw_to_tab", disconnects[0].channelId)
        assertEquals("ext_port_clean", disconnects[0].targetExtensionId)
        assertEquals(ExtensionContextType.SERVICE_WORKER, disconnects[0].targetContextType)

        // 2. Content script -> SW port; closing tab notifies SW with targetExtensionId + SERVICE_WORKER.
        disconnects.clear()
        val csSender = ExtensionSender(
            extensionId = "ext_port_clean",
            tabId = "tab-uuid-99",
            frameId = 0,
            url = "https://example.com/page",
            origin = "https://example.com",
            contextType = ExtensionContextType.CONTENT_SCRIPT
        )
        portManager.connect(
            extensionId = "ext_port_clean",
            channelId = "ch_tab_to_sw",
            portName = "urban_cs",
            senderId = "ext_port_clean",
            sender = csSender,
            tabId = "tab-uuid-99",
            frameId = 0,
            targetContextType = ExtensionContextType.SERVICE_WORKER
        )
        portManager.cleanupForTab("tab-uuid-99")
        assertEquals(1, disconnects.size)
        assertEquals("ch_tab_to_sw", disconnects[0].channelId)
        assertEquals("ext_port_clean", disconnects[0].targetExtensionId)
        assertEquals(ExtensionContextType.SERVICE_WORKER, disconnects[0].targetContextType)

        // 3. Direct disconnect(channelId) preserves single broadcast with null targetExtensionId.
        disconnects.clear()
        portManager.connect(
            extensionId = "ext_port_clean",
            channelId = "ch_manual_1",
            portName = "manual",
            senderId = "ext_port_clean"
        )
        portManager.disconnect("ch_manual_1")
        assertEquals(1, disconnects.size)
        assertEquals("ch_manual_1", disconnects[0].channelId)
        assertEquals(null, disconnects[0].targetExtensionId)
    }
}
