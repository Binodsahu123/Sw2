package com.swift.browser.extensionengine

import android.content.Context
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.swift.browser.tabengine.api.TabEngineApi
import com.swift.browser.tabengine.model.TabGroupModel
import com.swift.browser.tabengine.model.TabModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
class V8PortRoutingRegressionTest {

    private data class ConnectEvent(
        val extensionId: String,
        val channelId: String,
        val portName: String,
        val senderId: String,
        val targetContextType: ExtensionContextType?,
        val targetTabId: String?
    )

    private data class DisconnectEvent(
        val channelId: String,
        val targetExtensionId: String?,
        val targetContextType: ExtensionContextType?
    )

    private class FakeTabEngineApi : TabEngineApi {
        private val tabsById = linkedMapOf<String, TabModel>()
        private val webViews = mutableMapOf<String, WebView>()
        override val groups: StateFlow<List<TabGroupModel>> = MutableStateFlow(emptyList())
        override val activeGroupId: StateFlow<String?> = MutableStateFlow(null)
        override val activeTabId: StateFlow<String?> = MutableStateFlow(null)

        override fun initialize() {}
        override fun shutdown() {}
        override fun handleLowMemory() {}

        override fun createTab(
            url: String,
            title: String,
            isIncognito: Boolean,
            groupId: String?,
            parentTabId: String?
        ): TabModel {
            val id = "tab-uuid-${tabsById.size + 1}"
            val tab = TabModel(id = id, url = url, title = title)
            tabsById[id] = tab
            return tab
        }

        override fun getNormalTabs(): List<TabModel> = tabsById.values.toList()
        override fun closeTab(tabId: String) { tabsById.remove(tabId) }
        override fun switchTab(tabId: String) {}
        override fun getWebView(tabId: String?): WebView? = tabId?.let { webViews[it] }
        override fun putWebView(tabId: String?, webView: WebView) {
            if (tabId != null) webViews[tabId] = webView
        }
        override fun getAllWebViews(): Map<String, WebView> = webViews.toMap()
        override fun removeWebView(tabId: String?): WebView? = tabId?.let { webViews.remove(it) }
        override fun registerBrowserCoreJob(tabId: String, generation: Long, job: Job) {}
        override fun cancelBrowserCoreJobs(tabId: String) {}
        override fun updateTabIfWebViewCurrent(
            tabId: String,
            webView: WebView,
            generation: Long,
            updater: (TabModel) -> TabModel
        ): Boolean = false

        override fun updateTab(tabId: String, updater: (TabModel) -> TabModel) {
            tabsById[tabId]?.let { tabsById[tabId] = updater(it) }
        }

        override fun reorderTab(tabId: String, targetIndex: Int) {}
        override fun reorderTabs(tabIds: List<String>, targetIndex: Int) {}
        override fun updateGroup(groupId: String, updater: (TabGroupModel) -> TabGroupModel) {}
        override fun reorderGroup(groupId: String, targetIndex: Int) {}
        override fun createGroup(name: String, isIncognito: Boolean, color: Long?): TabGroupModel =
            TabGroupModel(id = "grp-1", name = name, isIncognito = isIncognito, color = color ?: 0xFFCCCCCC)

        override fun switchGroup(groupId: String) {}
        override fun closeGroup(groupId: String) {}
        override fun moveTabToGroup(tabId: String, targetGroupId: String) {}
        override fun getActiveTab(): TabModel? = tabsById.values.firstOrNull()
        override fun getActiveGroup(): TabGroupModel? = null
        override fun getTab(tabId: String): TabModel? = tabsById[tabId]
        override fun closeAllIncognitoTabs() {}
        override fun saveSession() {}
        override fun restoreSession(): List<TabGroupModel> = emptyList()
    }

    @Test
    fun tabsConnectTargetsContentScriptTabAndCleanupNotifiesServiceWorker() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val registry = ExtensionRegistryImpl()
        val bus = MessageBus()
        val portManager = PortManager(bus)
        val tabEngine = FakeTabEngineApi()
        val permissionAdapter = ExtensionPermissionAdapter(context).apply {
            setRegistry(registry)
            onExtensionRegistered(ext)
        }
        val permissionManager = PermissionManager(context, permissionAdapter).apply { setRegistry(registry) }
        val tabsAdapter = ExtensionTabsAdapter(tabEngine, registry, permissionManager, bus, portManager)

