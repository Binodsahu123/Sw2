package com.swift.browser.extensionengine

import android.content.Context
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.swift.browser.permissionengine.ExtensionHostPatternMatcher
import com.swift.browser.permissionengine.PermissionDialogEngine
import com.swift.browser.tabengine.api.TabEngineProvider
import com.swift.browser.tabengine.model.TabModel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies the Kiwi-Style Extension Permissions & Live C++ Gate Architecture:
 * 1. Live `UpdateExtensionPermissions` sync to `V8ServiceWorkerBackend` on toggles, overrides,
 *    runtime `chrome.permissions.request()` grant, and `chrome.permissions.remove()` revoke.
 * 2. `file://` scheme access gating & host pattern parity (IPv6, userinfo, query/fragment).
 * 3. `activeTab` temporary per-tab grant & `tabs` sensitive field redaction (`url`/`title`/`favIconUrl`).
 * 4. `unlimitedStorage` strict grant verification (not granted merely by `optionalPermissions`).
 * 5. `ExtensionContentSettingsAdapter` live pattern matching, WebView enforcement, and observer callback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KiwiPermissionsLiveSyncTest {

    private lateinit var context: Context
    private lateinit var registry: ExtensionRegistryImpl
    private lateinit var permissionAdapter: ExtensionPermissionAdapter
    private lateinit var permissionManager: PermissionManager
    private lateinit var messageBus: MessageBus
    private lateinit var eventManager: EventManager
    private lateinit var portManager: PortManager

    private val syncExtId = "kiwisyncext000000000000000000001"
    private val minimalExtId = "kiwiminext0000000000000000000002"
    private val contentSettingsExtId = "kiwicsext00000000000000000000003"
    private val contentSettingsOtherExtId = "kiwicsext00000000000000000000004"

    data class SyncedPolicySnapshot(
        val extensionId: String,
        val permissions: List<String>,
        val hostPatterns: List<String>,
        val allowedInPrivate: Boolean,
        val allowedFileSchemeAccess: Boolean
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        registry = ExtensionRegistryImpl()
        permissionAdapter = ExtensionPermissionAdapter(context).apply { setRegistry(registry) }
        permissionManager = PermissionManager(context, permissionAdapter).apply { setRegistry(registry) }
        messageBus = MessageBus()
        eventManager = EventManager(messageBus, context)
        portManager = PortManager(messageBus)
        cleanupTestState()
    }

    @After
    fun tearDown() {
        cleanupTestState()
    }

    private fun cleanupTestState() {
        listOf(syncExtId, minimalExtId, contentSettingsExtId, contentSettingsOtherExtId).forEach { extId ->
            permissionAdapter.onExtensionUninstalled(extId)
            permissionAdapter.revokeActiveTabForExtension(extId)
        }
        context.getSharedPreferences("extension_content_settings", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun registerExtension(
        id: String,
        permissions: List<String>,
        optionalPermissions: List<String> = emptyList(),
        hostPermissions: List<String> = emptyList(),
        optionalHostPermissions: List<String> = emptyList()
    ): ParsedExtension {
        val ext = ParsedExtension(
            id = id,
            name = "Kiwi Permission Test",
            version = "1.0.0",
            manifestVersion = 3,
            isEnabled = true,
            isServiceWorker = true,
            permissions = permissions,
            optionalPermissions = optionalPermissions,
            hostPermissions = hostPermissions,
            optionalHostPermissions = optionalHostPermissions,
            backgroundSpec = BackgroundSpec(serviceWorker = "background.js"),
            manifestJson = JSONObject()
                .put("manifest_version", 3)
                .put("name", "Kiwi Permission Test")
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
    fun livePermissionMutationsSyncImmediatelyToV8Backend() {
        registerExtension(
            id = syncExtId,
            permissions = listOf("storage", "alarms"),
            optionalPermissions = listOf("cookies"),
            hostPermissions = listOf("https://example.com/*"),
            optionalHostPermissions = listOf("https://*.trusted.org/*")
        )

        val backend = V8ServiceWorkerBackend(context = context, useIsolatedWorkerProcess = false)
        val swRegistry = ServiceWorkerRegistry()
        val wakeController = ServiceWorkerWakeController(
            serviceWorkerRegistry = swRegistry,
            executionBackend = backend,
            extensionRegistry = registry,
            bootstrapScriptProvider = { "" },
            permissionAdapter = permissionAdapter,
            lifecyclePolicy = Mv3ServiceWorkerLifecycleCoordinator(swRegistry)
        )
        backend.setMessagingInfrastructure(
            messageBus = messageBus,
            portManager = portManager,
            serviceWorkerRegistry = swRegistry,
            wakeController = wakeController,
            extensionRegistry = registry,
            eventManager = eventManager
        )
        backend.setPermissionAdapter(permissionAdapter)

        val pushed = CopyOnWriteArrayList<SyncedPolicySnapshot>()
        backend.onPermissionsSyncedToV8 = { id, perms, hosts, inPrivate, fileAccess ->
            pushed.add(SyncedPolicySnapshot(id, perms, hosts, inPrivate, fileAccess))
        }

        // 1. Toggle Allow in Private -> pushes allowedInPrivate = true
        permissionAdapter.setAllowedInPrivate(syncExtId, true)
        assertTrue("Expected live sync after setAllowedInPrivate", pushed.isNotEmpty())
        assertTrue(pushed.last().allowedInPrivate)
        assertFalse(pushed.last().allowedFileSchemeAccess)

        // 2. Toggle Allow access to file URLs -> pushes allowedFileSchemeAccess = true
        permissionAdapter.setAllowedFileSchemeAccess(syncExtId, true)
        assertTrue(pushed.last().allowedFileSchemeAccess)
        assertTrue(pushed.last().allowedInPrivate)

        // 3. Block an API permission -> effective list drops "alarms"
        permissionAdapter.setPermissionDecision(syncExtId, "alarms", "BLOCK")
        assertFalse("Blocked permission must be removed from effective V8 gate set", pushed.last().permissions.contains("alarms"))
        assertTrue(pushed.last().permissions.contains("storage"))

        // 4. Runtime chrome.permissions.request() approved by user -> pushes newly granted "cookies" & host
        val requestResult = AtomicReference<ExtensionPermissionResult?>(null)
        permissionAdapter.request(
            ExtensionPermissionRequest(
                extensionId = syncExtId,
                permissions = listOf("cookies"),
                origins = listOf("https://*.trusted.org/*"),
                sourceContext = "POPUP",
                isUserGesture = true
            )
        ) { res -> requestResult.set(res) }

        val activePrompt = PermissionDialogEngine.activeExtensionPrompt.value
        assertNotNull("Expected Material 3 runtime permission prompt to be queued", activePrompt)
        assertEquals(syncExtId, activePrompt?.extensionId)
        activePrompt?.onResponse(true)

        assertTrue(requestResult.get() is ExtensionPermissionResult.Granted)
        assertTrue("Granted optional permission should sync live to V8", pushed.last().permissions.contains("cookies"))
        assertTrue("Granted optional host should sync live to V8", pushed.last().hostPatterns.contains("https://*.trusted.org/*"))

        // 5. Runtime chrome.permissions.remove() -> pushes updated effective set without "cookies"
        val removeResult = AtomicReference<ExtensionPermissionResult?>(null)
        permissionAdapter.remove(
            extensionId = syncExtId,
            permissions = listOf("cookies"),
            origins = listOf("https://*.trusted.org/*")
        ) { res -> removeResult.set(res) }

        assertTrue(removeResult.get() is ExtensionPermissionResult.Granted)
        assertFalse("Revoked optional permission should be stripped from V8 gate", pushed.last().permissions.contains("cookies"))
        assertFalse("Revoked optional host should be stripped from V8 gate", pushed.last().hostPatterns.contains("https://*.trusted.org/*"))
    }

    @Test
    fun fileSchemeAccessIsGatedByToggleAndHostMatcherParityHolds() {
        registerExtension(
            id = syncExtId,
            permissions = listOf("storage"),
            hostPermissions = listOf("<all_urls>")
        )

        // Even with <all_urls>, file:// is blocked by default until user enables Allow access to file URLs
        assertFalse(permissionAdapter.isAllowedFileSchemeAccess(syncExtId))
        assertFalse(permissionAdapter.hasHostPermission(syncExtId, "file:///sdcard/Download/index.html"))
        assertTrue(permissionAdapter.hasHostPermission(syncExtId, "https://example.com/page"))

        // Enable file:// toggle -> file:// host check passes
        permissionAdapter.setAllowedFileSchemeAccess(syncExtId, true)
        assertTrue(permissionAdapter.isAllowedFileSchemeAccess(syncExtId))
        assertTrue(permissionAdapter.hasHostPermission(syncExtId, "file:///sdcard/Download/index.html"))
        assertTrue(permissionManager.isAllowedFileSchemeAccess(syncExtId))
        assertTrue(permissionManager.hasHostPermission(syncExtId, "file:///sdcard/Download/index.html"))

        // Host pattern matcher parity edge cases (matching C++ kiwi_permission_gate & kiwi_url_pattern_matcher)
        assertTrue(ExtensionHostPatternMatcher.matches("file:///*", "file:///sdcard/index.html#sec"))
        assertTrue(ExtensionHostPatternMatcher.matches("http://[::1]/*", "http://[::1]:8080/api?k=v#frag"))
        assertTrue(ExtensionHostPatternMatcher.matches("https://*.example.com/*", "https://user:pass@sub.example.com:8443/path?x=1#top"))
        assertTrue(ExtensionHostPatternMatcher.matches("https://*.example.com/*", "https://example.com/"))
        assertFalse(ExtensionHostPatternMatcher.matches("https://*.example.com/*", "https://notexample.com/"))
    }

    @Test
    fun tabsSensitiveFieldsAreRedactedWithoutTabsHostOrActiveTabPermission() {
        registerExtension(
            id = minimalExtId,
            permissions = listOf("activeTab"),
            hostPermissions = emptyList()
        )

        val tabEngine = TabEngineProvider.getEngine(context)
        val tabsAdapter = ExtensionTabsAdapter(
            tabEngine = tabEngine,
            registry = registry,
            permissionManager = permissionManager,
            messageBus = messageBus,
            portManager = portManager,
            eventManager = eventManager
        )

        val tab = TabModel(
            id = "tab-101",
            url = "https://private-bank.example/account",
            title = "My Bank Account",
            faviconUrl = "https://private-bank.example/favicon.ico"
        )

        // 1. Without tabs permission, host permission, or activeTab click -> redact url, title, favIconUrl
        val redacted = tabsAdapter.formatTabObject(tab, minimalExtId, isActive = true, index = 0)
        assertFalse("url must be redacted without tabs/host/activeTab", redacted.has("url"))
        assertFalse("title must be redacted without tabs/host/activeTab", redacted.has("title"))
        assertFalse("favIconUrl must be redacted without tabs/host/activeTab", redacted.has("favIconUrl"))

        // 2. Grant temporary activeTab on toolbar action click -> sensitive fields become visible for that tab
        permissionAdapter.grantActiveTabAccess(minimalExtId, tab.id, tab.url)
        val granted = tabsAdapter.formatTabObject(tab, minimalExtId, isActive = true, index = 0)
        assertEquals(tab.url, granted.optString("url"))
        assertEquals(tab.title, granted.optString("title"))
        assertEquals(tab.faviconUrl, granted.optString("favIconUrl"))

        // 3. Navigating to a different origin revokes temporary activeTab grant -> redacted again
        permissionAdapter.revokeActiveTabForTab(tab.id, "https://other-site.example/home")
        val afterNavTab = tab.copy(url = "https://other-site.example/home", title = "Other Site")
        val revoked = tabsAdapter.formatTabObject(afterNavTab, minimalExtId, isActive = true, index = 0)
        assertFalse("url must be redacted after cross-origin navigation revokes activeTab", revoked.has("url"))
        assertFalse("title must be redacted after cross-origin navigation revokes activeTab", revoked.has("title"))
    }

    @Test
    fun unlimitedStorageRequiresExplicitGrantNotOptionalDeclaration() {
        registerExtension(
            id = minimalExtId,
            permissions = listOf("storage"),
            optionalPermissions = listOf("unlimitedStorage")
        )

        val database = ExtensionDatabase.getInstance(context)
        val storageManager = StorageManager(database, context, registry, permissionAdapter = permissionAdapter)

        // Declared only in optional_permissions -> NOT granted yet
        assertFalse(
            "optional unlimitedStorage must not grant unlimited quota until requested and approved",
            storageManager.hasUnlimitedStorage(minimalExtId)
        )

        // After runtime approval -> granted
        permissionAdapter.request(
            ExtensionPermissionRequest(
                extensionId = minimalExtId,
                permissions = listOf("unlimitedStorage"),
                sourceContext = "POPUP",
                isUserGesture = true
            )
        ) { }
        PermissionDialogEngine.activeExtensionPrompt.value?.onResponse(true)

        assertTrue(
            "approved optional unlimitedStorage must unlock unlimited quota",
            storageManager.hasUnlimitedStorage(minimalExtId)
        )
    }

    @Test
    fun contentSettingsEnforcesCanonicalPatternsAndOverridesOnlyExplicitWebSettings() {
        registerExtension(
            id = contentSettingsExtId,
            permissions = listOf("contentSettings")
        )
        val adapter = ExtensionContentSettingsAdapter(context, permissionManager, registry)
        val sender = ExtensionSender(
            extensionId = contentSettingsExtId,
            contextType = ExtensionContextType.SERVICE_WORKER
        )

        val observedEvents = CopyOnWriteArrayList<Triple<String, String?, String?>>()
        adapter.onContentSettingsChanged = { type, pattern, setting ->
            observedEvents.add(Triple(type, pattern, setting))
        }

        // Set JavaScript = block on https://*.example.com/* and location = block on [*.]blocked.test
        adapter.setSetting(
            sender,
            "javascript",
            JSONObject()
                .put("primaryPattern", "https://*.example.com/*")
                .put("setting", "block")
        )
        adapter.setSetting(
            sender,
            "location",
            JSONObject()
                .put("primaryPattern", "[*.]blocked.test")
                .put("setting", "block")
        )

        assertEquals(2, observedEvents.size)
        assertEquals("block", adapter.getExplicitSettingOrNull("javascript", "https://sub.example.com/app"))
        assertNull(adapter.getExplicitSettingOrNull("javascript", "https://allowed.org/app"))
        assertEquals("block", adapter.getExplicitSettingOrNull("location", "https://maps.blocked.test/near"))
        assertFalse(adapter.isContentAllowed("location", "https://maps.blocked.test/near"))
        assertTrue(adapter.isContentAllowed("location", "https://maps.allowed.test/near"))

        // Apply to a Robolectric WebView: JS disabled on sub.example.com, untouched (remains true) on allowed.org
        val webView = WebView(context)
        webView.settings.javaScriptEnabled = true
        webView.settings.loadsImagesAutomatically = true
        webView.settings.javaScriptCanOpenWindowsAutomatically = true

        adapter.applySettingsToWebView(webView, "https://sub.example.com/app")
        assertFalse("Explicit javascript=block rule must disable WebView JS", webView.settings.javaScriptEnabled)
        assertTrue("Unset images rule must leave loadsImagesAutomatically intact", webView.settings.loadsImagesAutomatically)
        assertTrue("Unset popups rule must preserve the WebView's captured default", webView.settings.javaScriptCanOpenWindowsAutomatically)

        // Reset JS true and apply for non-matching site -> stays true
        webView.settings.javaScriptEnabled = true
        adapter.applySettingsToWebView(webView, "https://allowed.org/app")
        assertTrue(webView.settings.javaScriptEnabled)
    }

    @Test
    fun contentSettingsRulesAreOwnedByTheExtensionAndUnsupportedTypesDoNotPersist() {
        registerExtension(id = contentSettingsExtId, permissions = listOf("contentSettings"))
        registerExtension(id = contentSettingsOtherExtId, permissions = listOf("contentSettings"))
        val adapter = ExtensionContentSettingsAdapter(context, permissionManager, registry)
        val first = ExtensionSender(extensionId = contentSettingsExtId, contextType = ExtensionContextType.SERVICE_WORKER)
        val second = ExtensionSender(extensionId = contentSettingsOtherExtId, contextType = ExtensionContextType.SERVICE_WORKER)
        val pattern = "https://owned.example/*"

        adapter.setSetting(first, "javascript", JSONObject().put("primaryPattern", pattern).put("setting", "block"))
        assertEquals("block", adapter.getExplicitSettingOrNull("javascript", "https://owned.example/page"))
        adapter.setSetting(second, "javascript", JSONObject().put("primaryPattern", pattern).put("setting", "allow"))
        assertEquals("allow", adapter.getExplicitSettingOrNull("javascript", "https://owned.example/page"))

        // Clearing an extension's rule must not delete another extension's policy.
        adapter.clearSetting(second, "javascript", JSONObject().put("primaryPattern", pattern))
        assertEquals("block", adapter.getExplicitSettingOrNull("javascript", "https://owned.example/page"))

        assertThrows(UnsupportedOperationException::class.java) {
            adapter.setSetting(first, "cookies", JSONObject().put("primaryPattern", pattern).put("setting", "block"))
        }
        assertThrows(UnsupportedOperationException::class.java) {
            adapter.getResourceIdentifiers(first, "javascript")
        }
    }

    @Test
    fun blockedHostsAndImplicitApiBlocksSyncLiveToV8Backend() {
        registerExtension(
            id = syncExtId,
            permissions = listOf("storage", "tabs"),
            hostPermissions = listOf("<all_urls>")
        )

        val backend = V8ServiceWorkerBackend(context = context, useIsolatedWorkerProcess = false)
        backend.setPermissionAdapter(permissionAdapter)

        val pushedBlocks = CopyOnWriteArrayList<Triple<String, List<String>, List<String>>>()
        backend.onBlockedPolicySyncedToV8 = { id, blockedHosts, blockedPerms ->
            pushedBlocks.add(Triple(id, blockedHosts, blockedPerms))
        }

        // Initially storage/tabs are allowed by Option B parity with Kotlin.
        assertTrue(permissionAdapter.hasApiPermission(syncExtId, "storage"))
        assertTrue(permissionAdapter.hasApiPermission(syncExtId, "tabs"))

        // Narrow host BLOCK while <all_urls> remains granted.
        permissionAdapter.setHostDecision(syncExtId, "https://evil.com/*", "BLOCK")
        assertTrue(pushedBlocks.isNotEmpty())
        assertTrue(pushedBlocks.last().second.contains("https://evil.com/*"))
        assertFalse(permissionAdapter.hasHostPermission(syncExtId, "https://evil.com/path"))
        assertTrue(permissionAdapter.hasHostPermission(syncExtId, "https://good.com/path"))

        // Explicit BLOCK on implicit storage/tabs removes them and pushes to V8.
        permissionAdapter.setPermissionDecision(syncExtId, "storage", "BLOCK")
        permissionAdapter.setPermissionDecision(syncExtId, "tabs", "BLOCK")
        assertTrue(pushedBlocks.last().third.contains("storage"))
        assertTrue(pushedBlocks.last().third.contains("tabs"))
        assertFalse(permissionAdapter.hasApiPermission(syncExtId, "storage"))
        assertFalse(permissionAdapter.hasApiPermission(syncExtId, "tabs"))
    }
}
