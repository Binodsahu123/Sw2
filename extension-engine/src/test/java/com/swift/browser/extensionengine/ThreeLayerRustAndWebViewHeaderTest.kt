package com.swift.browser.extensionengine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class ThreeLayerRustAndWebViewHeaderTest {

    private lateinit var context: Context
    private lateinit var registry: ExtensionRegistryImpl
    private lateinit var permissionAdapter: ExtensionPermissionAdapter

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        registry = ExtensionRegistryImpl()
        permissionAdapter = ExtensionPermissionAdapter(context).apply {
            setRegistry(registry)
        }
    }

    private fun registerExt(
        id: String,
        permissions: List<String> = listOf("declarativeNetRequest"),
        hostPermissions: List<String> = listOf("<all_urls>"),
        allowPrivate: Boolean = false
    ): ParsedExtension {
        val manifest = JSONObject().apply {
            put("manifest_version", 3)
            put("name", "Ext $id")
            put("version", "1.0.0")
            put("permissions", JSONArray(permissions))
            put("host_permissions", JSONArray(hostPermissions))
            put("background", JSONObject().put("service_worker", "bg.js"))
        }.toString()
        val parsed = ParsedExtension(
            id = id,
            name = "Ext $id",
            version = "1.0.0",
            description = "Test",
            manifestVersion = 3,
            permissions = permissions,
            hostPermissions = hostPermissions,
            backgroundScripts = listOf("bg.js"),
            isServiceWorker = true,
            manifestJson = manifest
        )
        registry.register(parsed, ExtensionState.INSTALLED_ENABLED)
        permissionAdapter.onExtensionRegistered(parsed)
        permissionAdapter.setAllowedInPrivate(id, allowPrivate)
        return parsed
    }

    private fun blockSnapshot(extId: String, vararg domains: String, gen: Long = 1L): DnrRuleSnapshot {
        val compiled = domains.mapIndexed { idx, domain ->
            val rule = DnrRule(
                id = idx + 1,
                priority = 1,
                action = DnrAction(type = "block"),
                condition = DnrCondition(urlFilter = "||$domain^", resourceTypes = listOf("script"))
            )
            CompiledDnrRule(
                rule = rule,
                source = DnrRuleSource.STATIC,
                extensionId = extId,
                isRustOffloadableBlock = ExtensionRustDnrAccelerator.toAbpBlockFilters(rule) != null
            )
        }
        return DnrRuleSnapshot(extensionId = extId, compiledRules = compiled, generationId = gen)
    }

    @Test
    fun rustDnrAcceleratorSerializesAndReusesCachedDatAcrossRestarts() {
        val cacheDir = File(context.cacheDir, "test_rust_dnr_dat_${System.nanoTime()}").apply { mkdirs() }
        try {
            val snapshot = blockSnapshot("dat_ext_one", "ads.example.com", "track.example.net", gen = 10L)
            val expectedDat = "FLATBUFFERS_DAT_V1".toByteArray()

            val coldCreateCalls = AtomicInteger(0)
            val coldDatCalls = AtomicInteger(0)
            val coldSerializeCalls = AtomicInteger(0)
            val coldLatch = CountDownLatch(1)

            val coldAccelerator = ExtensionRustDnrAccelerator(
                isNativeBridgeLoaded = { true },
                createEngine = { lists ->
                    coldCreateCalls.incrementAndGet()
                    assertTrue(lists.isNotEmpty() && lists[0].contains("||ads.example.com^"))
                    101L
                },
                checkRequest = { _, url, _, _, _ ->
                    if (url.contains("ads.example.com")) arrayOf("1") else null
                },
                destroyEngine = { },
                isUnderSevereMemoryPressure = { false },
                onEngineReady = { coldLatch.countDown() },
                createEngineFromDat = {
                    coldDatCalls.incrementAndGet()
                    0L
                },
                serializeEngine = { handle ->
                    assertEquals(101L, handle)
                    coldSerializeCalls.incrementAndGet()
                    expectedDat
                },
                datCacheDir = cacheDir
            )

            coldAccelerator.rebuildAsync(listOf(snapshot), 10L)
            assertTrue("Cold Rust DNR build timed out", coldLatch.await(3, TimeUnit.SECONDS))
            assertEquals(1, coldCreateCalls.get())
            assertEquals(1, coldSerializeCalls.get())
            assertEquals(0, coldDatCalls.get())

            val cachedFiles = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".dat") } ?: emptyArray()
            assertEquals(1, cachedFiles.size)
            assertArrayEquals(expectedDat, cachedFiles[0].readBytes())
            coldAccelerator.teardown()

            val warmCreateCalls = AtomicInteger(0)
            val warmDatCalls = AtomicInteger(0)
            val warmLatch = CountDownLatch(1)
            lateinit var loadedDatBytes: ByteArray

            val warmAccelerator = ExtensionRustDnrAccelerator(
                isNativeBridgeLoaded = { true },
                createEngine = {
                    warmCreateCalls.incrementAndGet()
                    999L
                },
                checkRequest = { handle, url, _, _, _ ->
                    assertEquals(202L, handle)
                    if (url.contains("track.example.net")) arrayOf("1") else null
                },
                destroyEngine = { },
                isUnderSevereMemoryPressure = { false },
                onEngineReady = { warmLatch.countDown() },
                createEngineFromDat = { bytes ->
                    loadedDatBytes = bytes
                    warmDatCalls.incrementAndGet()
                    202L
                },
                serializeEngine = { error("Warm .dat load should not re-serialize") },
                datCacheDir = cacheDir
            )

            warmAccelerator.rebuildAsync(listOf(snapshot), 10L)
            assertTrue("Warm .dat Rust DNR build timed out", warmLatch.await(3, TimeUnit.SECONDS))
            assertEquals("Expected zero plain-text compiles on .dat hit", 0, warmCreateCalls.get())
            assertEquals(1, warmDatCalls.get())
            assertArrayEquals(expectedDat, loadedDatBytes)
            assertEquals(
                true,
                warmAccelerator.checkOffloadedBlockCandidate(10L, "https://track.example.net/t.js", "script", null, "GET")
            )
            assertEquals(
                false,
                warmAccelerator.checkOffloadedBlockCandidate(10L, "https://safe.example.org/app.js", "script", null, "GET")
            )
            warmAccelerator.teardown()
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun rustDnrAcceleratorRecoversFromCorruptDatAndPrunesOldFiles() {
        val cacheDir = File(context.cacheDir, "test_rust_dnr_prune_${System.nanoTime()}").apply { mkdirs() }
        try {
            val createCalls = AtomicInteger(0)
            val datCalls = AtomicInteger(0)
            val readyCount = AtomicInteger(0)

            val snap1 = blockSnapshot("ext1", "one.example.com", gen = 1L)
            val snap2 = blockSnapshot("ext1", "two.example.com", gen = 2L)
            val snap3 = blockSnapshot("ext1", "three.example.com", gen = 3L)
            val snap4 = blockSnapshot("ext1", "four.example.com", gen = 4L)

            // Seed a stale corrupt file and build 4 distinct snapshots to exercise corruption deletion + max-3 pruning
            File(cacheDir, "dnr_preexisting_old.dat").writeBytes("OLD".toByteArray())
            Thread.sleep(15)

            var currentLatch = CountDownLatch(1)
            val accelerator = ExtensionRustDnrAccelerator(
                isNativeBridgeLoaded = { true },
                createEngine = {
                    createCalls.incrementAndGet().toLong()
                },
                checkRequest = { _, _, _, _, _ -> null },
                destroyEngine = { },
                isUnderSevereMemoryPressure = { false },
                onEngineReady = {
                    readyCount.incrementAndGet()
                    currentLatch.countDown()
                },
                createEngineFromDat = {
                    datCalls.incrementAndGet()
                    0L // Force fallback from any stale .dat
                },
                serializeEngine = { h -> "DAT_$h".toByteArray() },
                datCacheDir = cacheDir
            )

            for ((idx, snap) in listOf(snap1, snap2, snap3, snap4).withIndex()) {
                currentLatch = CountDownLatch(1)
                accelerator.rebuildAsync(listOf(snap), (idx + 1).toLong())
                assertTrue("Rebuild $idx timed out", currentLatch.await(3, TimeUnit.SECONDS))
                Thread.sleep(10)
            }

            assertEquals(4, createCalls.get())
            val remainingDat = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".dat") } ?: emptyArray()
            assertTrue("Expected old .dat files to be pruned to <= 3, saw ${remainingDat.size}", remainingDat.size <= 3)
            accelerator.teardown()
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun extensionDnrAdapterEnforcesRegexFilterEvenWhenCompiledPatternIsNull() {
        registerExt("regex_ext_abcdefghijklmnopabcdef")
        val ruleStore = ExtensionDnrRuleStore(context)
        val adapter = ExtensionDnrAdapter(permissionAdapter, registry, ruleStore)

        val rule = DnrRule(
            id = 44,
            priority = 5,
            action = DnrAction(type = "block"),
            condition = DnrCondition(regexFilter = "^https://ads\\.example\\.org/v[0-9]+/")
        )
        // Simulate manually constructed snapshot with compiledRegex = null
        val manualSnapshot = DnrRuleSnapshot(
            extensionId = "regex_ext_abcdefghijklmnopabcdef",
            compiledRules = listOf(
                CompiledDnrRule(
                    rule = rule,
                    source = DnrRuleSource.DYNAMIC,
                    extensionId = "regex_ext_abcdefghijklmnopabcdef",
                    compiledRegex = null,
                    isRustOffloadableBlock = false
                )
            )
        )

        val compiledRule = manualSnapshot.compiledRules.first()
        val matchMethod = ExtensionDnrAdapter::class.java.getDeclaredMethod(
            "matchesCompiledRule",
            CompiledDnrRule::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java
        ).apply { isAccessible = true }

        val shouldMatch = matchMethod.invoke(
            adapter,
            compiledRule,
            "https://ads.example.org/v2/banner.js",
            "ads.example.org",
            "script",
            "GET",
            null,
            null
        ) as Boolean
        val shouldNotMatch = matchMethod.invoke(
            adapter,
            compiledRule,
            "https://clean.example.org/main.js",
            "clean.example.org",
            "script",
            "GET",
            null,
            null
        ) as Boolean

        assertTrue(shouldMatch)
        assertFalse(shouldNotMatch)
    }

    @Test
    fun customHeaderSyncEnforcesPrivateIsolationPriorityPermissionsAndCleanup() {
        registerExt(
            id = "ext_normal_headers_aaaaaaaaaaaa",
            hostPermissions = listOf("https://api.example.com/*"),
            allowPrivate = false
        )
        registerExt(
            id = "ext_priv_headers_bbbbbbbbbbbbbb",
            hostPermissions = listOf("*://*/*"),
            allowPrivate = true
        )

        val appliedLog = linkedMapOf<String, List<DesiredWebViewCustomHeader>>()
        val clearedLog = linkedMapOf<String, Set<String>>()
        val sync = ExtensionWebViewCustomHeaderSync(
            isCustomHeadersSupported = { true },
            runOnUiThread = { it() },
            listProfileNames = { listOf("Default", "private_profile_s1") },
            applyProfileHeaders = { profileName, desired, prevNames ->
                clearedLog[profileName] = prevNames
                appliedLog[profileName] = desired
                desired.map { it.name }.toSet()
            }
        )

        val dnrAdapter = ExtensionDnrAdapter(permissionAdapter, registry, ExtensionDnrRuleStore(context)).apply {
            customHeaderSync = sync
        }

        // Extension 1 (normal only): priority 10 set X-Client, plus blocked host missing permission, plus unsupported path rule
        dnrAdapter.registerStaticRuleset(
            extensionId = "ext_normal_headers_aaaaaaaaaaaa",
            rulesetId = "rules",
            enabledByDefault = true,
            rules = listOf(
                DnrRule(
                    id = 1,
                    priority = 10,
                    action = DnrAction(
                        type = "modifyHeaders",
                        requestHeaders = listOf(
                            DnrHeader(header = "X-Client", operation = "set", value = "normal-1"),
                            DnrHeader(header = "X-Drop", operation = "remove")
                        )
                    ),
                    condition = DnrCondition(requestDomains = listOf("api.example.com"))
                ),
                DnrRule(
                    id = 2,
                    priority = 15,
                    action = DnrAction(
                        type = "modifyHeaders",
                        requestHeaders = listOf(DnrHeader(header = "X-Forbidden", operation = "set", value = "bad"))
                    ),
                    condition = DnrCondition(requestDomains = listOf("forbidden.example.org"))
                ),
                DnrRule(
                    id = 3,
                    priority = 15,
                    action = DnrAction(
                        type = "modifyHeaders",
                        requestHeaders = listOf(DnrHeader(header = "X-PathOnly", operation = "set", value = "secret"))
                    ),
                    condition = DnrCondition(urlFilter = "||api.example.com/v1/secret")
                )
            )
        )

        // Extension 2 (normal + private): priority 20 overrides X-Client for api.example.com and adds X-All globally
        dnrAdapter.registerStaticRuleset(
            extensionId = "ext_priv_headers_bbbbbbbbbbbbbb",
            rulesetId = "rules",
            enabledByDefault = true,
            rules = listOf(
                DnrRule(
                    id = 1,
                    priority = 20,
                    action = DnrAction(
                        type = "modifyHeaders",
                        requestHeaders = listOf(DnrHeader(header = "X-Client", operation = "set", value = "priv-hi"))
                    ),
                    condition = DnrCondition(urlFilter = "||api.example.com^")
                ),
                DnrRule(
                    id = 2,
                    priority = 5,
                    action = DnrAction(
                        type = "modifyHeaders",
                        requestHeaders = listOf(DnrHeader(header = "X-All", operation = "set", value = "enabled"))
                    ),
                    condition = DnrCondition()
                )
            )
        )

        val defaultHeaders = appliedLog["Default"].orEmpty()
        assertEquals("priv-hi", defaultHeaders.firstOrNull { it.name == "X-Client" }?.value)
        assertTrue(defaultHeaders.any { it.name == "X-Client" && it.originRules.contains("https://api.example.com") })
        assertTrue(defaultHeaders.any { it.name == "X-Client" && it.originRules.contains("https://*.api.example.com") })
        assertTrue(defaultHeaders.any { it.name == "X-All" && it.originRules == setOf("*") })
        assertFalse("Must skip remove ops", defaultHeaders.any { it.name == "X-Drop" })
        assertFalse("Must enforce host permissions", defaultHeaders.any { it.name == "X-Forbidden" })
        assertFalse("Must skip path-scoped rules", defaultHeaders.any { it.name == "X-PathOnly" })

        val privateHeaders = appliedLog["private_profile_s1"].orEmpty()
        assertEquals("priv-hi", privateHeaders.firstOrNull { it.name == "X-Client" }?.value)
        assertTrue(privateHeaders.any { it.name == "X-All" })

        // Deactivate private-allowed extension -> Default retains normal X-Client("normal-1"), Private clears everything!
        dnrAdapter.deactivateExtension("ext_priv_headers_bbbbbbbbbbbbbb")

        assertTrue(clearedLog["private_profile_s1"]?.contains("X-All") == true)
        assertTrue(appliedLog["private_profile_s1"].orEmpty().isEmpty())

        val defaultAfterDisable = appliedLog["Default"].orEmpty()
        assertEquals("normal-1", defaultAfterDisable.firstOrNull { it.name == "X-Client" }?.value)
        // Normal extension only held https://api.example.com/*, NOT http://api.example.com/*
        val normalOrigins = defaultAfterDisable.first { it.name == "X-Client" }.originRules
        assertTrue(normalOrigins.contains("https://api.example.com"))
        assertFalse(normalOrigins.contains("http://api.example.com"))
    }

    @Test
    fun customHeaderSyncExpandsOriginAnchorsWithoutOverMatching() {
        registerExt("origin_ext_cccccccccccccccccccc", hostPermissions = listOf("*://*/*"))
        val ruleStore = ExtensionDnrRuleStore(context)
        val captured = mutableListOf<DesiredWebViewCustomHeader>()
        val sync = ExtensionWebViewCustomHeaderSync(
            isCustomHeadersSupported = { true },
            runOnUiThread = { it() },
            listProfileNames = { listOf("Default") },
            applyProfileHeaders = { _, headers, _ ->
                captured.clear()
                captured.addAll(headers)
                headers.map { it.name }.toSet()
            }
        )
        val dnrAdapter = ExtensionDnrAdapter(permissionAdapter, registry, ruleStore).apply {
            customHeaderSync = sync
        }

        dnrAdapter.registerStaticRuleset(
            extensionId = "origin_ext_cccccccccccccccccccc",
            rulesetId = "rules",
            enabledByDefault = true,
            rules = listOf(
                DnrRule(
                    id = 1,
                    priority = 10,
                    action = DnrAction("modifyHeaders", requestHeaders = listOf(DnrHeader("X-Strict", "set", "1"))),
                    condition = DnrCondition(urlFilter = "|https://strict.example:8443/*")
                ),
                DnrRule(
                    id = 2,
                    priority = 10,
                    action = DnrAction("modifyHeaders", requestHeaders = listOf(DnrHeader("X-Regex", "set", "1"))),
                    condition = DnrCondition(regexFilter = "^https://regex\\.example/.*")
                )
            )
        )

        val strict = captured.firstOrNull { it.name == "X-Strict" }
        assertNotNull(strict)
        assertEquals(setOf("https://strict.example:8443"), strict!!.originRules)
        assertNull(captured.firstOrNull { it.name == "X-Regex" })
    }

    @Test
    fun threeLayerArchitectureContractsHoldAcrossEngineModules() {
        val ruleStore = ExtensionDnrRuleStore(context)
        val datDir = ruleStore.rustDatCacheDir()
        assertNotNull(datDir)
        assertTrue(datDir!!.exists())

        val dnrCap = ExtensionCapabilityMatrix.getCapability("declarativeNetRequest")
        assertNotNull(dnrCap)
        assertTrue(dnrCap!!.backend.contains("ExtensionRustDnrAccelerator"))
        assertTrue(dnrCap.backend.contains("ExtensionWebViewCustomHeaderSync"))
        assertTrue(dnrCap.note.contains("Profile.addCustomHeader"))
    }

    @Test
    fun staticRulesDisableEnableAndExpandedLimitsWorkAcrossLayers() {
        val extId = "static_toggle_ext_dddddddddddddddd"
        registerExt(extId, permissions = listOf("declarativeNetRequest", "contextMenus", "scripting", "storage"))
        val sender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)

        assertTrue(ExtensionDnrAdapter.MAX_STATIC_RULES_PER_EXTENSION >= 150_000)
        assertEquals(30_000, ExtensionDnrAdapter.GUARANTEED_MINIMUM_STATIC_RULES)

        val ruleStore = ExtensionDnrRuleStore(context)
        val dnrAdapter = ExtensionDnrAdapter(permissionAdapter, registry, ruleStore)
        dnrAdapter.registerStaticRuleset(
            extensionId = extId,
            rulesetId = "easylist",
            enabledByDefault = true,
            rules = listOf(
                DnrRule(id = 10, priority = 1, action = DnrAction("block"), condition = DnrCondition(urlFilter = "||ads1.example^")),
                DnrRule(id = 20, priority = 1, action = DnrAction("block"), condition = DnrCondition(urlFilter = "||ads2.example^"))
            )
        )
        assertNotNull(dnrAdapter.evaluateRequest("https://ads1.example/a.js", "script"))

        dnrAdapter.updateStaticRules(
            sender,
            JSONObject().put("rulesetId", "easylist").put("disableRuleIds", JSONArray().put(10))
        )
        val disabled = dnrAdapter.getDisabledRuleIds(sender, JSONObject().put("rulesetId", "easylist"))
        assertEquals(1, disabled.length())
        assertEquals(10, disabled.getInt(0))
        assertNull(dnrAdapter.evaluateRequest("https://ads1.example/a.js", "script"))
        assertNotNull(dnrAdapter.evaluateRequest("https://ads2.example/a.js", "script"))

        dnrAdapter.updateStaticRules(
            sender,
            JSONObject().put("rulesetId", "easylist").put("enableRuleIds", JSONArray().put(10))
        )
        assertEquals(0, dnrAdapter.getDisabledRuleIds(sender, JSONObject().put("rulesetId", "easylist")).length())
        assertNotNull(dnrAdapter.evaluateRequest("https://ads1.example/a.js", "script"))
    }

    @Test
    fun managedStorageScriptingActionAndTabRoutingFallbacksMatchChromium() {
        val extId = "chromium_parity_ext_eeeeeeeeeeeeee"
        val ext = registerExt(extId, permissions = listOf("storage", "scripting", "action", "declarativeNetRequest"))
        val sender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)

        val storageDb = ExtensionDatabase.getInstance(context)
        val storageManager = StorageManager(storageDb, registry = registry, context = context)
        val managedRes = kotlinx.coroutines.runBlocking {
            storageManager.get(
                ext.id,
                "managed",
                JSONObject().put("EnrollmentToken", "").put("Mode", "default")
            )
        }
        assertEquals("default", managedRes.optString("Mode"))

        val bus = MessageBus()
        val permManager = PermissionManager(context, permissionAdapter).apply { setRegistry(registry) }
        val eventManager = EventManager(bus, context)
        val swRegistry = ServiceWorkerRegistry(context, registry)
        val actionAdapter = ExtensionActionAdapter(permManager, registry, eventManager, context)
        val rgba = ByteArray(4 * 2 * 2) { 0xFF.toByte() }
        val iconRes = actionAdapter.setIcon(
            sender,
            JSONObject().put(
                "imageData",
                JSONObject().put("16", JSONObject()
                    .put("width", 2)
                    .put("height", 2)
                    .put("rgbaBase64", android.util.Base64.encodeToString(rgba, android.util.Base64.NO_WRAP)))
            ),
            context
        )
        assertEquals("success", iconRes.getString("status"))

        val backend = V8ServiceWorkerBackend(context = context, useIsolatedWorkerProcess = false).apply {
            setPermissionAdapter(permissionAdapter)
        }
        bus.registerListener(backend)
        assertFalse(bus.hasAnyTargetForTab("tab_missing_999"))
        assertFalse(bus.hasAnyRuntimeTarget(ext.id, sender))

        // action.setIcon path map ({ "16": "icons/icon16.png" }) and chrome-extension://<id>/... URLs
        val extDir = ExtensionDirectoryResolver.getExtensionDir(context, ext.id, ext.name)
        val iconFile = File(extDir, "icons/icon16.png")
        iconFile.parentFile?.mkdirs()
        iconFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        try {
            val mapRes = actionAdapter.setIcon(
                sender,
                JSONObject().put("path", JSONObject().put("16", "icons/icon16.png").put("32", "icons/icon32.png")),
                context
            )
            assertEquals("success", mapRes.getString("status"))
            val urlRes = actionAdapter.setIcon(
                sender,
                JSONObject().put("path", "chrome-extension://${ext.id}/icons/icon16.png"),
                context
            )
            assertEquals("success", urlRes.getString("status"))
            var traversalRejected = false
            try {
                actionAdapter.setIcon(sender, JSONObject().put("path", "../outside.png"), context)
            } catch (_: IllegalArgumentException) {
                traversalRejected = true
            }
            assertTrue(traversalRejected)
        } finally {
            extDir.deleteRecursively()
        }

        // SW runtime.sendMessage fails fast when no extension UI context is open
        val swRegistryLocal = ServiceWorkerRegistry(context, registry)
        val eventManagerLocal = EventManager(bus, context)
        val wakeControllerLocal = ServiceWorkerWakeController(
            serviceWorkerRegistry = swRegistryLocal,
            executionBackend = backend,
            extensionRegistry = registry,
            bootstrapScriptProvider = { "" },
            permissionAdapter = permissionAdapter,
            lifecyclePolicy = Mv3ServiceWorkerLifecycleCoordinator(swRegistryLocal)
        )
        val router = ExtensionMessageRouter(
            registry = registry,
            permissionManager = permManager,
            messageBus = bus,
            portManager = PortManager(bus),
            swRegistry = swRegistryLocal,
            swWakeController = wakeControllerLocal
        )
        val noRecvLatch = CountDownLatch(1)
        var noRecvErr: String? = null
        router.handleSendMessage(
            sender = sender,
            targetExtensionId = ext.id,
            payload = JSONObject().put("ping", true),
            callbackId = "cb_fast_fail_1",
            expectsResponse = true
        ) { _, err ->
            noRecvErr = err
            noRecvLatch.countDown()
        }
        assertTrue(noRecvLatch.await(1, TimeUnit.SECONDS))
        assertEquals("Could not establish connection. Receiving end does not exist.", noRecvErr)
    }
}