        val extId = "urbanvpnporttest0000000000000001"
        val ext = ParsedExtension(
            id = extId,
            name = "Urban VPN Port Test",
            version = "1.0.0",
            manifestVersion = 3,
            permissions = listOf("tabs"),
            isEnabled = true,
            isServiceWorker = true,
            backgroundSpec = BackgroundSpec(serviceWorker = "bg.js")
        )
        registry.register(ext, ExtensionState.INSTALLED_ENABLED)

        val connects = CopyOnWriteArrayList<ConnectEvent>()
        val disconnects = CopyOnWriteArrayList<DisconnectEvent>()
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
            ) {
                connects.add(
                    ConnectEvent(
                        extensionId = extensionId,
                        channelId = channelId,
                        portName = portName,
                        senderId = senderId,
                        targetContextType = targetContextType,
                        targetTabId = targetTabId
                    )
                )
            }

            override fun onPortMessage(
                channelId: String,
                message: JSONObject,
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
                disconnects.add(DisconnectEvent(channelId, targetExtensionId, targetContextType))
            }
        })

        val tab = tabEngine.createTab("https://example.com/vpn", "VPN Test")
        val numericTabId = TabIdMapper.getIntId(tab.id)
        val swSender = ExtensionSender(
            extensionId = extId,
            contextType = ExtensionContextType.SERVICE_WORKER
        )

        val conn = tabsAdapter.connectToTab(
            sender = swSender,
            targetTabIdInput = numericTabId,
            connectInfo = JSONObject().put("name", "urban_port")
        )
        val channelId = conn.channelId

        assertEquals(1, connects.size)
        val connectEvent = connects[0]
        assertEquals(channelId, connectEvent.channelId)
        assertEquals(extId, connectEvent.extensionId)
        assertEquals("urban_port", connectEvent.portName)
        assertEquals(ExtensionContextType.CONTENT_SCRIPT, connectEvent.targetContextType)
        assertEquals(tab.id, connectEvent.targetTabId)

        val stored = portManager.registry.get(channelId)
        assertNotNull(stored)
        assertEquals(ExtensionContextType.CONTENT_SCRIPT, stored?.targetContextType)
        assertEquals(tab.id, stored?.targetTabId)

        portManager.cleanupForTab(tab.id)
        assertTrue(disconnects.any {
            it.channelId == channelId &&
                it.targetExtensionId == extId &&
                it.targetContextType == ExtensionContextType.SERVICE_WORKER
        })

        val swRegistry = ServiceWorkerRegistry()
        val backend = V8ServiceWorkerBackend(context, useIsolatedWorkerProcess = false)
        backend.setMessagingInfrastructure(
            messageBus = bus,
            portManager = portManager,
            serviceWorkerRegistry = swRegistry,
            wakeController = ServiceWorkerWakeController(
                serviceWorkerRegistry = swRegistry,
                executionBackend = backend,
                extensionRegistry = registry,
                bootstrapScriptProvider = { "" },
                lifecyclePolicy = Mv3ServiceWorkerLifecycleCoordinator(swRegistry)
            ),
            extensionRegistry = registry
        )
        // Must ignore non-worker targeted connect/disconnect cleanly
        backend.onPortConnect(
            extensionId = extId,
            channelId = "ch_cs_only",
            portName = "urban_cs",
            senderId = extId,
            targetContextType = ExtensionContextType.CONTENT_SCRIPT,
            targetTabId = tab.id,
            targetFrameId = 0,
            targetDocumentId = null
        )
        backend.onPortDisconnect(
            channelId = "ch_cs_only",
            targetExtensionId = extId,
            targetContextType = ExtensionContextType.CONTENT_SCRIPT,
            targetTabId = tab.id,
            targetFrameId = 0,
            targetDocumentId = null
        )
    }

    @Test
    fun serviceWorkerReplyAndDisconnectRouteBackToOriginatingContentScriptInsteadOfEchoing() {
        val bus = MessageBus()
        val portManager = PortManager(bus)
        val extId = "urbanvpnporttest0000000000000002"
        val deliveredMessages = CopyOnWriteArrayList<Pair<ExtensionContextType?, String?>>()
        val deliveredDisconnects = CopyOnWriteArrayList<Pair<ExtensionContextType?, String?>>()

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
                message: JSONObject,
                targetExtensionId: String?,
                targetContextType: ExtensionContextType?,
                targetTabId: String?,
                targetFrameId: Int?,
                targetDocumentId: String?
            ) {
                deliveredMessages.add(targetContextType to targetTabId)
            }

            override fun onPortDisconnect(
                channelId: String,
                targetExtensionId: String?,
                targetContextType: ExtensionContextType?,
                targetTabId: String?,
                targetFrameId: Int?,
                targetDocumentId: String?
            ) {
                deliveredDisconnects.add(targetContextType to targetTabId)
            }
        })

        val csSender = ExtensionSender(
            extensionId = extId,
            tabId = "tab-uuid-77",
            frameId = 0,
            url = "https://example.com/app",
            origin = "https://example.com",
            contextType = ExtensionContextType.CONTENT_SCRIPT
        )
        portManager.connect(
            extensionId = extId,
            channelId = "ch_cs_to_sw_reply",
            portName = "urban_bridge",
            senderId = extId,
            sender = csSender,
            tabId = "tab-uuid-77",
            frameId = 0,
            targetContextType = ExtensionContextType.SERVICE_WORKER,
            emitConnect = false
        )

        portManager.postMessage(
            channelId = "ch_cs_to_sw_reply",
            message = JSONObject().put("pong", true),
            senderExtensionId = extId,
            senderContextType = ExtensionContextType.SERVICE_WORKER
        )
        portManager.disconnect(
            channelId = "ch_cs_to_sw_reply",
            senderExtensionId = extId,
            senderContextType = ExtensionContextType.SERVICE_WORKER
        )

        assertEquals(listOf(ExtensionContextType.CONTENT_SCRIPT to "tab-uuid-77"), deliveredMessages.toList())
        assertEquals(listOf(ExtensionContextType.CONTENT_SCRIPT to "tab-uuid-77"), deliveredDisconnects.toList())
    }

    @Test
    fun swOutboundExtensionPagePortRoutesUiRepliesBackToWorkerAndSuppressesNotifyWhenQueued() {
        val bus = MessageBus()
        val portManager = PortManager(bus)
        val extId = "urbanvpnporttest0000000000000003"
        val deliveredMessages = CopyOnWriteArrayList<Pair<ExtensionContextType?, ExtensionContextType?>>()
        val deliveredDisconnects = CopyOnWriteArrayList<String>()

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
                message: JSONObject,
                targetExtensionId: String?,
                targetContextType: ExtensionContextType?,
                targetTabId: String?,
                targetFrameId: Int?,
                targetDocumentId: String?
            ) {
                deliveredMessages.add(targetContextType to null)
            }

            override fun onPortDisconnect(
                channelId: String,
                targetExtensionId: String?,
                targetContextType: ExtensionContextType?,
                targetTabId: String?,
                targetFrameId: Int?,
                targetDocumentId: String?
            ) {
                deliveredDisconnects.add("$channelId:$targetContextType")
            }
        })

        val swSender = ExtensionSender(
            extensionId = extId,
            url = "chrome-extension://$extId/sw.js",
            origin = "chrome-extension://$extId",
            contextType = ExtensionContextType.SERVICE_WORKER
        )
        portManager.connect(
            extensionId = extId,
            channelId = "ch_sw_to_popup",
            portName = "popup_sync",
            senderId = extId,
            sender = swSender,
            targetContextType = ExtensionContextType.EXTENSION_PAGE,
            emitConnect = false
        )

        // SW -> Popup routes to EXTENSION_PAGE; Popup reply routes back to SERVICE_WORKER (not POPUP).
        portManager.postMessage(
            channelId = "ch_sw_to_popup",
            message = JSONObject().put("from", "sw"),
            senderExtensionId = extId,
            senderContextType = ExtensionContextType.SERVICE_WORKER
        )
        portManager.postMessage(
            channelId = "ch_sw_to_popup",
            message = JSONObject().put("from", "popup"),
            senderExtensionId = extId,
            senderContextType = ExtensionContextType.POPUP
        )
        assertEquals(
            listOf(
                ExtensionContextType.EXTENSION_PAGE to null,
                ExtensionContextType.SERVICE_WORKER to null
            ),
            deliveredMessages.toList()
        )

        // Queued disconnect removes registry entry without bypassing wake queue via direct sendDisconnect.
        portManager.disconnect(
            channelId = "ch_sw_to_popup",
            senderExtensionId = extId,
            senderContextType = ExtensionContextType.POPUP,
            notifyTarget = false
        )
        assertEquals(null, portManager.registry.get("ch_sw_to_popup"))
        assertTrue(deliveredDisconnects.isEmpty())
    }

    @Test
    fun structuredMessageToV8WorkerPreservesSenderUrlOriginAndTabAndDropsTabsSendMessage() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val extId = "gighmmpiobklfepjocnamgkkbiglidom"
        val registry = ExtensionRegistryImpl()
        val ext = ParsedExtension(
            id = extId,
            name = "AdBlock Test",
            version = "6.0.0",
            manifestVersion = 3,
            permissions = listOf("tabs", "storage"),
            hostPermissions = listOf("<all_urls>"),
            isEnabled = true,
            isServiceWorker = true,
            backgroundSpec = BackgroundSpec(serviceWorker = "abp-background.js")
        )
        registry.register(ext, ExtensionState.INSTALLED_ENABLED)

        val bus = MessageBus()
        val portManager = PortManager(bus)
        val swRegistry = ServiceWorkerRegistry()
        val worker = swRegistry.register(extId, "abp-background.js", isMV3 = true)
        worker.state = ServiceWorkerState.RUNNING
        worker.nativeRuntimeReady = true

        val v8Backend = V8ServiceWorkerBackend(context, useIsolatedWorkerProcess = false)
        val backendSelector = ServiceWorkerBackendSelector(context, v8Backend)
        val noopBackend = object : ServiceWorkerExecutionBackend {
            override fun getBackendType(): ServiceWorkerBackendType = ServiceWorkerBackendType.V8
            override fun startWorker(
                parsedExtension: ParsedExtension,
                scriptPath: String,
                generationId: Int,
                bootstrapScript: String,
                isPrivate: Boolean,
                onStartupResult: (WorkerStartupResult, String?) -> Unit
            ) {}
            override fun evaluateEvent(extensionId: String, generationId: Int, eventName: String, payload: Any?, callback: ((Boolean) -> Unit)?) {}
            override fun stopWorker(extensionId: String) {}
            override fun stopAll() {}
            override fun isWorkerRunning(extensionId: String): Boolean = false
            override fun getWorkerGeneration(extensionId: String): Int = 1
            override fun setRuntimeBridgeProvider(provider: (Any) -> Any) {}
            override fun setContextAwareRuntimeBridgeProvider(provider: (Any, ExtensionContextType) -> Any) {}
            override fun setNetworkPermissionChecker(checker: (String, String, Boolean) -> Boolean) {}
            override fun setOnWorkerCrashListener(listener: ((String, String) -> Unit)?) {}
        }
        val coordinator = Mv3ServiceWorkerLifecycleCoordinator(swRegistry)
        val wakeController = ServiceWorkerWakeController(
            serviceWorkerRegistry = swRegistry,
            executionBackend = noopBackend,
            extensionRegistry = registry,
            bootstrapScriptProvider = { "" },
            backendSelector = backendSelector,
            lifecyclePolicy = coordinator
        )
        val permissionAdapter = ExtensionPermissionAdapter(context).apply {
            setRegistry(registry)
            onExtensionRegistered(ext)
        }
        val permissionManager = PermissionManager(context, permissionAdapter).apply { setRegistry(registry) }
        val router = ExtensionMessageRouter(
            registry = registry,
            permissionManager = permissionManager,
            messageBus = bus,
            portManager = portManager,
            swRegistry = swRegistry,
            swWakeController = wakeController
        )
        v8Backend.setMessagingInfrastructure(
            messageBus = bus,
            portManager = portManager,
            serviceWorkerRegistry = swRegistry,
            wakeController = wakeController,
            extensionRegistry = registry,
            messageRouter = router
        )

        try {
            // 1. Content script runtime.sendMessage -> must preserve url, origin, frameId, documentId, tab.id, tab.url
            val csSender = ExtensionSender(
                extensionId = extId,
                tabId = "tab-uuid-adblock-1",
                frameId = 0,
                documentId = "doc_ad_1",
                url = "https://news.example.com/article?id=42",
                origin = "https://news.example.com",
                contextType = ExtensionContextType.CONTENT_SCRIPT
            )
            router.handleSendMessage(
                sender = csSender,
                targetExtensionId = extId,
                payload = JSONObject().put("type", "prefs.get"),
                callbackId = "cb_cs_1",
                expectsResponse = true
            ) { _, _ -> }

            // 2. Popup/UI runtime.sendMessage with synthetic WebView URL -> must canonicalize to chrome-extension://
            val popupSender = ExtensionSender(
                extensionId = extId,
                url = "https://$extId.extension.orion.invalid/popup.html?tab=1",
                origin = "https://$extId.extension.orion.invalid",
                contextType = ExtensionContextType.POPUP
            )
            router.handleSendMessage(
                sender = popupSender,
                targetExtensionId = extId,
                payload = JSONObject().put("type", "popup.init"),
                callbackId = "cb_popup_1",
                expectsResponse = true
            ) { _, _ -> }

            // 3. tabs.sendMessage targeting a tab -> must NOT be delivered to Service Worker runtime.onMessage
            router.handleSendMessage(
                sender = popupSender,
                targetExtensionId = extId,
                payload = JSONObject().put("type", "tab.ping"),
                callbackId = "cb_tab_1",
                expectsResponse = true,
                targetTabId = "tab-uuid-adblock-1"
            ) { _, _ -> }

            // 4. Service Worker runtime.sendMessage to extension UI -> must NOT echo back to own SW
            val swSender = ExtensionSender(
                extensionId = extId,
                url = "chrome-extension://$extId/abp-background.js",
                origin = "chrome-extension://$extId",
                contextType = ExtensionContextType.SERVICE_WORKER
            )
            router.handleSendMessage(
                sender = swSender,
                targetExtensionId = extId,
                payload = JSONObject().put("type", "sw.broadcast"),
                callbackId = "cb_sw_1",
                expectsResponse = false
            ) { _, _ -> }

            assertEquals(2, worker.pendingEvents.size)

            val csPayload = worker.pendingEvents[0].payload as JSONObject
            val csDeliveredSender = csPayload.getJSONObject("sender")
            assertEquals(extId, csDeliveredSender.getString("id"))
            assertEquals("https://news.example.com/article?id=42", csDeliveredSender.getString("url"))
            assertEquals("https://news.example.com", csDeliveredSender.getString("origin"))
            assertEquals("doc_ad_1", csDeliveredSender.getString("documentId"))
            assertEquals(0, csDeliveredSender.getInt("frameId"))
            assertEquals("CONTENT_SCRIPT", csDeliveredSender.getString("contextType"))
            val deliveredTab = csDeliveredSender.getJSONObject("tab")
            assertEquals(TabIdMapper.getIntId("tab-uuid-adblock-1"), deliveredTab.getInt("id"))
            assertEquals("https://news.example.com/article?id=42", deliveredTab.getString("url"))

            val popupPayload = worker.pendingEvents[1].payload as JSONObject
            val popupDeliveredSender = popupPayload.getJSONObject("sender")
            assertEquals("chrome-extension://$extId/popup.html?tab=1", popupDeliveredSender.getString("url"))
            assertEquals("chrome-extension://$extId", popupDeliveredSender.getString("origin"))
            assertTrue(popupDeliveredSender.getString("url").startsWith("chrome-extension://$extId/"))
        } finally {
            wakeController.shutdown()
        }
    }
}
