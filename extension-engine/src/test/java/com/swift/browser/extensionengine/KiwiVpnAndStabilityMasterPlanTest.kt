package com.swift.browser.extensionengine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.swift.browser.extensionv8.V8WorkerBootstrap
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies Phases C & D of the Kiwi-Style V8 Service Worker, Rust DNR & VPN Extension Master Plan:
 * - BOOT_QUARANTINE requires repeated `:v8worker` crashes (>= 2) rather than a single stale INSTALLING marker
 * - VPN `chrome.webRequest.onAuthRequired` proxy credential flow, cancel, timeout, and permission gate
 * - `chrome.privacy.network.webRTCIPHandlingPolicy` persistence & WebRTC listener propagation
 * - `chrome.proxy` `isProxyActive()` tracking for `fixed_servers` and `pac_script`
 * - `ExtensionRustDnrAccelerator` memory-pressure guard, payload budget cap, off-thread assembly, and Kotlin fallback
 * - `V8WorkerBootstrap` persistent `caches` re-wrapping, `indexedDB` immediate persist scheduling, and `webRequest.onAuthRequired`
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KiwiVpnAndStabilityMasterPlanTest {

    private lateinit var context: Context
    private lateinit var registry: ExtensionRegistryImpl
    private lateinit var permissionAdapter: ExtensionPermissionAdapter
    private lateinit var permissionManager: PermissionManager
    private lateinit var messageBus: MessageBus
    private lateinit var eventManager: EventManager
    private lateinit var dnrAdapter: ExtensionDnrAdapter

    private val testExtId = "vpnextension00000000000000000001"
    private val unprivilegedExtId = "nopermext00000000000000000000002"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        registry = ExtensionRegistryImpl()
        permissionAdapter = ExtensionPermissionAdapter(context).apply { setRegistry(registry) }
        permissionManager = PermissionManager(context, permissionAdapter).apply { setRegistry(registry) }
        messageBus = MessageBus()
        eventManager = EventManager(messageBus, context)
        dnrAdapter = ExtensionDnrAdapter(permissionAdapter, registry, ExtensionDnrRuleStore(context))
        cleanupTestState()
    }

    @After
    fun tearDown() {
        cleanupTestState()
    }

    private fun cleanupTestState() {
        ExtensionInstallPolicy.clearStartupAttempt(context, testExtId)
        ExtensionInstallPolicy.clearQuarantineReason(context, testExtId)
        ExtensionInstallPolicy.clearWorkerCrashCount(context, testExtId)
        context.getSharedPreferences("extension_privacy_settings", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("swift_extension_proxy_settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun registerExtension(
        id: String,
        permissions: List<String>,
        hostPermissions: List<String> = listOf("<all_urls>")
    ): ParsedExtension {
        val ext = ParsedExtension(
            id = id,
            name = "Swift VPN Test",
            version = "1.0.0",
            manifestVersion = 3,
            isEnabled = true,
            isServiceWorker = true,
            permissions = permissions,
            hostPermissions = hostPermissions,
            backgroundSpec = BackgroundSpec(serviceWorker = "background.js"),
            manifestJson = JSONObject()
                .put("manifest_version", 3)
                .put("name", "Swift VPN Test")
                .put("version", "1.0.0")
                .put("permissions", JSONArray(permissions))
                .put("host_permissions", JSONArray(hostPermissions))
                .toString()
        )
        registry.register(ext, ExtensionState.INSTALLED_ENABLED)
        return ext
    }

    @Test
    fun bootQuarantineRequiresRepeatedV8WorkerCrashes() {
        val now = 1_700_000_000_000L
        ExtensionInstallPolicy.markStartupAttempt(context, testExtId, "INSTALLING")

        // 0 crashes -> must NOT quarantine on boot
        assertFalse(ExtensionInstallPolicy.shouldQuarantineOnBoot(context, testExtId, now))

        // 1 crash -> still below threshold (BOOT_QUARANTINE_MIN_CRASH_COUNT = 3)
        val count1 = ExtensionInstallPolicy.recordWorkerCrash(context, testExtId, now)
        assertEquals(1, count1)
        assertFalse(ExtensionInstallPolicy.shouldQuarantineOnBoot(context, testExtId, now + 1_000L))

        // 2nd crash -> still below threshold (BOOT_QUARANTINE_MIN_CRASH_COUNT = 3)
        val count2 = ExtensionInstallPolicy.recordWorkerCrash(context, testExtId, now + 2_000L)
        assertEquals(2, count2)
        assertFalse(ExtensionInstallPolicy.shouldQuarantineOnBoot(context, testExtId, now + 2_500L))

        // 3rd crash inside window -> SHOULD quarantine on boot
        val count3 = ExtensionInstallPolicy.recordWorkerCrash(context, testExtId, now + 3_000L)
        assertEquals(3, count3)
        assertTrue(ExtensionInstallPolicy.shouldQuarantineOnBoot(context, testExtId, now + 3_500L))

        // Past rolling crash window -> expired, must NOT quarantine
        val expiredNow = now + ExtensionInstallPolicy.WORKER_CRASH_WINDOW_MS + 10_000L
        assertEquals(0, ExtensionInstallPolicy.getWorkerCrashCount(context, testExtId, expiredNow))
        assertFalse(ExtensionInstallPolicy.shouldQuarantineOnBoot(context, testExtId, expiredNow))

        // Clearing crash count after healthy start resets quarantine eligibility
        ExtensionInstallPolicy.recordWorkerCrash(context, testExtId, now)
        ExtensionInstallPolicy.recordWorkerCrash(context, testExtId, now + 500L)
        ExtensionInstallPolicy.recordWorkerCrash(context, testExtId, now + 900L)
        ExtensionInstallPolicy.clearWorkerCrashCount(context, testExtId)
        assertEquals(0, ExtensionInstallPolicy.getWorkerCrashCount(context, testExtId, now + 1_000L))
        assertFalse(ExtensionInstallPolicy.shouldQuarantineOnBoot(context, testExtId, now + 1_000L))
    }

    @Test
    fun webRequestOnAuthRequiredSuppliesProxyCredentialsAndHandlesCancelAndTimeout() {
        registerExtension(
            id = testExtId,
            permissions = listOf("proxy", "webRequest", "webRequestAuthProvider")
        )
        registerExtension(
            id = unprivilegedExtId,
            permissions = listOf("storage")
        )
        val adapter = ExtensionWebRequestAdapter(permissionAdapter, registry, eventManager, dnrAdapter)

        // 1. Credentials flow
        val receivedAuthRequestId = AtomicReference<String?>(null)
        val receivedHost = AtomicReference<String?>(null)
        val resolutionRef = AtomicReference<AuthRequiredResolution?>(null)
        val credLatch = CountDownLatch(1)

        val listener = object : MessageListener {
            override fun onMessageReceived(
                extensionId: String,
                senderTabId: String?,
                message: JSONObject,
                callbackId: String?,
                targetTabId: String?
            ) {
                if (extensionId == testExtId && message.optString("eventName") == "webRequest.onAuthRequired") {
                    val data = message.optJSONObject("data") ?: return
                    val authReqId = data.optString("authRequestId")
                    receivedAuthRequestId.set(authReqId)
                    receivedHost.set(data.optJSONObject("details")?.optJSONObject("challenger")?.optString("host"))
                    val sender = ExtensionSender(extensionId = testExtId, contextType = ExtensionContextType.SERVICE_WORKER)
                    val res = adapter.resolveAuthRequired(
                        sender = sender,
                        authRequestId = authReqId,
                        response = JSONObject().put(
                            "authCredentials",
                            JSONObject().put("username", "vpn_user").put("password", "s3cr3t")
                        )
                    )
                    assertTrue(res.optBoolean("resolved"))
                }
            }

            override fun onResponseReceived(extensionId: String, callbackId: String, response: Any) {}
        }
        messageBus.registerListener(listener)

        try {
            adapter.requestAuthCredentials(
                host = "proxy.vpn.example",
                port = 8443,
                realm = "VPN Proxy",
                isProxy = true,
                timeoutMs = 1_500L
            ) { resolution ->
                resolutionRef.set(resolution)
                credLatch.countDown()
            }

            assertTrue("Expected auth credentials resolution", credLatch.await(2, TimeUnit.SECONDS))
            assertNotNull(receivedAuthRequestId.get())
            assertEquals("proxy.vpn.example", receivedHost.get())
            val resolved = resolutionRef.get()
            assertNotNull(resolved)
            assertTrue(resolved!!.handled)
            assertFalse(resolved.cancel)
            assertEquals("vpn_user", resolved.username)
            assertEquals("s3cr3t", resolved.password)
        } finally {
            messageBus.unregisterListener(listener)
        }

        // 2. Unauthorized extension cannot call resolveAuthRequired
        try {
            adapter.resolveAuthRequired(
                sender = ExtensionSender(extensionId = unprivilegedExtId, contextType = ExtensionContextType.SERVICE_WORKER),
                authRequestId = "auth_fake_1",
                response = JSONObject().put("cancel", true)
            )
            fail("Expected SecurityException for extension without webRequestAuthProvider/proxy permission")
        } catch (_: SecurityException) {
            // Expected
        }

        // 3. Cancel flow
        val cancelLatch = CountDownLatch(1)
        val cancelRef = AtomicReference<AuthRequiredResolution?>(null)
        val cancelListener = object : MessageListener {
            override fun onMessageReceived(
                extensionId: String,
                senderTabId: String?,
                message: JSONObject,
                callbackId: String?,
                targetTabId: String?
            ) {
                if (extensionId == testExtId && message.optString("eventName") == "webRequest.onAuthRequired") {
                    val authReqId = message.optJSONObject("data")?.optString("authRequestId") ?: return
                    adapter.resolveAuthRequired(
                        sender = ExtensionSender(extensionId = testExtId, contextType = ExtensionContextType.SERVICE_WORKER),
                        authRequestId = authReqId,
                        response = JSONObject().put("cancel", true)
                    )
                }
            }

            override fun onResponseReceived(extensionId: String, callbackId: String, response: Any) {}
        }
        messageBus.registerListener(cancelListener)
        try {
            adapter.requestAuthCredentials(
                host = "proxy2.vpn.example",
                port = 443,
                isProxy = true,
                timeoutMs = 1_500L
            ) { resolution ->
                cancelRef.set(resolution)
                cancelLatch.countDown()
            }
            assertTrue(cancelLatch.await(2, TimeUnit.SECONDS))
            assertTrue(cancelRef.get()!!.handled)
            assertTrue(cancelRef.get()!!.cancel)
        } finally {
            messageBus.unregisterListener(cancelListener)
        }

        // 4. Timeout fallback when no listener responds
        val timeoutLatch = CountDownLatch(1)
        val timeoutRef = AtomicReference<AuthRequiredResolution?>(null)
        adapter.requestAuthCredentials(
            host = "timeout.vpn.example",
            port = 8080,
            isProxy = true,
            timeoutMs = 150L
        ) { resolution ->
            timeoutRef.set(resolution)
            timeoutLatch.countDown()
        }
        assertTrue("Expected timeout fallback", timeoutLatch.await(2, TimeUnit.SECONDS))
        assertFalse(timeoutRef.get()!!.handled)
        assertFalse(timeoutRef.get()!!.cancel)
    }

    @Test
    fun privacyAdapterPropagatesWebRtcIpHandlingPolicyAndResetsOnClear() {
        registerExtension(id = testExtId, permissions = listOf("privacy"))
        val privacyAdapter = ExtensionPrivacyAdapter(context, permissionManager, registry)
        val sender = ExtensionSender(extensionId = testExtId, contextType = ExtensionContextType.SERVICE_WORKER)

        val directObserved = mutableListOf<String>()
        val globalObserved = mutableListOf<String>()
        privacyAdapter.onWebRtcPolicyChanged = { directObserved.add(it) }
        val globalListener: (String) -> Unit = { globalObserved.add(it) }
        ExtensionPrivacyAdapter.addWebRtcPolicyListener(globalListener)

        try {
            assertEquals(ExtensionPrivacyAdapter.POLICY_DEFAULT, privacyAdapter.getWebRtcIpHandlingPolicy())

            privacyAdapter.setSetting(
                sender,
                "network.webRTCIPHandlingPolicy",
                JSONObject().put("value", ExtensionPrivacyAdapter.POLICY_DISABLE_NON_PROXIED_UDP)
            )
            assertEquals(
                ExtensionPrivacyAdapter.POLICY_DISABLE_NON_PROXIED_UDP,
                privacyAdapter.getWebRtcIpHandlingPolicy()
            )
            assertEquals(
                ExtensionPrivacyAdapter.POLICY_DISABLE_NON_PROXIED_UDP,
                ExtensionPrivacyAdapter.currentWebRtcIpHandlingPolicy
            )
            assertTrue(directObserved.contains(ExtensionPrivacyAdapter.POLICY_DISABLE_NON_PROXIED_UDP))
            assertTrue(globalObserved.contains(ExtensionPrivacyAdapter.POLICY_DISABLE_NON_PROXIED_UDP))

            privacyAdapter.clearSetting(sender, "network.webRTCIPHandlingPolicy", null)
            assertEquals(ExtensionPrivacyAdapter.POLICY_DEFAULT, privacyAdapter.getWebRtcIpHandlingPolicy())
            assertEquals(ExtensionPrivacyAdapter.POLICY_DEFAULT, ExtensionPrivacyAdapter.currentWebRtcIpHandlingPolicy)
            assertEquals(ExtensionPrivacyAdapter.POLICY_DEFAULT, globalObserved.last())
        } finally {
            ExtensionPrivacyAdapter.removeWebRtcPolicyListener(globalListener)
        }
    }

    @Test
    fun proxyAdapterTracksActiveStateForFixedServersAndPacScript() {
        registerExtension(id = testExtId, permissions = listOf("proxy"))
        val proxyAdapter = ExtensionProxyAdapter(context, permissionManager, registry, eventManager)
        val sender = ExtensionSender(extensionId = testExtId, contextType = ExtensionContextType.SERVICE_WORKER)

        assertFalse(proxyAdapter.isProxyActive())

        proxyAdapter.setSettings(
            sender,
            JSONObject().put(
                "value",
                JSONObject()
                    .put("mode", "fixed_servers")
                    .put(
                        "rules",
                        JSONObject().put(
                            "singleProxy",
                            JSONObject().put("scheme", "https").put("host", "us.vpn.example").put("port", 443)
                        )
                    )
            )
        )
        assertTrue(proxyAdapter.isProxyActive())

        proxyAdapter.setSettings(
            sender,
            JSONObject().put(
                "value",
                JSONObject()
                    .put("mode", "pac_script")
                    .put(
                        "pacScript",
                        JSONObject().put("data", "function FindProxyForURL(u,h){ return 'HTTPS eu.vpn.example:8443; DIRECT'; }")
                    )
            )
        )
        assertTrue(proxyAdapter.isProxyActive())

        proxyAdapter.clearSettings(sender, null)
        assertFalse(proxyAdapter.isProxyActive())
    }

    @Test
    fun rustDnrAcceleratorGuardsMemoryPressureBudgetAndFallsBackOnError() {
        val sampleRule = DnrRule(
            id = 1,
            priority = 1,
            action = DnrAction(type = "block"),
            condition = DnrCondition(urlFilter = "||ads.example.com^", resourceTypes = listOf("script"))
        )
        val snapshot = DnrRuleSnapshot(
            extensionId = testExtId,
            compiledRules = listOf(
                CompiledDnrRule(
                    rule = sampleRule,
                    source = DnrRuleSource.STATIC,
                    extensionId = testExtId,
                    isRustOffloadableBlock = true
                )
            ),
            generationId = 10L
        )

        // 1. Severe memory pressure -> never creates native engine, returns null (Kotlin fallback)
        val createCountUnderPressure = AtomicInteger(0)
        val pressuredAccelerator = ExtensionRustDnrAccelerator(
            isNativeBridgeLoaded = { true },
            createEngine = {
                createCountUnderPressure.incrementAndGet()
                101L
            },
            isUnderSevereMemoryPressure = { true }
        )
        pressuredAccelerator.rebuildAsync(listOf(snapshot), 10L)
        Thread.sleep(60)
        assertEquals(0, createCountUnderPressure.get())
        assertNull(pressuredAccelerator.checkOffloadedBlockCandidate(10L, "https://ads.example.com/a.js", "script", null, "GET"))
        pressuredAccelerator.teardown()

        // 2. Payload byte budget exceeded -> refuses native engine allocation and falls back to Kotlin
        val createCountOverBudget = AtomicInteger(0)
        val tinyBudgetAccelerator = ExtensionRustDnrAccelerator(
            isNativeBridgeLoaded = { true },
            createEngine = {
                createCountOverBudget.incrementAndGet()
                102L
            },
            isUnderSevereMemoryPressure = { false },
            maxOffloadedPayloadBytes = 4 // smaller than "||ads.example.com^$script"
        )
        tinyBudgetAccelerator.rebuildAsync(listOf(snapshot), 10L)
        Thread.sleep(100)
        assertEquals(0, createCountOverBudget.get())
        assertNull(tinyBudgetAccelerator.checkOffloadedBlockCandidate(10L, "https://ads.example.com/a.js", "script", null, "GET"))
        tinyBudgetAccelerator.teardown()

        // 3. Healthy off-thread build + checkRequest match / non-match / error fallback
        val readyLatch = CountDownLatch(1)
        val buildThreadName = AtomicReference<String?>(null)
        val throwOnCheck = AtomicBoolean(false)
        val destroyedHandles = mutableListOf<Long>()
        val callerThreadName = Thread.currentThread().name

        val healthyAccelerator = ExtensionRustDnrAccelerator(
            isNativeBridgeLoaded = { true },
            createEngine = { lists ->
                buildThreadName.set(Thread.currentThread().name)
                assertTrue(lists.isNotEmpty() && lists[0].contains("||ads.example.com^"))
                777L
            },
            checkRequest = { _, url, _, _, _ ->
                if (throwOnCheck.get()) throw RuntimeException("simulated JNI fault")
                if (url.contains("ads.example.com")) arrayOf("1") else null
            },
            destroyEngine = { h -> destroyedHandles.add(h) },
            isUnderSevereMemoryPressure = { false },
            onEngineReady = { readyLatch.countDown() }
        )

        healthyAccelerator.rebuildAsync(listOf(snapshot), 42L)
        assertTrue("Expected off-thread Rust DNR engine ready", readyLatch.await(3, TimeUnit.SECONDS))
        assertNotNull(buildThreadName.get())
        assertFalse(
            "Filter compilation must run off the caller thread",
            buildThreadName.get() == callerThreadName
        )
        assertTrue(healthyAccelerator.isReadyForGeneration(42L))
        assertEquals(
            true,
            healthyAccelerator.checkOffloadedBlockCandidate(42L, "https://ads.example.com/banner.js", "script", null, "GET")
        )
        assertEquals(
            false,
            healthyAccelerator.checkOffloadedBlockCandidate(42L, "https://clean.example.com/app.js", "script", null, "GET")
        )

        // Native check fault -> must return null (Kotlin fallback), NOT false
        throwOnCheck.set(true)
        assertNull(
            healthyAccelerator.checkOffloadedBlockCandidate(42L, "https://ads.example.com/banner.js", "script", null, "GET")
        )
        healthyAccelerator.teardown()
        assertTrue(destroyedHandles.contains(777L))
    }

    @Test
    fun v8WorkerBootstrapIncludesVpnAuthAndPersistentCacheAndIdbHooks() {
        val script = V8WorkerBootstrap.buildDefaultBootstrapScript(
            extensionId = testExtId,
            manifestJson = """{"manifest_version":3,"name":"Swift VPN"}""",
            messagesJson = """{"app_name":{"message":"Swift VPN"}}"""
        )
        assertTrue("Missing webRequest.onAuthRequired event", script.contains("onAuthRequired"))
        assertTrue("Missing webRequest.resolveAuthRequired host reply", script.contains("webRequest.resolveAuthRequired"))
        assertTrue("Missing SQLite Cache open bridge", script.contains("__callHost('caches.open'"))
        assertTrue("Missing SQLite Cache put bridge", script.contains("__callHost('caches.put'"))
        assertTrue("Missing SQLite Cache match bridge", script.contains("__callHost('caches.match'"))
        assertFalse("Legacy storage.local Cache hack should be removed", script.contains("__orion_cache_v1"))
        assertTrue("Missing SQLite IndexedDB open bridge", script.contains("__callHost('indexeddb.open'"))
        assertTrue("Missing SQLite IndexedDB put bridge", script.contains("__callHost('indexeddb.put'"))
        assertTrue("Missing SQLite IndexedDB cursor bridge", script.contains("__callHost('indexeddb.cursor'"))
        assertFalse("Legacy storage.local IndexedDB hack should be removed", script.contains("__orion_idb_v1"))
    }
}
