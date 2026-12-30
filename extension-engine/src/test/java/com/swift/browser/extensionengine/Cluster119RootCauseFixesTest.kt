package com.swift.browser.extensionengine

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import android.util.Base64
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.swift.browser.extensionv8.V8WorkerBootstrap
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class Cluster119RootCauseFixesTest {

    @Test
    fun dnrBootstrapRecognizesLowercasePermissionAndGatesUnpermittedDnr() {
        val script = V8WorkerBootstrap.buildDefaultBootstrapScript(
            extensionId = "gighmmpiobklfepjocnamgkkbiglidom",
            manifestJson = """{"version":"5.0.0","permissions":["declarativeNetRequest"]}""",
            messagesJson = "{}",
            grantedPermissionsJson = """["declarativenetrequest"]"""
        )

        assertTrue(
            "Lowercase DNR keys must be checked so ExtensionPermissionAdapter.getAll() output works",
            script.contains("declarativenetrequest: true")
        )
        assertTrue(
            "__hasDnrPermission must normalize casing with toLowerCase()",
            script.contains(".toLowerCase().trim()")
        )
        assertTrue(
            "Unpermitted chrome.declarativeNetRequest must not fall back to __dynamicNamespace Proxy",
            script.contains("__gatedChromeNamespaces[prop]")
        )
        assertTrue(
            "__dynamicNamespace Proxy must preserve native Function toString/valueOf",
            script.contains("__nativeFunctionProps[prop]")
        )
    }

    @Test
    fun serviceWorkerRegistryBumpsLastActiveTimestampOnRequestRegisterAndComplete() {
        val registry = ServiceWorkerRegistry()
        val extId = "gighmmpiobklfepjocnamgkkbiglidom"
        val worker = registry.register(extId, "bg.js", isMV3 = true)
        assertTrue(registry.transitionState(extId, ServiceWorkerState.STARTING))
        assertTrue(registry.transitionState(extId, ServiceWorkerState.RUNNING))

        worker.lastActiveTimestamp = System.currentTimeMillis() - 60_000L
        assertTrue(registry.registerRequest(extId, "v8_req_588", worker.workerGenerationId, 30_000L, "storage.get"))
        assertTrue("registerRequest must refresh lastActiveTimestamp", System.currentTimeMillis() - worker.lastActiveTimestamp < 5_000L)
        assertTrue(worker.hasActiveKeepalives())

        worker.lastActiveTimestamp = System.currentTimeMillis() - 60_000L
        registry.completeRequest(extId, "v8_req_588", ok = true)
        assertFalse(worker.hasActiveKeepalives())
        assertTrue(
            "completeRequest must refresh lastActiveTimestamp so idle shutdown never interrupts ResolveHostCall microtasks",
            System.currentTimeMillis() - worker.lastActiveTimestamp < 5_000L
        )
    }

    @Test
    fun userScriptAndDisposedBridgesDoNotCaptureRuntimeMessages() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val api = ExtensionEngineApi.getInstance(context)
        val engine = api.extensionManager.engine as ExtensionEngineImpl
        val extId = "siderextabcdefghijklmnopqrstuvwx"

        val swSender = ExtensionSender(
            extensionId = extId,
            contextType = ExtensionContextType.SERVICE_WORKER
        )

        val userScriptWebView = WebView(context)
        val userScriptBridge = engine.createBridge(
            webView = userScriptWebView,
            tabId = "tab-1",
            contextTypeOverride = ExtensionContextType.USER_SCRIPT,
            ownExtensionId = extId,
            registerOnMessageBus = false
        )
        assertFalse(
            "USER_SCRIPT bridge with registerOnMessageBus=false must not act as runtime message target",
            engine.messageBus.hasAnyRuntimeTarget(extId, swSender)
        )
        userScriptBridge.dispose()

        val popupWebView = WebView(context)
        val popupBridge = engine.createBridge(
            webView = popupWebView,
            tabId = null,
            contextTypeOverride = ExtensionContextType.POPUP,
            ownExtensionId = extId,
            registerOnMessageBus = true
        )
        assertTrue(
            "Live popup RuntimeBridge must act as runtime message target",
            engine.messageBus.hasAnyRuntimeTarget(extId, swSender)
        )
        popupBridge.dispose()
        assertFalse(
            "Disposed popup RuntimeBridge must immediately stop claiming runtime messages",
            engine.messageBus.hasAnyRuntimeTarget(extId, swSender)
        )
    }

    @Test
    fun deadWebViewRuntimeBridgeFastFailsRuntimeSendMessageViaNoReceiver() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val registry = ExtensionRegistryImpl()
        val extId = "siderdeadviewabcdefghijklmnopqrst"
        registry.register(
            ParsedExtension(
                id = extId,
                name = "Sider Test",
                version = "1.0.0",
                description = "Test",
                manifestVersion = 3,
                permissions = listOf("storage"),
                hostPermissions = emptyList(),
                backgroundScripts = listOf("sw.js"),
                isServiceWorker = true,
                contentScripts = emptyList(),
                actionPopup = "popup.html",
                optionsPage = ""
            )
        )
        val swRegistry = ServiceWorkerRegistry(context, registry)
        val messageBus = MessageBus()
        val portManager = PortManager(messageBus)
        val permissionAdapter = ExtensionPermissionAdapter(context).apply { setRegistry(registry) }
        val permissionManager = PermissionManager(context, permissionAdapter)
        val engine = (ExtensionEngineApi.getInstance(context).extensionManager.engine as ExtensionEngineImpl)
        val wakeController = ServiceWorkerWakeController(
            serviceWorkerRegistry = swRegistry,
            executionBackend = engine.v8Backend,
            extensionRegistry = registry,
            bootstrapScriptProvider = { "" },
            permissionAdapter = permissionAdapter,
            lifecyclePolicy = Mv3ServiceWorkerLifecycleCoordinator(swRegistry)
        )
        val messageRouter = ExtensionMessageRouter(
            registry = registry,
            permissionManager = permissionManager,
            messageBus = messageBus,
            portManager = portManager,
            swRegistry = swRegistry,
            swWakeController = wakeController
        )
        val deadView = object : WebView(context) {
            override fun getUrl(): String = "chrome-extension://$extId/sidepanel.html"
            override fun post(action: Runnable?): Boolean = false
        }
        val bridge = RuntimeBridge(
            context = context,
            webView = deadView,
            storageManager = engine.storageManager,
            storageBackend = engine.storageBackend,
            messageBus = messageBus,
            delegate = null,
            eventManager = engine.eventManager,
            tabId = null,
            portManager = portManager,
            tabBridge = engine.tabBridge,
            registry = registry,
            permissionManager = permissionManager,
            isPrivate = false,
            privateSessionId = null,
            coreServices = engine.coreServices,
            webNavigationAdapter = engine.webNavigationAdapter,
            tabsAdapter = engine.tabsAdapter,
            windowsAdapter = engine.windowsAdapter,
            tabGroupsAdapter = engine.tabGroupsAdapter,
            sessionsAdapter = engine.sessionsAdapter,
            cookieAdapter = engine.cookieAdapter,
            bookmarksAdapter = engine.bookmarksAdapter,
            historyAdapter = engine.historyAdapter,
            downloadsAdapter = engine.downloadsAdapter,
            browsingDataAdapter = engine.browsingDataAdapter,
            privacyAdapter = engine.privacyAdapter,
            contentSettingsAdapter = engine.contentSettingsAdapter,
            offscreenAdapter = engine.offscreenAdapter,
            userScriptsAdapter = engine.userScriptsAdapter,
            powerAdapter = engine.powerAdapter,
            messageRouter = messageRouter,
            contextTypeOverride = ExtensionContextType.SIDE_PANEL,
            forcedOwnExtensionId = extId,
            serviceWorkerRegistry = swRegistry,
            serviceWorkerWakeController = wakeController,
            permissionsAdapter = permissionAdapter,
            dnrAdapter = engine.dnrAdapter,
            webRequestAdapter = engine.webRequestAdapter,
            scriptingAdapter = engine.scriptingAdapter,
            actionAdapter = engine.actionAdapter,
            contextMenusAdapter = engine.contextMenusAdapter,
            commandsAdapter = engine.commandsAdapter,
            omniboxAdapter = engine.omniboxAdapter,
            sidePanelAdapter = engine.sidePanelAdapter,
            managementAdapter = engine.managementAdapter,
            topSitesAdapter = engine.topSitesAdapter,
            idleAdapter = engine.idleAdapter,
            ttsAdapter = engine.ttsAdapter,
            searchAdapter = engine.searchAdapter,
            alarmsAdapter = engine.alarmsAdapter,
            systemAdapter = engine.systemAdapter,
            notificationsAdapter = engine.notificationsAdapter,
            registerOnMessageBus = true
        )

        try {
            val swSender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)
            val errRef = AtomicReference<String?>(null)
            val latch = CountDownLatch(1)

            messageRouter.handleSendMessage(
                sender = swSender,
                targetExtensionId = extId,
                payload = JSONObject().put("ping", true),
                callbackId = "cb_dead_view_1",
                expectsResponse = true
            ) { _, err ->
                errRef.set(err)
                latch.countDown()
            }

            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertTrue("Dead WebView must fast-fail via scheduleNoReceiver", latch.await(2, TimeUnit.SECONDS))
            assertNotNull(errRef.get())
            assertTrue(errRef.get()!!.contains("Receiving end does not exist"))
        } finally {
            bridge.dispose()
        }
    }

    @Test
    fun pageBootstrapIncludesNoReceiverOnDispatchEventAndAsyncPromiseTracking() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = ExtensionEngineApi.getInstance(context).extensionManager.engine as ExtensionEngineImpl
        val script = engine.compileBootstrapScript("test_ext_id")
        assertTrue(script.contains("dispatchRes === \"NO_LISTENER\""))
        assertTrue(script.contains("pendingAsyncPromises"))
    }

    @Test
    fun privilegedFetchDecisionFallsBackCleanlyForSidePanelWithoutFalseError() {
        assertEquals(
            RuntimeBridge.PrivilegedFetchDecision.Deny("CORS_HOST_PERMISSION_DENIED"),
            RuntimeBridge.evaluatePrivilegedFetchAccess(
                isPrivilegedContext = false,
                extensionExists = true,
                explicitlyBlocked = false,
                hasHostAccess = true
            )
        )
        assertEquals(
            RuntimeBridge.PrivilegedFetchDecision.Deny("CORS_HOST_PERMISSION_DENIED"),
            RuntimeBridge.evaluatePrivilegedFetchAccess(
                isPrivilegedContext = true,
                extensionExists = true,
                explicitlyBlocked = true,
                hasHostAccess = false
            )
        )
        assertEquals(
            RuntimeBridge.PrivilegedFetchDecision.FallbackToNativeFetch,
            RuntimeBridge.evaluatePrivilegedFetchAccess(
                isPrivilegedContext = true,
                extensionExists = true,
                explicitlyBlocked = false,
                hasHostAccess = false
            )
        )
        assertEquals(
            RuntimeBridge.PrivilegedFetchDecision.Allow,
            RuntimeBridge.evaluatePrivilegedFetchAccess(
                isPrivilegedContext = true,
                extensionExists = true,
                explicitlyBlocked = false,
                hasHostAccess = true
            )
        )
    }

    @Test
    fun sidePanelActiveTabGrantUnlocksHostPermissionForActiveTab() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val registry = ExtensionRegistryImpl()
        val adapter = ExtensionPermissionAdapter(context).apply { setRegistry(registry) }
        val extId = "fnmijgmnjpealnnadjpjilaanhhambeb"
        registry.register(
            ParsedExtension(
                id = extId,
                name = "Flow Automation",
                version = "1.0.0",
                description = "Test",
                manifestVersion = 3,
                permissions = listOf("activeTab", "sidePanel"),
                hostPermissions = emptyList(),
                backgroundScripts = emptyList(),
                isServiceWorker = false,
                contentScripts = emptyList(),
                actionPopup = "",
                optionsPage = ""
            )
        )
        val tabUrl = "https://labs.google/fx/tools/flow"
        assertFalse(adapter.hasHostPermission(extId, tabUrl, isPrivate = false, tabId = "tab-1"))
        assertTrue(adapter.grantActiveTabAccess(extId, "tab-1", tabUrl))
        assertTrue(adapter.hasHostPermission(extId, tabUrl, isPrivate = false, tabId = "tab-1"))
    }

    @Test
    fun expectedMissingReceiverClassifierMatchesOnlyNoReceiverMessagingProbes() {
        val noReceiver = ExtensionErrorCatalog.NO_RECEIVING_END_ERROR
        assertTrue(ExtensionErrorCatalog.isExpectedMissingReceiverProbe("tabs.sendMessage", noReceiver))
        assertTrue(ExtensionErrorCatalog.isExpectedMissingReceiverProbe("runtime.sendMessage", noReceiver))
        assertTrue(ExtensionErrorCatalog.isExpectedMissingReceiverProbe("tabs.connect", noReceiver))
        assertTrue(ExtensionErrorCatalog.isExpectedMissingReceiverProbe("runtime.connect", noReceiver))

        assertFalse(ExtensionErrorCatalog.isExpectedMissingReceiverProbe("tabs.sendMessage", "tabs.sendMessage timed out: no receiver"))
        assertFalse(ExtensionErrorCatalog.isExpectedMissingReceiverProbe("tabs.sendMessage", "PERMISSION_DENIED"))
        assertFalse(ExtensionErrorCatalog.isExpectedMissingReceiverProbe("runtime.fetch", noReceiver))
        assertFalse(ExtensionErrorCatalog.isExpectedMissingReceiverProbe("scripting.executeScript", noReceiver))
        assertFalse(ExtensionErrorCatalog.isExpectedMissingReceiverProbe("tabs.sendMessage", ""))
    }

    @Test
    fun serviceWorkerBackendDowngradesExpectedNoReceiverProbeWithoutMaskingTimeouts() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backend = V8ServiceWorkerBackend(context, useIsolatedWorkerProcess = false)
        ExtensionDebuggerEngine.instance.clearLogs()
        try {
            backend.recordApiDiagnostic(
                extensionId = "majdfhpaihoncoakbjgbdhglocklcgno",
                apiName = "tabs.sendMessage",
                requestId = "v8_req_probe_1",
                generationId = 2,
                success = false,
                errorMessage = ExtensionErrorCatalog.NO_RECEIVING_END_ERROR,
                latencyMs = 4L
            )
            backend.recordApiDiagnostic(
                extensionId = "majdfhpaihoncoakbjgbdhglocklcgno",
                apiName = "tabs.sendMessage",
                requestId = "v8_req_timeout_2",
                generationId = 2,
                success = false,
                errorMessage = "tabs.sendMessage timed out: no receiver response for tab 1",
                latencyMs = 10_000L
            )

            val events = ExtensionDebuggerEngine.instance.events.value
            val probeEvent = events.firstOrNull { it.requestId == "v8_req_probe_1" }
            assertNotNull(probeEvent)
            assertEquals("INFO", probeEvent!!.level)
            assertTrue(probeEvent.success)
            assertNull(probeEvent.errorMessage)
            assertTrue(probeEvent.details.contains("status=NO_RECEIVER"))

            val timeoutEvent = events.firstOrNull { it.requestId == "v8_req_timeout_2" }
            assertNotNull(timeoutEvent)
            assertEquals("ERROR", timeoutEvent!!.level)
            assertFalse(timeoutEvent.success)
            assertNotNull(timeoutEvent.errorMessage)
            assertTrue(timeoutEvent.errorMessage!!.contains("timed out"))
        } finally {
            ExtensionDebuggerEngine.instance.clearLogs()
        }
    }

    @Test
    fun tabSendMessageRouterForwardsFrameOptionsAndRejectsConflictingTargets() {
        val wrappedWithFrame = ExtensionJsBridgeRouter.buildTabMessagePayload(
            rawMessage = "ping-frame",
            options = JSONObject().put("frameId", 2)
        )
        assertEquals(2, wrappedWithFrame.optInt("__targetFrameId__", -1))
        val inner = wrappedWithFrame.optJSONObject("__payload__")
        assertNotNull(inner)
        assertTrue(inner!!.optBoolean("__is_wrapped__", false))
        assertEquals("ping-frame", inner.optString("value"))

        val withDoc = ExtensionJsBridgeRouter.buildTabMessagePayload(
            rawMessage = JSONObject().put("cmd", "status"),
            options = JSONObject().put("documentId", "doc-abc")
        )
        assertEquals("doc-abc", withDoc.optString("__targetDocumentId__"))
        assertEquals("status", withDoc.getJSONObject("__payload__").optString("cmd"))

        var conflictRejected = false
        try {
            ExtensionJsBridgeRouter.buildTabMessagePayload(
                rawMessage = JSONObject().put("ping", true),
                options = JSONObject().put("frameId", 1).put("documentId", "doc-1")
            )
        } catch (_: IllegalArgumentException) {
            conflictRejected = true
        }
        assertTrue("Conflicting frameId + documentId must throw IllegalArgumentException", conflictRejected)
    }

    @Test
    fun notificationsAdapterSupportsBasicImageListProgressAndUpdate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context.applicationContext as android.app.Application
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val registry = ExtensionRegistryImpl()
        val extId = "majdfhpaihoncoakbjgbdhglocklcgno"
        registry.register(
            ParsedExtension(
                id = extId,
                name = "VeePN Notif Test",
                version = "1.0.0",
                description = "Test",
                manifestVersion = 3,
                permissions = listOf("notifications"),
                hostPermissions = emptyList(),
                backgroundScripts = listOf("bg.js"),
                isServiceWorker = true,
                contentScripts = emptyList()
            ),
            ExtensionState.INSTALLED_ENABLED
        )
        val bus = MessageBus()
        val eventManager = EventManager(bus, context)
        val permissionAdapter = ExtensionPermissionAdapter(context).apply { setRegistry(registry) }
        val permissionManager = PermissionManager(context, permissionAdapter).apply { setRegistry(registry) }
        val adapter = ExtensionNotificationsAdapter(context, permissionManager, registry, eventManager)
        val sender = ExtensionSender(
            extensionId = extId,
            url = "chrome-extension://$extId/bg.js",
            origin = "chrome-extension://$extId",
            contextType = ExtensionContextType.SERVICE_WORKER
        )

        val pngBaos = java.io.ByteArrayOutputStream()
        Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, pngBaos)
        val dataUrl = "data:image/png;base64," + Base64.encodeToString(pngBaos.toByteArray(), Base64.NO_WRAP)

        try {
            runBlocking {
                val basicNullType = adapter.create(
                    sender,
                    "notif_basic",
                    JSONObject().put("type", JSONObject.NULL).put("title", "Connected").put("message", "VPN ready")
                )
                assertEquals("notif_basic", basicNullType.getString("notificationId"))

                val listNotif = adapter.create(
                    sender,
                    "notif_list",
                    JSONObject()
                        .put("type", "list")
                        .put("title", "Server List")
                        .put("message", "")
                        .put(
                            "items",
                            JSONArray()
                                .put(JSONObject().put("title", "US").put("message", "Fast"))
                                .put(JSONObject().put("title", "UK").put("message", "Online"))
                        )
                )
                assertEquals("notif_list", listNotif.getString("notificationId"))

                val imageNotif = adapter.create(
                    sender,
                    "notif_image",
                    JSONObject()
                        .put("type", "image")
                        .put("title", "Banner")
                        .put("message", "Offer available")
                        .put("imageUrl", dataUrl)
                )
                assertEquals("notif_image", imageNotif.getString("notificationId"))

                val progressNotif = adapter.create(
                    sender,
                    "notif_progress",
                    JSONObject()
                        .put("type", "progress")
                        .put("title", "Connecting")
                        .put("message", "Handshake")
                        .put("progress", 40)
                )
                assertEquals("notif_progress", progressNotif.getString("notificationId"))

                val updated = adapter.update(sender, "notif_progress", JSONObject().put("progress", 100))
                assertTrue(updated.getBoolean("updated"))

                val all = adapter.getAll(sender)
                assertEquals(4, all.length())

                val cleared = adapter.clear(sender, "notif_progress")
                assertTrue(cleared.getBoolean("cleared"))
                assertEquals(3, adapter.getAll(sender).length())
            }

            assertEquals("granted", adapter.getPermissionLevel(sender))

            var unsupportedThrown = false
            try {
                runBlocking {
                    adapter.create(
                        sender,
                        "notif_bad",
                        JSONObject().put("type", "custom_invalid").put("title", "Bad").put("message", "Type")
                    )
                }
            } catch (_: UnsupportedOperationException) {
                unsupportedThrown = true
            }
            assertTrue("Non-Chrome template type must still throw UnsupportedOperationException", unsupportedThrown)
        } finally {
            adapter.clearAllForExtension(extId)
        }
    }
}
