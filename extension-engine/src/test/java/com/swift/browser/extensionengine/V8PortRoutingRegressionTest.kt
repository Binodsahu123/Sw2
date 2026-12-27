package com.swift.browser.extensionengine

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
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

    @Test
    fun tabsConnectTargetsContentScriptTabAndCleanupNotifiesServiceWorker() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val registry = ExtensionRegistryImpl()
        val bus = MessageBus()
        val portManager = PortManager(bus)
        val coreServices = BrowserCoreServices.get(context)
        val permissionAdapter = ExtensionPermissionAdapter(context).apply { setRegistry(registry) }
        val permissionManager = PermissionManager(context, permissionAdapter).apply { setRegistry(registry) }
        val eventManager = EventManager(bus, context)
        val dnrAdapter = ExtensionDnrAdapter(permissionAdapter, registry, ExtensionDnrRuleStore(context))
        val storageManager = StorageManager(ExtensionDatabase.getInstance(context), context, registry)
        val tabsAdapter = ExtensionTabsAdapter(coreServices.tabs, registry, permissionManager, bus, portManager)
        val router = ExtensionJsBridgeRouter(
            registry = registry,
            permissionAdapter = permissionAdapter,
            storageBackend = ExtensionStorageBackend(storageManager),
            messageBus = bus,
            eventManager = eventManager,
            tabsAdapter = tabsAdapter,
            windowsAdapter = ExtensionWindowsAdapter(coreServices.tabs, tabsAdapter, registry, permissionManager),
            tabGroupsAdapter = ExtensionTabGroupsAdapter(coreServices.tabs, registry, permissionManager),
            sessionsAdapter = ExtensionSessionsAdapter(context, coreServices.tabs, tabsAdapter, registry, permissionManager),
            cookieAdapter = ExtensionCookieAdapter(context, permissionAdapter, registry, eventManager),
            bookmarksAdapter = ExtensionBookmarksAdapter(context, permissionManager, registry, eventManager, coreServices.bookmarks),
            historyAdapter = ExtensionHistoryAdapter(permissionManager, registry, eventManager, coreServices.history),
            downloadsAdapter = ExtensionDownloadsAdapter(context, permissionManager, registry, eventManager, coreServices.downloads),
            dnrAdapter = dnrAdapter,
            webRequestAdapter = ExtensionWebRequestAdapter(permissionAdapter, registry, eventManager, dnrAdapter),
            scriptingAdapter = ExtensionScriptingAdapter(
                permissionAdapter, registry,
                ContentScriptManager(context, permissionManager, ScriptInjector(), CssInjector(), registry),
                ScriptInjector(), CssInjector(), WorldAwareScriptExecutor(), permissionManager
            ),
            actionAdapter = ExtensionActionAdapter(permissionManager, registry, eventManager, context),
            contextMenusAdapter = ExtensionContextMenusAdapter(permissionManager, registry, eventManager),
            commandsAdapter = ExtensionCommandsAdapter(permissionManager, registry, eventManager),
            omniboxAdapter = ExtensionOmniboxAdapter(permissionManager, registry, eventManager),
            sidePanelAdapter = ExtensionSidePanelAdapter(permissionManager, registry, context),
            managementAdapter = ExtensionManagementAdapter(permissionManager, registry, eventManager),
            topSitesAdapter = ExtensionTopSitesAdapter(permissionManager, registry),
            idleAdapter = ExtensionIdleAdapter(permissionManager, registry),
            ttsAdapter = ExtensionTtsAdapter(permissionManager, registry),
            searchAdapter = ExtensionSearchAdapter(permissionManager, registry),
            alarmsAdapter = ExtensionAlarmsAdapter(permissionManager, registry, eventManager),
            systemAdapter = ExtensionSystemAdapter(permissionManager, registry),
            notificationsAdapter = ExtensionNotificationsAdapter(context, permissionManager, registry, eventManager),
            context = context
        )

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

        val tab = coreServices.tabs.createTab("https://example.com/vpn", "VPN Test")
        val numericTabId = TabIdMapper.getIntId(tab.id)
        val swSender = ExtensionSender(
            extensionId = extId,
            contextType = ExtensionContextType.SERVICE_WORKER
        )

        router.handleCall(
            sender = swSender,
            api = "tabs.connect",
            args = JSONArray().put(numericTabId).put(JSONObject().put("name", "urban_port"))
        )

        assertEquals(1, connects.size)
        val connectEvent = connects[0]
        assertEquals(extId, connectEvent.extensionId)
        assertEquals("urban_port", connectEvent.portName)
        assertEquals(ExtensionContextType.CONTENT_SCRIPT, connectEvent.targetContextType)
        assertEquals(tab.id, connectEvent.targetTabId)

        val stored = portManager.registry.get(connectEvent.channelId)
        assertNotNull(stored)
        assertEquals(ExtensionContextType.CONTENT_SCRIPT, stored?.targetContextType)
        assertEquals(tab.id, stored?.targetTabId)

        portManager.cleanupForTab(tab.id)
        assertTrue(disconnects.any {
            it.channelId == connectEvent.channelId &&
                it.targetExtensionId == extId &&
                it.targetContextType == ExtensionContextType.SERVICE_WORKER
        })
    }
}
