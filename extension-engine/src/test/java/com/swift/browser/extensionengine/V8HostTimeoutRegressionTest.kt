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

    @Test
    fun managedOkHttpClientIsRegisteredWithProxyAdapterAndEvictsSafelyOnChange() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val registry = ExtensionRegistryImpl()
        val permAdapter = ExtensionPermissionAdapter(context).apply { setRegistry(registry) }
        val permManager = PermissionManager(context, permAdapter).apply { setRegistry(registry) }
        val extId = "proxy_pool_evict_ext"
        registry.register(
            ParsedExtension(
                id = extId,
                name = "Proxy Pool Evict",
                version = "1.0.0",
                manifestVersion = 3,
                permissions = listOf("proxy"),
                hostPermissions = emptyList(),
                manifestJson = """{"manifest_version":3,"name":"Proxy Pool Evict","version":"1.0.0"}"""
            ),
            ExtensionState.INSTALLED_ENABLED
        )
        val sender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)
        val proxyAdapter = ExtensionProxyAdapter(context, permManager, registry, EventManager(MessageBus(), context))

        val pool = okhttp3.ConnectionPool(5, 5, TimeUnit.MINUTES)
        val managed = ExtensionProxyAdapter.registerManagedOkHttpClient(
            ExtensionProxyAdapter.applyToOkHttpBuilder(
                okhttp3.OkHttpClient.Builder().connectionPool(pool)
            ).build()
        )
        assertEquals(0, managed.connectionPool.connectionCount())

        proxyAdapter.setSettings(
            sender,
            org.json.JSONObject().put(
                "value",
                org.json.JSONObject()
                    .put("mode", "fixed_servers")
                    .put(
                        "rules",
                        org.json.JSONObject().put(
                            "singleProxy",
                            org.json.JSONObject()
                                .put("scheme", "http")
                                .put("host", "127.0.0.1")
                                .put("port", 8888)
                        )
                    )
            )
        )
        assertTrue(ExtensionProxyAdapter.currentProxySnapshot.active)
        proxyAdapter.clearSettings(sender, null)
        assertTrue(!ExtensionProxyAdapter.currentProxySnapshot.active)
    }

    @Test
    fun storageManagerPreservesJsonStringTypesAndHandlesJsonArrayAndNullKeys() = kotlinx.coroutines.runBlocking {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = ExtensionDatabase.getInstance(context)
        val registry = ExtensionRegistryImpl()
        val extId = "storage_type_fidelity_ext"
        val storageManager = StorageManager(db = db, context = context, registry = registry)

        val jsonTokenString = """{"token":"anon_123","nested":{"ok":true}}"""
        val jsonArrayString = """[1,2,3]"""
        val realObject = org.json.JSONObject().put("mode", "vpn").put("count", 2)

        for (isPrivate in listOf(false, true)) {
            val areas = if (isPrivate) listOf("local") else listOf("local", "session")
            for (area in areas) {
                storageManager.clear(extId, area, isPrivate = isPrivate, privateSessionId = "priv_1")
                val items = org.json.JSONObject()
                    .put("str_json", jsonTokenString)
                    .put("str_arr", jsonArrayString)
                    .put("str_num", "12345")
                    .put("str_bool", "true")
                    .put("str_null", "null")
                    .put("real_null", org.json.JSONObject.NULL)
                    .put("real_obj", realObject)
                    .put("real_bool", true)
                storageManager.set(extId, area, items, isPrivate = isPrivate, privateSessionId = "priv_1")

                // JSONArray lookup (matches ExtensionJsBridgeRouter args.opt)
                val byArray = storageManager.get(
                    extId,
                    area,
                    org.json.JSONArray().put("str_json").put("real_obj"),
                    isPrivate = isPrivate,
                    privateSessionId = "priv_1"
                )
                assertTrue("Expected String, not JSONObject for str_json ($area/private=$isPrivate)", byArray.get("str_json") is String)
                assertEquals(jsonTokenString, byArray.getString("str_json"))
                assertTrue("Expected JSONObject for real_obj ($area/private=$isPrivate)", byArray.get("real_obj") is org.json.JSONObject)
                assertEquals("vpn", byArray.getJSONObject("real_obj").getString("mode"))

                // JSONObject.NULL lookup (matches storage.get(null) via JSON IPC)
                val byNull = storageManager.get(extId, area, org.json.JSONObject.NULL, isPrivate = isPrivate, privateSessionId = "priv_1")
                assertEquals(jsonArrayString, byNull.get("str_arr"))
                assertEquals("12345", byNull.get("str_num"))
                assertEquals("true", byNull.get("str_bool"))
                assertEquals("null", byNull.get("str_null"))
                assertEquals(org.json.JSONObject.NULL, byNull.get("real_null"))
                assertEquals(true, byNull.get("real_bool"))

                storageManager.clear(extId, area, isPrivate = isPrivate, privateSessionId = "priv_1")
            }
        }
    }

    @Test
    fun contextMenusCreateReplacesStaleWorkerGenerationItemsWithoutDuplicateError() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val registry = ExtensionRegistryImpl()
        val permAdapter = ExtensionPermissionAdapter(context).apply { setRegistry(registry) }
        val permManager = PermissionManager(context, permAdapter).apply { setRegistry(registry) }
        val eventManager = EventManager(MessageBus(), context)
        val adapter = ExtensionContextMenusAdapter(permissionManager = permManager, registry = registry, eventManager = eventManager)
        val extId = "adblockctxmenutest00000000000001"
        ExtensionContextMenusAdapter.cleanupExtensionState(extId)
        try {
            registry.register(
                ParsedExtension(
                    id = extId,
                    name = "AdBlock Context Menu Test",
                    version = "1.0.0",
                    manifestVersion = 3,
                    permissions = listOf("contextMenus"),
                    hostPermissions = emptyList(),
                    manifestJson = """{"manifest_version":3,"name":"AdBlock Context Menu Test","version":"1.0.0"}"""
                ),
                ExtensionState.INSTALLED_ENABLED
            )
            val sender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)
            val props = org.json.JSONObject()
                .put("id", "block_element")
                .put("title", "Block this ad")
                .put("contexts", org.json.JSONArray().put("all").put("action"))

            ExtensionContextMenusAdapter.onWorkerGenerationStarted(extId, 1)
            val gen1Res = adapter.create(sender, props)
            assertEquals("success", gen1Res.getString("status"))
            assertEquals("block_element", gen1Res.getString("id"))

            // Same generation duplicate still throws CONTEXT_MENU_DUPLICATE_ID
            var dupThrown = false
            try {
                adapter.create(sender, props)
            } catch (e: IllegalArgumentException) {
                dupThrown = (e.message == "CONTEXT_MENU_DUPLICATE_ID")
            }
            assertTrue("Duplicate create within same worker generation must throw", dupThrown)

            // Restarted worker generation=2 cleanly replaces generation=1 item instead of crashing
            ExtensionContextMenusAdapter.onWorkerGenerationStarted(extId, 2)
            val gen2Res = adapter.create(sender, org.json.JSONObject(props.toString()).put("title", "Block this ad (v2)"))
            assertEquals("success", gen2Res.getString("status"))
            assertEquals("block_element", gen2Res.getString("id"))
            assertEquals("Block this ad (v2)", ExtensionContextMenusAdapter.itemsMap["${extId}_block_element"]?.title)
            assertEquals(2, ExtensionContextMenusAdapter.itemsMap["${extId}_block_element"]?.workerGeneration)
        } finally {
            ExtensionContextMenusAdapter.cleanupExtensionState(extId)
        }
    }
}
