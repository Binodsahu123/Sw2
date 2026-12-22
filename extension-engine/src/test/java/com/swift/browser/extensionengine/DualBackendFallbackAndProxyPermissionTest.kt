package com.swift.browser.extensionengine

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DualBackendFallbackAndProxyPermissionTest {

    @Test
    fun nativeUnavailableClassifierSeparatesRuntimeAbsenceFromJsErrors() {
        assertTrue(V8ServiceWorkerBackend.isNativeUnavailableFailure("NATIVE_V8_LIBS_MISSING: liborion_extension_v8.so"))
        assertTrue(V8ServiceWorkerBackend.isNativeUnavailableFailure("Isolated :v8worker unavailable (NATIVE_V8_FAILED)"))
        assertTrue(V8ServiceWorkerBackend.isNativeUnavailableFailure("Unable to bind isolated :v8worker process"))
        assertTrue(V8ServiceWorkerBackend.isGlobalNativeUnavailableReason("NATIVE_V8_LIBS_MISSING: not packaged"))
        assertTrue(V8ServiceWorkerBackend.isGlobalNativeUnavailableReason("NATIVE_V8_ABI_INVALID"))

        assertFalse(V8ServiceWorkerBackend.isNativeUnavailableFailure("SyntaxError: Unexpected token"))
        assertFalse(V8ServiceWorkerBackend.isNativeUnavailableFailure("ReferenceError: foo is not defined"))
        assertFalse(V8ServiceWorkerBackend.isGlobalNativeUnavailableReason("SyntaxError: Unexpected token"))
    }

    @Test
    fun backendSelectorRoutesToWebViewFallbackWhenNativeUnavailable() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val v8Backend = V8ServiceWorkerBackend(context, useIsolatedWorkerProcess = false)
        val webViewFallback = WebViewServiceWorkerBackend(context)
        val selector = ServiceWorkerBackendSelector(context, v8Backend, webViewFallback)

        val ext = ParsedExtension(
            id = "urbanvpn000000000000000000000001",
            name = "Urban VPN Proxy",
            version = "5.0.0",
            manifestVersion = 3,
            isServiceWorker = true,
            backgroundSpec = BackgroundSpec(serviceWorker = "service-worker/index.js")
        )

        assertSame(v8Backend, selector.selectBackendForExtension(ext))
        assertEquals("Native C++ V8 Isolate", selector.getBackendDisplayName(ext.id))

        selector.markNativeUnavailable("NATIVE_V8_LIBS_MISSING: non-NDK build")
        assertTrue(selector.isUsingFallback(ext.id))
        assertSame(webViewFallback, selector.selectBackendForExtension(ext))
        assertTrue(selector.getBackendDisplayName(ext.id).contains("WebView Worker Fallback"))
        assertTrue(selector.getBackendDisplayName(ext.id).contains("NATIVE_V8_LIBS_MISSING"))

        selector.clearFallbackState()
        assertFalse(selector.isUsingFallback(ext.id))
        assertSame(v8Backend, selector.selectBackendForExtension(ext))
    }

    @Test
    fun wakeControllerFallsBackWithoutCrashCountOrQuarantineWhenV8LibsMissing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val swRegistry = ServiceWorkerRegistry()
        val extRegistry = ExtensionRegistryImpl()
        val extId = "onevpn00000000000000000000000001"
        val extDir = ExtensionDirectoryResolver.getExtensionDir(context, extId, "1VPN")
        extDir.mkdirs()
        File(extDir, "background.bundle.js").writeText("console.log('1vpn worker ready');")

        val ext = ParsedExtension(
            id = extId,
            name = "1VPN",
            version = "3.0.0",
            manifestVersion = 3,
            isEnabled = true,
            isServiceWorker = true,
            backgroundSpec = BackgroundSpec(serviceWorker = "background.bundle.js")
        )
        extRegistry.register(ext, ExtensionState.INSTALLED_ENABLED)
        swRegistry.register(extId, "background.bundle.js", isMV3 = true)
        swRegistry.transitionState(extId, ServiceWorkerState.DORMANT)

        val workerManager = com.swift.browser.extensionv8.V8WorkerManager(context)
        val missingV8Runtime = object : com.swift.browser.extensionv8.V8RuntimeInterface {
            override val workerManager = workerManager
            override val config = com.swift.browser.extensionv8.V8RuntimeConfig()
            override fun ensureInitialized() = false
            override fun ensureReadyForWorker() = false
            override fun hasOrionNativeV8() = false
            override fun isNativeV8Available() = false
            override fun backendStatus() = "NATIVE_V8_LIBS_MISSING"
            override fun isV8Supported() = false
            override fun isV8Ready() = false
            override fun isV8BackendAvailable() = false
            override fun getV8Version() = "UNAVAILABLE"
            override fun getRuntimeVersion() = "UNAVAILABLE"
            override fun getHeaderVersion() = "UNAVAILABLE"
            override fun getV8GitRevision() = "UNAVAILABLE"
            override fun getV8BuildInfo() = "UNAVAILABLE"
            override fun shutdown() {}
        }
        val v8Backend = V8ServiceWorkerBackend(
            context = context,
            v8RuntimeProvider = { missingV8Runtime },
            useIsolatedWorkerProcess = false
        )
        val fallbackBackend = WebViewServiceWorkerBackend(context)
        val selector = ServiceWorkerBackendSelector(context, v8Backend, fallbackBackend)
        val coordinator = Mv3ServiceWorkerLifecycleCoordinator(swRegistry)
        val bootstrapCalls = AtomicInteger(0)
        val terminalFailure = AtomicBoolean(false)

        val wakeController = ServiceWorkerWakeController(
            serviceWorkerRegistry = swRegistry,
            executionBackend = v8Backend,
            extensionRegistry = extRegistry,
            bootstrapScriptProvider = {
                bootstrapCalls.incrementAndGet()
                "window._swiftGetExtensionContext = function() { return {}; };"
            },
            backendSelector = selector,
            lifecyclePolicy = coordinator
        )
        wakeController.onTerminalStartupFailure = { _, _ -> terminalFailure.set(true) }

        val startedLatch = CountDownLatch(1)
        wakeController.wakeAndExecute(extId, null, object : ServiceWorkerWakeController.WakeCallback {
            override fun onWoken(extensionId: String, success: Boolean) {
                startedLatch.countDown()
            }
        })

        val deadline = System.currentTimeMillis() + 2_000L
        while (bootstrapCalls.get() == 0 && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Selector must activate WebView fallback when V8 libs are missing", selector.isUsingFallback(extId))
        assertTrue("Fallback must compile extension bootstrap script", bootstrapCalls.get() >= 1)
        assertFalse("Missing native libs must never trigger terminal startup failure", terminalFailure.get())
        assertEquals("Missing native libs must not increment worker crashCount", 0, swRegistry.getWorker(extId)?.crashCount ?: -1)

        wakeController.shutdown()
        fallbackBackend.stopAll()
        extDir.deleteRecursively()
    }

    @Test
    fun permissionManagerAndProxyRouterEnforceSingleSourceOfTruthAndCanonicalRoutes() = runBlocking {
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
        val proxyAdapter = ExtensionProxyAdapter(context, permissionManager, registry, eventManager)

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
            context = context,
            proxyAdapter = proxyAdapter
        )

        val grantedId = "vpnextgranted0000000000000000001"
        val deniedId = "vpnextdenied00000000000000000002"
        registry.register(
            ParsedExtension(
                id = grantedId,
                name = "VPN Granted",
                version = "1.0.0",
                manifestVersion = 3,
                isEnabled = true,
                permissions = listOf("proxy", "storage")
            ),
            ExtensionState.INSTALLED_ENABLED
        )
        registry.register(
            ParsedExtension(
                id = deniedId,
                name = "No Proxy Perm",
                version = "1.0.0",
                manifestVersion = 3,
                isEnabled = true,
                permissions = listOf("storage")
            ),
            ExtensionState.INSTALLED_ENABLED
        )

        assertFalse(permissionManager.hasApiPermission(deniedId, listOf("proxy"), "proxy"))
        assertTrue(permissionManager.hasApiPermission(grantedId, emptyList(), "proxy"))

        val deniedSender = ExtensionSender(extensionId = deniedId, contextType = ExtensionContextType.SERVICE_WORKER)
        var securityDenied = false
        try {
            router.handleCall(deniedSender, "proxy.settings.get", JSONArray())
        } catch (_: SecurityException) {
            securityDenied = true
        }
        assertTrue("proxy.settings.get must fail closed when 'proxy' permission is absent", securityDenied)

        val grantedSender = ExtensionSender(extensionId = grantedId, contextType = ExtensionContextType.SERVICE_WORKER)
        val setPayload = JSONObject().put(
            "value",
            JSONObject()
                .put("mode", "fixed_servers")
                .put(
                    "rules",
                    JSONObject().put(
                        "singleProxy",
                        JSONObject().put("scheme", "http").put("host", "proxy.example.test").put("port", 8080)
                    )
                )
        )
        val setResp = router.handleCall(grantedSender, "proxy.settings.set", JSONArray().put(setPayload)) as JSONObject
        assertEquals("success", setResp.getString("status"))
        assertEquals("fixed_servers", setResp.getString("mode"))
        assertEquals(1, setResp.getInt("activeProxyCount"))

        val getCanonical = router.handleCall(grantedSender, "proxy.settings.get", JSONArray()) as JSONObject
        val getAlias = router.handleCall(grantedSender, "proxy.get", JSONArray()) as JSONObject
        assertEquals("controlled_by_this_extension", getCanonical.getString("levelOfControl"))
        assertEquals(getCanonical.getJSONObject("value").toString(), getAlias.getJSONObject("value").toString())
        assertNotNull(proxyAdapter.getActiveOwnerExtensionId())
        assertEquals(grantedId, proxyAdapter.getActiveOwnerExtensionId())

        proxyAdapter.clearSettingsIfOwnedBy(grantedId, removeSavedConfig = true)
        assertFalse(proxyAdapter.isProxyActive())
        assertEquals(0, proxyAdapter.getActiveProxyEndpoints().size)
    }
}
