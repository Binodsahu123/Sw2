package com.swift.browser.extensionengine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.swift.browser.extensionengine.chromedebugger.ChromeDebuggerPermissionChecker
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies P0, P1, and P2 Extension Permissions security fixes:
 * 1. ExtensionJsBridgeRouter.verifyApiPermission() rejects explicit user BLOCK without manifestJson fallback.
 * 2. ChromeDebuggerPermissionChecker rejects BLOCKED debugger permission and blocks restricted URL schemes.
 * 3. PermissionManager enforces explicit narrow host BLOCK over <all_urls> fallback.
 * 4. ExtensionPermissionAdapter enforces user gesture on non-POPUP/OPTIONS requests, rejects
 *    file:///chrome:///swift:///about: in contains(), and protects MV2 normalized host patterns in remove().
 * 5. OrionExtensionPermissionEngine.matchesPattern() delegates to ExtensionHostPatternMatcher.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExtensionPermissionsSecurityFixesTest {

    private lateinit var context: Context
    private lateinit var registry: ExtensionRegistryImpl
    private lateinit var permissionAdapter: ExtensionPermissionAdapter
    private lateinit var permissionManager: PermissionManager
    private lateinit var router: ExtensionJsBridgeRouter
    private lateinit var debuggerChecker: ChromeDebuggerPermissionChecker

    private val extId = "permsecfixext0000000000000000001"
    private val mv2ExtId = "permsecfixmv20000000000000000002"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        registry = ExtensionRegistryImpl()
        permissionAdapter = ExtensionPermissionAdapter(context).apply { setRegistry(registry) }
        permissionManager = PermissionManager(context, permissionAdapter).apply { setRegistry(registry) }
        debuggerChecker = ChromeDebuggerPermissionChecker(permissionManager, permissionAdapter, registry)

        val bus = MessageBus()
        val portManager = PortManager(bus)
        val coreServices = BrowserCoreServices.get(context)
        val eventManager = EventManager(bus, context)
        val dnrAdapter = ExtensionDnrAdapter(permissionAdapter, registry, ExtensionDnrRuleStore(context))
        val storageManager = StorageManager(ExtensionDatabase.getInstance(context), context, registry)
        val tabsAdapter = ExtensionTabsAdapter(coreServices.tabs, registry, permissionManager, bus, portManager)

        router = ExtensionJsBridgeRouter(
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
            historyAdapter = ExtensionHistoryAdapter(
                permissionManager,
                registry,
                eventManager,
                java.lang.reflect.Proxy.newProxyInstance(
                    com.swift.browser.historyengine.HistoryEngine::class.java.classLoader,
                    arrayOf(com.swift.browser.historyengine.HistoryEngine::class.java)
                ) { _, _, _ -> emptyList<Any>() } as com.swift.browser.historyengine.HistoryEngine
            ),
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

        permissionAdapter.onExtensionUninstalled(extId)
        permissionAdapter.onExtensionUninstalled(mv2ExtId)
    }

    @After
    fun tearDown() {
        permissionAdapter.onExtensionUninstalled(extId)
        permissionAdapter.onExtensionUninstalled(mv2ExtId)
    }

    private fun registerExt(
        id: String = extId,
        manifestVersion: Int = 3,
        permissions: List<String> = emptyList(),
        optionalPermissions: List<String> = emptyList(),
        hostPermissions: List<String> = emptyList(),
        optionalHostPermissions: List<String> = emptyList()
    ): ParsedExtension {
        val ext = ParsedExtension(
            id = id,
            name = "Permission Security Test",
            version = "1.0.0",
            manifestVersion = manifestVersion,
            isEnabled = true,
            isServiceWorker = manifestVersion >= 3,
            permissions = permissions,
            optionalPermissions = optionalPermissions,
            hostPermissions = hostPermissions,
            optionalHostPermissions = optionalHostPermissions,
            manifestJson = JSONObject()
                .put("manifest_version", manifestVersion)
                .put("name", "Permission Security Test")
                .put("version", "1.0.0")
                .put("permissions", JSONArray(permissions))
                .put("optional_permissions", JSONArray(optionalPermissions))
                .put("host_permissions", JSONArray(hostPermissions))
                .put("optional_host_permissions", JSONArray(optionalHostPermissions))
                .toString()
        )
        registry.register(ext, ExtensionState.INSTALLED_ENABLED)
        permissionAdapter.onExtensionRegistered(ext)
        return ext
    }

    @Test
    fun bridgeRouterHonorsUserBlockWithoutManifestFallback() = runBlocking {
        registerExt(
            permissions = listOf(
                "webRequest",
                "webRequestBlocking",
                "declarativeNetRequest",
                "bookmarks",
                "storage",
                "tabs"
            )
        )
        val sender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)

        permissionAdapter.setPermissionDecision(extId, "webRequest", "BLOCK")
        permissionAdapter.setPermissionDecision(extId, "webRequestBlocking", "BLOCK")
        permissionAdapter.setPermissionDecision(extId, "declarativeNetRequest", "BLOCK")
        permissionAdapter.setPermissionDecision(extId, "bookmarks", "BLOCK")
        permissionAdapter.setPermissionDecision(extId, "storage", "BLOCK")
        permissionAdapter.setPermissionDecision(extId, "tabs", "BLOCK")

        assertThrowsSecurityException {
            runBlocking { router.handleCall(sender, "webRequest.resolveAuthRequired", JSONArray().put(JSONObject())) }
        }
        assertThrowsSecurityException {
            runBlocking { router.handleCall(sender, "declarativeNetRequest.getDynamicRules", JSONArray()) }
        }
        assertThrowsSecurityException {
            runBlocking { router.handleCall(sender, "bookmarks.getTree", JSONArray()) }
        }
        assertThrowsSecurityException {
            runBlocking { router.handleCall(sender, "storage.local.get", JSONArray().put("key")) }
        }
        assertFalse(permissionAdapter.hasApiPermission(extId, "tabs"))
        assertEquals("BLOCK", permissionAdapter.getPermissionDecision(extId, "tabs"))
    }

    @Test
    fun debuggerPermissionCheckerHonorsBlockAndBlocksRestrictedSchemes() {
        registerExt(permissions = listOf("debugger"))

        debuggerChecker.verifyDebuggerPermission(extId)
        permissionAdapter.setPermissionDecision(extId, "debugger", "BLOCK")
        assertThrowsSecurityException {
            debuggerChecker.verifyDebuggerPermission(extId)
        }

        assertFalse(debuggerChecker.isTargetAttachable(extId, "about:blank", false))
        assertFalse(debuggerChecker.isTargetAttachable(extId, "chrome://extensions", false))
        assertFalse(debuggerChecker.isTargetAttachable(extId, "swift://extensions", false))
        assertFalse(debuggerChecker.isTargetAttachable(extId, "chrome://bookmarks", false))
        assertFalse(debuggerChecker.isTargetAttachable(extId, "file:///etc/hosts", false))

        permissionAdapter.setAllowedFileSchemeAccess(extId, true)
        assertTrue(debuggerChecker.isTargetAttachable(extId, "file:///etc/hosts", false))
        assertTrue(debuggerChecker.isTargetAttachable(extId, "https://example.com/page", false))
    }

    @Test
    fun permissionManagerHonorsNarrowHostBlockOverAllUrlsFallback() {
        registerExt(hostPermissions = listOf("<all_urls>"))
        permissionAdapter.setHostDecision(extId, "https://evil.com/*", "BLOCK")

        assertFalse(
            permissionManager.hasHostPermission(
                extId,
                listOf("<all_urls>"),
                emptyList(),
                "https://evil.com/secret"
            )
        )
        assertTrue(
            permissionManager.hasHostPermission(
                extId,
                listOf("<all_urls>"),
                emptyList(),
                "https://example.com/ok"
            )
        )
    }

    @Test
    fun adapterEnforcesUserGestureContainsRestrictionsAndMv2NormalizedRemove() = runBlocking {
        registerExt(
            id = extId,
            manifestVersion = 3,
            optionalPermissions = listOf("cookies"),
            hostPermissions = listOf("<all_urls>")
        )
        registerExt(
            id = mv2ExtId,
            manifestVersion = 2,
            permissions = listOf("tabs", "https://example.com/*")
        )

        // 1. Background request without user gesture is rejected with USER_GESTURE_REQUIRED
        val bgRes = AtomicReference<ExtensionPermissionResult?>(null)
        permissionAdapter.request(
            ExtensionPermissionRequest(
                extensionId = extId,
                permissions = listOf("cookies"),
                sourceContext = "BACKGROUND",
                isUserGesture = false
            )
        ) { bgRes.set(it) }
        val bgError = bgRes.get() as? ExtensionPermissionResult.Error
        assertEquals("USER_GESTURE_REQUIRED", bgError?.code)

        // 2. Router ignores untrusted JS userGesture=true from SERVICE_WORKER
        val swSender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)
        val spoofedResp = router.handleCall(
            swSender,
            "permissions.request",
            JSONArray().put(
                JSONObject()
                    .put("permissions", JSONArray().put("cookies"))
                    .put("userGesture", true)
            )
        ) as JSONObject
        assertFalse(spoofedResp.optBoolean("granted", true))
        assertEquals("USER_GESTURE_REQUIRED", spoofedResp.optString("code"))

        // 3. contains() rejects file:// without access and internal browser schemes
        assertFalse(permissionAdapter.contains(extId, origins = listOf("file:///a")))
        assertFalse(permissionAdapter.contains(extId, origins = listOf("chrome://settings/*")))
        assertFalse(permissionAdapter.contains(extId, origins = listOf("swift://flags/*")))
        assertFalse(permissionAdapter.contains(extId, origins = listOf("about:blank")))
        assertTrue(permissionAdapter.contains(extId, origins = listOf("https://example.com/*")))

        permissionAdapter.setAllowedFileSchemeAccess(extId, true)
        assertTrue(permissionAdapter.contains(extId, origins = listOf("file:///a")))

        // 4. remove() rejects removing MV2 host pattern declared in permissions[] with different casing
        val mv2RemoveRes = AtomicReference<ExtensionPermissionResult?>(null)
        permissionAdapter.remove(
            extensionId = mv2ExtId,
            origins = listOf("https://EXAMPLE.com/*")
        ) { mv2RemoveRes.set(it) }
        val mv2Err = mv2RemoveRes.get() as? ExtensionPermissionResult.Error
        assertEquals("CANNOT_REMOVE_REQUIRED", mv2Err?.code)

        // 5. Legacy OrionExtensionPermissionEngine.matchesPattern delegates to ExtensionHostPatternMatcher
        assertFalse(SwiftExtensionPermissionEngine.matchesPattern("<all_urls>", "chrome://settings/"))
        assertFalse(SwiftExtensionPermissionEngine.matchesPattern("*://*/*", "chrome://settings/"))
        assertTrue(SwiftExtensionPermissionEngine.matchesPattern("https://*.example.com/*", "https://sub.example.com/page"))
    }

    private fun assertThrowsSecurityException(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: SecurityException) {
            threw = true
        }
        assertTrue("Expected SecurityException to be thrown", threw)
    }
}
