package com.swift.browser.extensionengine

import android.content.Context
import android.net.Uri
import android.webkit.WebView
import java.io.File
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.swift.browser.tabengine.api.TabEngineApi
import com.swift.browser.tabengine.api.TabEngineProvider
import com.swift.browser.extensionengine.resources.ExtensionResourceResolver

class ExtensionEngineImpl(
    private val context: Context,
    initialDelegate: BrowserDelegate?
) : ExtensionEngine {

    val activeTabManager = ActiveTabManager(initialDelegate)

    var delegate: BrowserDelegate? = initialDelegate
        set(value) {
            field = value
            activeTabManager.delegate = value
            runCatching { v8Backend.updateBrowserDelegate(value) }
            runCatching { webViewServiceWorkerBackend.updateBrowserDelegate(value) }
        }

    private val ioExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        android.util.Log.e("ExtensionEngine", "Uncaught coroutine exception in ExtensionEngineImpl ioScope", throwable)
    }
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + ioExceptionHandler)
    // Extension installs/updates are serialized to prevent concurrent staging/registry/UI races.
    private val installMutex = Mutex()
    private val recentInstallOrEnableTimestamps = ConcurrentHashMap<String, Long>()
    private val quarantinedExtensions = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    var onExtensionQuarantined: ((extensionId: String, extensionName: String, reason: String) -> Unit)? = null

    private companion object {
        const val STARTUP_CRASH_WINDOW_MS = 60_000L
    }

    /** Single browser-core engine graph shared by extension adapters and browser UI. */
    val coreServices: BrowserCoreServices by lazy {
        BrowserCoreServices.get(context, ioScope)
    }

    val tabEngineApi: TabEngineApi by lazy { coreServices.tabs }

    val database = ExtensionDatabase.getInstance(context)
    val registry: ExtensionRegistry by lazy { ExtensionRegistryImpl(
        bookmarkEngine = coreServices.bookmarks,
        historyEngine = coreServices.history,
        tabEngine = coreServices.tabs
    ) }
    val parser = ManifestParser()
    val loader = ExtensionLoader(context, parser, database, registryProvider = { registry })
    val permissionAdapter = ExtensionPermissionAdapter(context)
    val permissionManager = PermissionManager(context, permissionAdapter)
    // Canonical extension storage is intentionally isolated from browser-global preferences.
    // Registry metadata and extension storage share the existing ExtensionDatabase, but the
    // capability boundary remains explicit so no second browser storage engine is introduced.
    val storageManager = StorageManager(database, context, registry, permissionAdapter = permissionAdapter)
    val storageBackend = ExtensionStorageBackend(storageManager)
    val messageBus = MessageBus()
    val eventManager = EventManager(messageBus, context)
    val dnrAdapter = ExtensionDnrAdapter(
        permissionAdapter = permissionAdapter,
        registry = registry,
        ruleStore = ExtensionDnrRuleStore(context)
    )
    val webRequestAdapter = ExtensionWebRequestAdapter(permissionAdapter, registry, eventManager, dnrAdapter)
    val popupManager = PopupManager()
        val scriptInjector = ScriptInjector()
    val cssInjector = CssInjector()
    val worldAwareScriptExecutor = WorldAwareScriptExecutor()
    val contentScriptManager = ContentScriptManager(
        context = context,
        permissionManager = permissionManager,
        scriptInjector = scriptInjector,
        cssInjector = cssInjector,
        extensionRegistry = registry,
        generationLookup = { id -> registry.getExtensionGeneration(id) }
    )
    val backgroundScriptManager = BackgroundScriptManager(context, scriptInjector, messageBus)
    val powerAdapter = ExtensionPowerAdapter(context, permissionManager, registry)

    val portManager = PortManager(messageBus)

    val tabsAdapter by lazy {
        ExtensionTabsAdapter(
            tabEngine = tabEngineApi,
            registry = registry,
            permissionManager = permissionManager,
            messageBus = messageBus,
            portManager = portManager,
            eventManager = eventManager
        )
    }

    val windowsAdapter by lazy {
        ExtensionWindowsAdapter(
            tabEngine = tabEngineApi,
            tabsAdapter = tabsAdapter,
            registry = registry,
            permissionManager = permissionManager
        )
    }

    val tabGroupsAdapter by lazy {
        ExtensionTabGroupsAdapter(
            tabEngine = tabEngineApi,
            registry = registry,
            permissionManager = permissionManager
        )
    }

    val sessionsAdapter by lazy {
        ExtensionSessionsAdapter(
            context = context,
            tabEngine = tabEngineApi,
            tabsAdapter = tabsAdapter,
            registry = registry,
            permissionManager = permissionManager
        )
    }
    val cookieAdapter by lazy {
        ExtensionCookieAdapter(
            context = context,
            permissionAdapter = permissionAdapter,
            registry = registry,
            eventManager = eventManager,
            tabEngine = tabEngineApi
        )
    }

    val bookmarksAdapter by lazy {
        ExtensionBookmarksAdapter(
            context = context,
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager,
            bookmarkApi = coreServices.bookmarks
        )
    }

    val historyAdapter by lazy {
        ExtensionHistoryAdapter(
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager,
            historyApi = coreServices.history
        )
    }

    val downloadsAdapter by lazy {
        ExtensionDownloadsAdapter(
            context = context,
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager,
            downloadEngine = coreServices.downloads
        )
    }

    val scriptingAdapter by lazy {
        ExtensionScriptingAdapter(
            permissionAdapter = permissionAdapter,
            registry = registry,
            contentScriptManager = contentScriptManager,
            scriptInjector = scriptInjector,
            cssInjector = cssInjector,
            worldAwareScriptExecutor = worldAwareScriptExecutor,
            permissionManager = permissionManager,
            tabUrlResolver = { rawId ->
                val uuid = TabIdMapper.getUuidFromString(rawId).ifBlank { rawId }
                tabEngineApi.getTab(uuid)?.url
            }
        )
    }

    val actionAdapter by lazy {
        ExtensionActionAdapter(
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager,
            context = context
        )
    }

    val contextMenusAdapter by lazy {
        ExtensionContextMenusAdapter(
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager
        )
    }

    val commandsAdapter by lazy {
        ExtensionCommandsAdapter(
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager
        )
    }

    val omniboxAdapter by lazy {
        ExtensionOmniboxAdapter(
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager
        )
    }

    val sidePanelAdapter by lazy {
        ExtensionSidePanelAdapter(
            permissionManager = permissionManager,
            registry = registry,
            context = context
        )
    }

    val managementAdapter by lazy {
        ExtensionManagementAdapter(
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager
        )
    }

    val topSitesAdapter by lazy {
        ExtensionTopSitesAdapter(
            permissionManager = permissionManager,
            registry = registry,
            historyEngine = coreServices.history
        )
    }

    val idleAdapter by lazy {
        ExtensionIdleAdapter(
            permissionManager = permissionManager,
            registry = registry
        )
    }

    private val ttsAdapterDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ExtensionTtsAdapter(
            permissionManager = permissionManager,
            registry = registry,
            applicationContext = context
        )
    }
    val ttsAdapter by ttsAdapterDelegate

    val searchAdapter by lazy {
        ExtensionSearchAdapter(
            permissionManager = permissionManager,
            registry = registry,
            context = context,
            searchEngine = coreServices.search
        )
    }

    val alarmsAdapter by lazy {
        ExtensionAlarmsAdapter(
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager
        ).also {
            it.serviceWorkerEventDispatcher = swEventDispatcher
        }
    }

    val systemAdapter by lazy {
        ExtensionSystemAdapter(
            permissionManager = permissionManager,
            registry = registry
        )
    }

    val notificationsAdapter by lazy {
        ExtensionNotificationsAdapter(
            context = context.applicationContext,
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager
        )
    }

    val webNavigationAdapter by lazy {
        ExtensionWebNavigationAdapter(
            permissionAdapter = permissionAdapter,
            registry = registry,
            eventManager = eventManager,
            tabEngine = tabEngineApi
        )
    }

    val privacyAdapter by lazy {
        ExtensionPrivacyAdapter(
            context = context,
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager,
            tabEngine = tabEngineApi
        )
    }

    val proxyAdapter by lazy {
        ExtensionProxyAdapter(
            context = context,
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager
        )
    }

    val fontSettingsAdapter by lazy {
        ExtensionFontSettingsAdapter(
            context = context,
            permissionManager = permissionManager,
            registry = registry,
            eventManager = eventManager
        )
    }

    val contentSettingsAdapter by lazy {
        ExtensionContentSettingsAdapter(
            context = context,
            permissionManager = permissionManager,
            registry = registry
        ).also { adapter ->
            adapter.onContentSettingsChanged = { _, _, _ ->
                val snapshot = synchronized(boundWebViews) { boundWebViews.keys.toList() }
                snapshot.forEach { wv ->
                    try {
                        wv.post {
                            val currentUrl = try { wv.url } catch (_: Throwable) { null }
                            if (!currentUrl.isNullOrBlank()) {
                                adapter.applySettingsToWebView(wv, currentUrl)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    val userScriptsAdapter by lazy {
        ExtensionUserScriptsAdapter(
            context = context,
            permissionManager = permissionManager,
            registry = registry,
            worldAwareScriptExecutor = worldAwareScriptExecutor
        )
    }

    val browsingDataAdapter by lazy {
        ExtensionBrowsingDataAdapter(
            context = context,
            permissionManager = permissionManager,
            registry = registry,
            history = coreServices.history,
            downloads = coreServices.downloads,
            tabEngine = tabEngineApi
        )
    }

    val offscreenAdapter by lazy {
        ExtensionOffscreenAdapter(
            context = context,
            permissionManager = permissionManager,
            registry = registry,
            bridgeProvider = { webView, extId ->
                createBridge(
                    webView = webView,
                    tabId = null,
                    isPrivate = false,
                    privateSessionId = null,
                    contextTypeOverride = ExtensionContextType.OFFSCREEN_DOCUMENT,
                    ownExtensionId = extId
                )
            },
            bootstrapProvider = { extId -> cachedBootstrapScript(extId) }
        )
    }

    val debuggerAdapter by lazy {
        com.swift.browser.extensionengine.chromedebugger.ChromeDebuggerAdapter(
            tabEngine = tabEngineApi,
            registry = registry,
            permissionManager = permissionManager,
            permissionAdapter = permissionAdapter,
            eventManager = eventManager
        )
    }

    val resourceResolver by lazy {
        ExtensionResourceResolver(context, registry, permissionManager)
    }
    val tabMessenger = TabMessenger(messageBus)
    val tabBridge = TabBridge(tabMessenger, activeTabManager, portManager)
    val domBridge = DomBridge()
    val postMessageBridge = PostMessageBridge()

    val v8Backend = V8ServiceWorkerBackend(context)
    val webViewServiceWorkerBackend = WebViewServiceWorkerBackend(context)
    val backendSelector = ServiceWorkerBackendSelector(context, v8Backend, webViewServiceWorkerBackend)
    // All MV3 extensions run uniformly on isolated :v8worker by default so heavy extensions
    // never block or crash the main UI process. WebViewServiceWorkerBackend is reserved strictly
    // as automatic fallback when Native V8 is unavailable (handled by ServiceWorkerWakeController).

    val swLifecycleEventStore = ServiceWorkerLifecycleEventStore(context)
    val swRegistry = ServiceWorkerRegistry(context, registry).also {
        it.setLifecycleEventStore(swLifecycleEventStore)
    }
    val mv3LifecyclePolicy = Mv3ServiceWorkerLifecycleCoordinator(swRegistry)
    val swWakeController = ServiceWorkerWakeController(
        serviceWorkerRegistry = swRegistry,
        executionBackend = v8Backend,
        extensionRegistry = registry,
        bootstrapScriptProvider = { extensionId -> cachedBootstrapScript(extensionId) },
        permissionAdapter = permissionAdapter,
        backendSelector = backendSelector,
        lifecyclePolicy = mv3LifecyclePolicy
    )
    val swShutdownController = ServiceWorkerShutdownController(
        serviceWorkerRegistry = swRegistry,
        messageBus = messageBus,
        portManager = portManager,
        executionBackend = v8Backend,
        v8Backend = v8Backend,
        extensionRegistry = registry,
        lifecyclePolicy = mv3LifecyclePolicy,
        webViewFallbackBackend = webViewServiceWorkerBackend
    )
    val swLifecycleManager = ServiceWorkerLifecycleManager(
        serviceWorkerRegistry = swRegistry,
        wakeController = swWakeController,
        shutdownController = swShutdownController,
        extensionRegistry = registry,
        permissionAdapter = permissionAdapter,
        eventManager = eventManager
    )
    val swEventDispatcher = ServiceWorkerEventDispatcher(swWakeController).also {
        mv3LifecyclePolicy.setRestartCallback { extensionId ->
            // Lifecycle policy owns backoff/scheduling; the wake controller remains the sole
            // execution entry point and replays the already-queued event(s).
            swWakeController.wakeAndExecute(extensionId, null)
        }
    }
    val messageRouter = ExtensionMessageRouter(
        registry = registry,
        permissionManager = permissionManager,
        messageBus = messageBus,
        portManager = portManager,
        swRegistry = swRegistry,
        swWakeController = swWakeController,
        mv2BackgroundManager = backgroundScriptManager
    )
    val serviceWorkerRuntime = ExtensionServiceWorkerRuntime(
        serviceWorkerRegistry = swRegistry,
        lifecycleManager = swLifecycleManager,
        wakeController = swWakeController,
        shutdownController = swShutdownController,
        eventDispatcher = swEventDispatcher
    )

    private val runtimeMap = mutableMapOf<String, ExtensionRuntime>()

    // Bootstrap generation can read locale files and create a large JavaScript
    // payload. Cache it so service-worker wakeups never rebuild it on Main.
    private val compiledBootstrapScripts = ConcurrentHashMap<String, String>()
    private val bootstrapManifestOverrides = ConcurrentHashMap<String, String>()

    private fun cachedBootstrapScript(extensionId: String): String {
        compiledBootstrapScripts[extensionId]?.let { return it }
        val compiled = compileBootstrapScriptUncached(extensionId)
        compiledBootstrapScripts[extensionId] = compiled
        return compiled
    }

    // WebViews that belong to the browser. Weak keys prevent the extension layer
    // from keeping destroyed tabs/WebViews alive. Registration is refreshed whenever
    // the enabled extension set changes.
    private val boundWebViews = java.util.Collections.synchronizedMap(WeakHashMap<WebView, Boolean>())

    private fun refreshBoundWebViews(newlyActiveExtensionId: String? = null) {
        val snapshot = synchronized(boundWebViews) { boundWebViews.toMap() }
        for ((webView, isPrivate) in snapshot) {
            try {
                contentScriptManager.refreshPersistentScriptsForWebView(webView, isPrivate)
                webView.post {
                    runCatching {
                        val currentUrl = webView.url
                        if (!currentUrl.isNullOrBlank()) {
                            if (ChromeWebStoreScript.isWebStoreUrl(currentUrl)) {
                                ChromeWebStoreScript.injectWebStoreBridge(webView, currentUrl)
                            } else if (newlyActiveExtensionId != null &&
                                (currentUrl.startsWith("http://") || currentUrl.startsWith("https://"))
                            ) {
                                injectContentScripts(
                                    webView = webView,
                                    url = currentUrl,
                                    runAt = "document_end",
                                    isPrivate = isPrivate
                                )
                                injectContentScripts(
                                    webView = webView,
                                    url = currentUrl,
                                    runAt = "document_idle",
                                    isPrivate = isPrivate
                                )
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                android.util.Log.w("ExtensionEngine", "Failed to refresh content scripts", e)
            }
        }
    }

    private val _hydrationDeferred = kotlinx.coroutines.CompletableDeferred<Unit>()
    val hydrationDeferred: kotlinx.coroutines.Deferred<Unit> get() = _hydrationDeferred

    suspend fun awaitHydrated(): Boolean {
        return try {
            _hydrationDeferred.await()
            true
        } catch (_: Throwable) {
            false
        }
    }

    init {
        // Establish canonical browser-engine singletons before any extension API adapter can run.
        // This is intentionally before lazy adapter creation and before the background load pass.
        coreServices.initializeCoreEngines()

        permissionManager.setRegistry(registry)
        permissionAdapter.setRegistry(registry)
        permissionAdapter.setEventManager(eventManager)
        eventManager.serviceWorkerEventDispatcher = swEventDispatcher
        alarmsAdapter.serviceWorkerEventDispatcher = swEventDispatcher
        ExtensionDirectoryResolver.configure(registry, permissionManager)
        contentScriptManager.userScriptsAdapter = userScriptsAdapter
        userScriptsAdapter.onRegistrationsChanged = {
            refreshBoundWebViews()
        }
        // Dynamic content-script registration/unregistration must refresh the
        // already-bound tab WebViews. Without this callback, new registrations
        // only became effective after a later WebView recreation/navigation.
        contentScriptManager.onContentScriptsChanged = {
            refreshBoundWebViews()
        }

        // Track storage changes and dispatch storage.onChanged event down through EventManager
        storageManager.changeListener = { extensionId, area, changes ->
            val data = org.json.JSONObject().apply {
                put("changes", changes)
                put("areaName", area)
            }
            eventManager.triggerEventForExtension(extensionId, "storage.onChanged", data)
        }

        // Initialize bootstrap provider for intercepting HTML page requests
        ExtensionDirectoryResolver.bootstrapProvider = { id ->
            cachedBootstrapScript(id)
        }

        // Initialize bridge provider inside the canonical MV2 background-page runtime.
        backgroundScriptManager.bootstrapScriptProvider = { id -> cachedBootstrapScript(id) }
        backgroundScriptManager.setRuntimeBridgeProvider { webView ->
            webView.tag = ExtensionContextType.BACKGROUND
            createBridge(webView)
        }
        backgroundScriptManager.setContextAwareRuntimeBridgeProvider { webView, contextType ->
            webView.tag = contextType
            createBridge(webView)
        }
        v8Backend.let { backend ->
            backend.setPermissionAdapter(permissionAdapter)
            backend.setWebRequestAdapter(webRequestAdapter)
            backend.setMessagingInfrastructure(
                messageBus = messageBus,
                portManager = portManager,
                serviceWorkerRegistry = swRegistry,
                wakeController = swWakeController,
                extensionRegistry = registry,
                eventManager = eventManager,
                messageRouter = messageRouter
            )
            backend.setRuntimeBridgeProvider { _ ->
                createBridge(null, contextTypeOverride = ExtensionContextType.SERVICE_WORKER)
            }
            backend.setContextAwareRuntimeBridgeProvider { _, contextType ->
                createBridge(null, contextTypeOverride = contextType)
            }
            backend.setExtensionBridgeProvider { _, extId, contextType ->
                createBridge(null, contextTypeOverride = contextType, ownExtensionId = extId)
            }
            backend.setNetworkPermissionChecker { extId, url, isPrivate ->
                val ext = registry.getExtension(extId) ?: return@setNetworkPermissionChecker false
                if (!registry.isExtensionEnabled(extId)) return@setNetworkPermissionChecker false
                if (isPrivate && !permissionManager.isAllowedInPrivate(extId)) return@setNetworkPermissionChecker false
                // Chrome/Kiwi MV3 parity: enabled extension Service Workers can always fetch http(s)
                // control-plane endpoints (e.g. VPN node lists, auth APIs, AdBlock filter updates)
                // even when those domains are not listed in host_permissions.
                url.startsWith("https://", ignoreCase = true) ||
                    url.startsWith("http://", ignoreCase = true) ||
                    permissionManager.hasHostPermission(extId, ext.hostPermissions, ext.permissions, url)
            }
            backend.setOnWorkerCrashListener { extensionId, reason ->
                handleServiceWorkerCrash(extensionId, reason)
            }
        }
        webViewServiceWorkerBackend.let { fallback ->
            fallback.setExtensionRegistry(registry)
            fallback.setRuntimeBridgeProvider { webViewObj ->
                createBridge(webViewObj as? WebView, contextTypeOverride = ExtensionContextType.SERVICE_WORKER)
            }
            fallback.setContextAwareRuntimeBridgeProvider { webViewObj, contextType ->
                createBridge(webViewObj as? WebView, contextTypeOverride = contextType)
            }
            fallback.setExtensionBridgeProvider { webViewObj, extId, contextType ->
                createBridge(webViewObj as? WebView, contextTypeOverride = contextType, ownExtensionId = extId)
            }
            fallback.setNetworkPermissionChecker { extId, url, isPrivate ->
                val ext = registry.getExtension(extId) ?: return@setNetworkPermissionChecker false
                if (!registry.isExtensionEnabled(extId)) return@setNetworkPermissionChecker false
                if (isPrivate && !permissionManager.isAllowedInPrivate(extId)) return@setNetworkPermissionChecker false
                url.startsWith("https://", ignoreCase = true) ||
                    url.startsWith("http://", ignoreCase = true) ||
                    permissionManager.hasHostPermission(extId, ext.hostPermissions, ext.permissions, url)
            }
            fallback.setOnWorkerCrashListener { extensionId, reason ->
                handleServiceWorkerCrash(extensionId, reason)
            }
        }

        // MV2 background WebView crashes are owned by BackgroundScriptManager. Never feed them
        // into the MV3 service-worker state machine.
        backgroundScriptManager.onBackgroundCrash = { extensionId, reason ->
            android.util.Log.w("ExtensionEngine", "MV2 background runtime crashed: $extensionId ($reason)")
        }
        swWakeController.setShutdownCancellation { id -> swShutdownController.cancelSuspension(id) }
        swWakeController.onTerminalStartupFailure = { extId, reason ->
            handleTerminalStartupFailure(extId, reason)
        }
        mv3LifecyclePolicy.onWorkerStarted = { extId, _ ->
            ExtensionInstallPolicy.clearStartupAttempt(context, extId)
            ExtensionInstallPolicy.clearWorkerCrashCount(context, extId)
        }
        portManager.setWorkerGenerationProvider { id -> swRegistry.getWorkerGeneration(id) }
        backgroundScriptManager.activePortProvider = { id -> portManager.hasActiveForExtension(id) }
        swShutdownController.startIdleMonitor()

        // Load installed active extensions asynchronously with a start delay to keep startup instantaneous
        ioScope.launch {
            try {
                // Initialize extension state immediately off the main thread so content-script
                // registrations are available before the first user navigation when possible.
                val dbList = database.extensionDao().getAllExtensions()
                loader.recoverPendingInstallTransactions(
                    dbList.associate { it.extensionId to it.version }
                )

                // Process database & manifest parsing off the main thread (on Dispatchers.IO)
                val preparedRuntimes = mutableListOf<Pair<ParsedExtension, ExtensionRuntime?>>()
                for (entity in dbList) {
                    try {
                        val canonicalDir = ExtensionDirectoryResolver.migrateLegacyInstallPath(
                            context, entity.extensionId, entity.installPath
                        )
                        val normalizedEntity = if (canonicalDir != null && canonicalDir.absolutePath != entity.installPath) {
                            val oldRoot = File(entity.installPath)
                            fun rebasePath(path: String): String {
                                if (path.isBlank()) return path
                                val file = File(path)
                                return try {
                                    val relative = file.relativeTo(oldRoot).path
                                    File(canonicalDir, relative).absolutePath
                                } catch (_: Exception) {
                                    File(canonicalDir, file.name).absolutePath
                                }
                            }
                            entity.copy(
                                installPath = canonicalDir.absolutePath,
                                manifestPath = rebasePath(entity.manifestPath),
                                iconPath = rebasePath(entity.iconPath),
                                popupPath = rebasePath(entity.popupPath),
                                backgroundPath = rebasePath(entity.backgroundPath)
                            ).also { database.extensionDao().insertExtension(it) }
                        } else entity
                        val loadedParsed = loader.loadFromDatabase(normalizedEntity)
                        // Only quarantine on boot if an unfinished INSTALLING boundary is backed by
                        // repeated confirmed :v8worker crashes. A single interrupted install or OS kill
                        // simply clears the stale marker without falsely disabling the extension.
                        val pendingStage = ExtensionInstallPolicy.getPendingStartupStage(context, loadedParsed.id)
                        val parsed = if (loadedParsed.isEnabled && ExtensionInstallPolicy.shouldQuarantineOnBoot(context, loadedParsed.id)) {
                            val crashCount = ExtensionInstallPolicy.getWorkerCrashCount(context, loadedParsed.id)
                            val quarantineReason = "Extension crashed repeatedly during startup ($crashCount :v8worker crashes)"
                            ExtensionInstallPolicy.clearStartupAttempt(context, loadedParsed.id)
                            ExtensionInstallPolicy.recordQuarantineReason(context, loadedParsed.id, quarantineReason)
                            quarantinedExtensions.add(loadedParsed.id)
                            database.extensionDao().updateEnabledState(loadedParsed.id, false)
                            android.util.Log.w(
                                "ExtensionEngine",
                                "BOOT_QUARANTINE: Disabling ${loadedParsed.id} after $crashCount repeated :v8worker crashes"
                            )
                            loadedParsed.copy(isEnabled = false)
                        } else {
                            if (pendingStage == "INSTALLING") {
                                ExtensionInstallPolicy.clearStartupAttempt(context, loadedParsed.id)
                                android.util.Log.i(
                                    "ExtensionEngine",
                                    "BOOT_RECOVERY: Clearing stale INSTALLING marker for ${loadedParsed.id} (insufficient :v8worker crash count for quarantine)"
                                )
                            }
                            loadedParsed
                        }
                        ExtensionInstallPolicy.clearCorrupted(context, parsed.id)
                        runCatching {
                            ExtensionDirectoryResolver.syncKiwiProfileLayout(
                                context = context,
                                id = parsed.id,
                                version = parsed.version,
                                canonicalDir = File(parsed.installPath),
                                parsed = parsed
                            )
                        }
                        var runtime: ExtensionRuntime? = null
                        if (parsed.isEnabled) {
                            // The registry is populated on the Main activation pass,
                            // but bootstrap generation happens here on IO. Preserve
                            // the parsed manifest so the generated runtime does not
                            // see an empty fallback manifest during process startup.
                            bootstrapManifestOverrides[parsed.id] = parsed.manifestJson
                            if (!parsed.isServiceWorker && parsed.manifestVersion == 2) {
                                runtime = ExtensionRuntime(
                                    parsed, context, backgroundScriptManager,
                                    contentScriptManager, popupManager, cachedBootstrapScript(parsed.id)
                                )
                            }
                        }
                        preparedRuntimes.add(Pair(parsed, runtime))
                    } catch (e: Exception) {
                        ExtensionInstallPolicy.markCorrupted(
                            context,
                            entity.extensionId,
                            e.message ?: e.javaClass.simpleName
                        )
                        e.printStackTrace()
                    }
                }

                // Register and start active extensions on Main thread cleanly
                withContext(Dispatchers.Main) {
                    for (pair in preparedRuntimes) {
                        val parsed = pair.first
                        val runtime = pair.second
                        try {
                            val desiredState = if (parsed.isEnabled) {
                                ExtensionState.INSTALLED_ENABLED
                            } else {
                                ExtensionState.INSTALLED_DISABLED
                            }
                            registry.register(parsed, desiredState)
                            com.swift.browser.extensionengine.nativecore.NativeExtensionCoreBridge.registerExtensionLifecycle(
                                extensionId = parsed.id,
                                manifestVersion = parsed.manifestVersion,
                                hasServiceWorker = parsed.isServiceWorker,
                                enabled = parsed.isEnabled
                            )
                            permissionAdapter.onExtensionRegistered(parsed)
                                                        if (parsed.isEnabled && parsed.contentScripts.isNotEmpty()) {
                                contentScriptManager.registerManifestScripts(parsed)
                            }
                            if (parsed.isEnabled) {
                                contentScriptManager.restorePersistedDynamicContentScripts(parsed.id)
                            }
                            if (!parsed.isServiceWorker && parsed.manifestVersion == 2) {
                                if (runtime != null) {
                                    runtimeMap[parsed.id] = runtime
                                    runtime.start()
                                    eventManager.triggerEventForExtension(
                                        parsed.id,
                                        "runtime.onStartup",
                                        org.json.JSONObject()
                                    )
                                }
                            }
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                    // The registry must be fully hydrated before static DNR indexing begins;
                    // otherwise a generation guard cannot distinguish a not-yet-registered extension
                    // from a stale update. Index one extension at a time to bound heap pressure.
                    val dnrCandidates = preparedRuntimes.map { it.first }
                        .filter { it.isEnabled && it.declarativeNetRequest.rulesets.isNotEmpty() }
                    ioScope.launch(Dispatchers.IO) {
                        for (parsed in dnrCandidates) {
                            try {
                                val extDir = ExtensionDirectoryResolver.getCanonicalExtensionDir(context, parsed.id)
                                dnrAdapter.loadStaticRulesets(
                                    parsed.id,
                                    parsed.declarativeNetRequest.rulesets,
                                    extDir,
                                    expectedRegistryGeneration = registry.getExtensionGeneration(parsed.id)
                                )
                            } catch (e: Throwable) {
                                android.util.Log.e("ExtensionEngine", "Deferred startup DNR indexing failed for ${parsed.id}; extension remains installed", e)
                            }
                        }
                    }
                    // The registry was initially populated asynchronously. Any WebView
                    // created during that window may have been configured before extensions
                    // were registered, so refresh native content-script handlers now.
                    refreshBoundWebViews()
                    // Register MV3 workers as dormant metadata only. Do not wake every worker
                    // on browser startup; actual extension events wake the specific worker lazily.
                    swLifecycleManager.onProcessRestart()
                    runCatching {
                        proxyAdapter.clearStaleProxyOverrideIfOwnerDisabled()
                    }
                    _hydrationDeferred.complete(Unit)
                }
            } catch (e: Throwable) {
                android.util.Log.e("ExtensionEngine", "Extension startup hydration failed", e)
                if (!_hydrationDeferred.isCompleted) {
                    _hydrationDeferred.complete(Unit)
                }
            }
        }
    }

    /**
     * Binds a WebView with the extension bridge, allowing injection of API support.
     */
    fun setupWebView(webView: WebView, tabId: String? = null, isPrivate: Boolean = false, privateSessionId: String? = null) {
        val action = {
            try {
                webView.settings.javaScriptEnabled = true
                webView.settings.domStorageEnabled = true

                val previousBridge = webView.tag as? RuntimeBridge
                val bridge = createBridge(webView, tabId, isPrivate, privateSessionId)
                if (previousBridge != null && previousBridge !== bridge) {
                    runCatching { previousBridge.dispose() }
                }
                bridge.updateCurrentUrl(webView.url)
                webView.tag = bridge
                val hasWebMessageTransport =
                    com.swift.browser.extensionengine.security.ExtensionWebMessageBridge.isWebMessageListenerSupported()
                if (tabId == null || !hasWebMessageTransport) {
                    // Extension surfaces (popup/options/sidepanel/background) and legacy Android 7.0
                    // WebViews without WEB_MESSAGE_LISTENER retain SwiftExtensionBridge.
                    // Modern browser tabs use origin-checked WebMessageListener (Tier 1 or Tier 2).
                    webView.addJavascriptInterface(bridge, "SwiftExtensionBridge")
                } else {
                    webView.removeJavascriptInterface("SwiftExtensionBridge")
                }
                val storeBridge = ChromeWebStoreBridge(context, ExtensionEngineApi.getInstance(context), webView)
                webView.addJavascriptInterface(storeBridge, "SwiftWebStoreBridge")
                synchronized(boundWebViews) { boundWebViews[webView] = isPrivate }
                // Register BEFORE the next navigation. WebViewCompat document-start/event
                // scripts only affect frames that begin loading after registration.
                contentScriptManager.attachRendererProcessGuard(webView)
                contentScriptManager.registerPersistentScriptsForWebView(webView, isPrivate)
            } catch (e: java.lang.Exception) {
                e.printStackTrace()
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            action()
        } else {
            webView.post(action)
        }
    }

    /**
     * Injects matching scripts on page reload / transition completion.
     */
    fun injectContentScripts(
        webView: WebView,
        url: String,
        runAt: String? = null,
        isPrivate: Boolean = false,
        privateSessionId: String? = null
    ) {
        if (url.startsWith("swift://") || url == "about:blank" || url.startsWith("file://")) return

        val resolvedPrivate = if (isPrivate) {
            true
        } else {
            try {
                val method = webView.javaClass.getMethod("isPrivate")
                method.invoke(webView) as? Boolean ?: false
            } catch (e: Exception) {
                try {
                    val field = webView.javaClass.getField("isPrivate")
                    field.get(webView) as? Boolean ?: false
                } catch (ex: Exception) {
                    false
                }
            }
        }

        val resolvedSessionId = privateSessionId ?: try {
            val method = webView.javaClass.getMethod("getPrivateSessionId")
            method.invoke(webView) as? String
        } catch (e: Exception) {
            try {
                val field = webView.javaClass.getField("privateSessionId")
                field.get(webView) as? String
            } catch (ex: Exception) {
                null
            }
        }

        val evaluator = object : ScriptEvaluator {
            override fun evaluateJavascript(code: String, callback: ((String?) -> Unit)?) {
                webView.evaluateJavascript(code) { res -> callback?.invoke(res) }
            }
            override fun post(action: () -> Unit) {
                webView.post(action)
            }
        }

        webView.post {
            try {
                (webView.tag as? RuntimeBridge)?.updateCurrentUrl(url)
                if (ChromeWebStoreScript.isWebStoreUrl(url)) {
                    ChromeWebStoreScript.injectWebStoreBridge(webView, url)
                }

                // Content-script eligibility is owned by the registry, not runtimeMap.
                // MV3 extensions intentionally have no ExtensionRuntime entry because
                // their lifecycle is managed by ServiceWorkerLifecycleManager. Filtering
                // through runtimeMap made every MV3 content script disappear.
                val enabledList = registry.getAllActiveExtensions()
                    .filter { registry.isExtensionEnabled(it.id) }

                // ContentScriptManager handles evaluating and choosing content scripts matching the specified phase
                contentScriptManager.matchAndInject(
                    evaluator = evaluator,
                    url = url,
                    parsedExtensions = enabledList,
                    runAtFilter = runAt ?: "document_idle",
                    bootstrapScriptProvider = { extId -> cachedBootstrapScript(extId) },
                    isPrivate = resolvedPrivate,
                    privateSessionId = resolvedSessionId,
                    webViewHashOverride = webView.hashCode()
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    override suspend fun installExtension(uri: Uri, expectedExtensionId: String?): ParsedExtension = installMutex.withLock {
        // Read the persisted record BEFORE touching the live package directory. This remains
        // authoritative even if the in-memory registry has not finished hydrating after process start.
        val knownPrevious = expectedExtensionId?.let { database.extensionDao().getExtensionById(it) }
        val parsed = loader.loadAndInstallFromZip(
            uri = uri,
            expectedExtensionId = expectedExtensionId,
            expectedExistingVersion = knownPrevious?.version
        )
        val previousEntity = database.extensionDao().getExtensionById(parsed.id)
        val wasEnabled = previousEntity?.enabledState ?: knownPrevious?.enabledState ?: true
        val effectiveParsed = parsed.copy(isEnabled = wasEnabled)

        // Stop/rebind every per-extension runtime before exposing the new package. This is
        // especially important for MV2 updates where the previous WebView background runtime
        // can otherwise remain alive after runtimeMap is replaced.
        runtimeMap.remove(parsed.id)?.let { oldRuntime ->
            runCatching { oldRuntime.stop() }
        }
        runCatching { backgroundScriptManager.stopBackgroundWorker(parsed.id) }
        contentScriptManager.unregisterContentScripts(parsed.id, null)

        compiledBootstrapScripts.remove(parsed.id)
        bootstrapManifestOverrides[parsed.id] = effectiveParsed.manifestJson
        registry.register(
            effectiveParsed,
            if (wasEnabled) ExtensionState.INSTALLED_ENABLED else ExtensionState.INSTALLED_DISABLED
        )
        com.swift.browser.extensionengine.nativecore.NativeExtensionCoreBridge.registerExtensionLifecycle(
            extensionId = effectiveParsed.id,
            manifestVersion = effectiveParsed.manifestVersion,
            hasServiceWorker = effectiveParsed.isServiceWorker,
            enabled = effectiveParsed.isEnabled
        )
        permissionAdapter.onExtensionRegistered(effectiveParsed)
        if (effectiveParsed.isEnabled && effectiveParsed.contentScripts.isNotEmpty()) {
            contentScriptManager.registerManifestScripts(effectiveParsed)
        }
        if (effectiveParsed.isEnabled) {
            contentScriptManager.restorePersistedDynamicContentScripts(effectiveParsed.id)
        }

        // Persist only after the package has been committed and the canonical registry has the
        // same version/state. Loader no longer writes a second DB copy.
        database.extensionDao().insertExtension(ExtensionEntity(
            extensionId = effectiveParsed.id,
            name = effectiveParsed.name,
            shortName = effectiveParsed.shortName,
            version = effectiveParsed.version,
            description = effectiveParsed.description,
            iconPath = effectiveParsed.iconPath,
            installPath = effectiveParsed.installPath,
            popupPath = effectiveParsed.popupPath,
            manifestPath = effectiveParsed.manifestPath,
            backgroundPath = effectiveParsed.backgroundPath,
            enabledState = wasEnabled,
            manifestJson = effectiveParsed.manifestJson,
            dateInstalled = previousEntity?.dateInstalled ?: System.currentTimeMillis()
        ))

        // Filesystem package + registry + Room now agree on this revision. Only now is it safe
        // to delete the old backup and transaction journal.
        val currentGen = swRegistry.getWorkerGeneration(effectiveParsed.id)
        android.util.Log.i("CRASH_BOUNDARY", "[CRASH_BOUNDARY] Stage: extension package commit | Status: START | Extension: ${effectiveParsed.id} | Generation: $currentGen | Version: ${effectiveParsed.version}")
        loader.finalizeCommittedInstall(effectiveParsed.id, effectiveParsed.version)
        android.util.Log.i("CRASH_BOUNDARY", "[CRASH_BOUNDARY] Stage: extension package commit | Status: SUCCESS | Extension: ${effectiveParsed.id} | Generation: $currentGen | Version: ${effectiveParsed.version}")

        val installReason = if (previousEntity == null) "install" else "update"
        if (installReason == "update") {
            // Chrome clears dynamic user-script registrations when an extension updates.
            // The updated extension's onInstalled handler can re-register them.
            runCatching { userScriptsAdapter.clearForExtension(effectiveParsed.id) }
        }

        if (effectiveParsed.isEnabled) {
            quarantinedExtensions.remove(effectiveParsed.id)
            v8Backend.clearQuarantine(effectiveParsed.id)
            mv3LifecyclePolicy.reset(effectiveParsed.id)
            ExtensionInstallPolicy.clearQuarantineReason(context, effectiveParsed.id)
            ExtensionInstallPolicy.clearWorkerCrashCount(context, effectiveParsed.id)
            recentInstallOrEnableTimestamps[effectiveParsed.id] = System.currentTimeMillis()
        } else {
            recentInstallOrEnableTimestamps.remove(effectiveParsed.id)
            ExtensionInstallPolicy.clearStartupAttempt(context, effectiveParsed.id)
        }

        // MV3 installation is committed first. Persist INSTALLING crash-boundary state BEFORE
        // waking the worker so a :v8worker death or process crash during install quarantines cleanly.
        if (effectiveParsed.isServiceWorker) {
            try {
                if (effectiveParsed.isEnabled) {
                    ExtensionInstallPolicy.markStartupAttempt(context, effectiveParsed.id, "INSTALLING")
                }
                swLifecycleManager.onExtensionInstalled(
                    effectiveParsed,
                    reason = installReason,
                    previousVersion = previousEntity?.version.orEmpty()
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.w("ExtensionEngine", "Failed to register MV3 worker for ${effectiveParsed.id}", e)
            }
        } else if (effectiveParsed.manifestVersion == 2) {
            // MV2 keeps its legacy WebView background runtime.
            val bootstrapScript = cachedBootstrapScript(effectiveParsed.id)
            val runtime = ExtensionRuntime(
                effectiveParsed, context, backgroundScriptManager,
                contentScriptManager, popupManager, bootstrapScript
            )
            runtimeMap[effectiveParsed.id] = runtime
            runtime.start()
            // A freshly installed MV2 event page is dormant until its first required event.
            // onInstalled is the bootstrap event itself, so explicitly wake once without a
            // pre-existing lazy listener, then let the page re-register its listeners normally.
            eventManager.triggerEventForExtension(
                effectiveParsed.id,
                "runtime.onInstalled",
                org.json.JSONObject().apply {
                    put("reason", installReason)
                    put("previousVersion", previousEntity?.version ?: "")
                },
                wakeWithoutListener = true
            )
        } else {
            // MV3 extension without background.service_worker (popup-only, DNR-only, or
            // content-script-only). No background worker needed; install is already committed.
            android.util.Log.i(
                "ExtensionEngine",
                "MV3 extension ${effectiveParsed.id} installed without background.service_worker"
            )
        }

        // Heavy static DNR indexing is deliberately outside the install-critical path.
        // The extension is visible/usable before this optimization work completes.
        if (effectiveParsed.isEnabled && effectiveParsed.declarativeNetRequest.rulesets.isNotEmpty()) {
            val extDir = ExtensionDirectoryResolver.getExtensionDir(context, effectiveParsed.id, effectiveParsed.name)
            ioScope.launch(Dispatchers.Default) {
                try {
                    dnrAdapter.loadStaticRulesets(
                        effectiveParsed.id,
                        effectiveParsed.declarativeNetRequest.rulesets,
                        extDir,
                        expectedRegistryGeneration = registry.getExtensionGeneration(effectiveParsed.id)
                    )
                } catch (e: Throwable) {
                    android.util.Log.e("ExtensionEngine", "Deferred DNR indexing failed for ${effectiveParsed.id}; extension remains installed", e)
                }
            }
        }

        // WebView refresh is asynchronous; it must not delay the install result.
        ioScope.launch(Dispatchers.Main.immediate) {
            try { refreshBoundWebViews(newlyActiveExtensionId = effectiveParsed.id) } catch (e: Exception) {
                android.util.Log.w("ExtensionEngine", "Deferred WebView refresh failed", e)
            }
        }
        android.util.Log.i("ExtensionInstallPerf", "INSTALL_CRITICAL_PATH_DONE id=${effectiveParsed.id} mv=${effectiveParsed.manifestVersion}")
        return@withLock effectiveParsed
    }

    override suspend fun uninstallExtension(id: String) {
        compiledBootstrapScripts.remove(id)
        bootstrapManifestOverrides.remove(id)
        withContext(Dispatchers.Main.immediate) {
            if (swRegistry.isRegistered(id)) {
                swLifecycleManager.onExtensionUninstalled(id)
            } else {
                runtimeMap.remove(id)?.stop()
                backgroundScriptManager.unregisterExtension(id)
            }
            ExtensionActionAdapter.cleanupExtensionState(id)
            ExtensionContextMenusAdapter.cleanupExtensionState(id)
            ExtensionCommandsAdapter.cleanupExtensionState(id)
            ExtensionOmniboxAdapter.cleanupExtensionState(id)
            ExtensionSidePanelAdapter.cleanupExtensionState(id)
            offscreenAdapter.cleanupExtension(id)
            com.swift.browser.developertoolsengine.DevToolsExtensionPanelRegistry.removePanelsForExtension(id)
            userScriptsAdapter.clearForExtension(id)
            powerAdapter.clearExtension(id)
            contentSettingsAdapter.removeExtensionRules(id)
            privacyAdapter.removeExtensionSettings(id)
            runCatching {
                proxyAdapter.clearSettingsIfOwnedBy(id, removeSavedConfig = true)
            }
            runCatching {
                com.swift.browser.extensionengine.nativecore.NativeExtensionCoreBridge.cleanupExtensionSubsystems(id)
            }
        }
        permissionAdapter.onExtensionUninstalled(id)
        swWakeController.cancelPendingForExtension(id)
        mv3LifecyclePolicy.reset(id)
        ExtensionInstallPolicy.clearStartupAttempt(context, id)
        ExtensionInstallPolicy.clearQuarantineReason(context, id)
        storageManager.clearOverflowBlobsForExtension(id)
        dnrAdapter.clearExtension(id)
        webRequestAdapter.subscriptionRegistry.removeAllForExtension(id)
        contentScriptManager.evictExtensionCache(id)
        contentScriptManager.registry.unregisterAllForExtension(id)
        contentScriptManager.registry.incrementGeneration()
        registry.unregister(id)
        com.swift.browser.extensionengine.nativecore.NativeExtensionCoreBridge.removeExtensionImmediately(id)
        database.extensionDao().deleteExtensionById(id)
        try {
            ExtensionDirectoryResolver.deleteExtensionDir(context, id)
        } catch (e: Throwable) {
            android.util.Log.w("ExtensionEngine", "Failed to delete extension package directory for $id", e)
        }
        refreshBoundWebViews()
    }

    override suspend fun toggleExtension(id: String, enabled: Boolean) {
        val parsed = registry.getExtension(id) ?: return
        val targetState = if (enabled) ExtensionState.INSTALLED_ENABLED else ExtensionState.INSTALLED_DISABLED

        // In-memory lifecycle is changed first so every adapter observes the same state.
        withContext(Dispatchers.Main.immediate) {
            try {
                if (registry.getExtensionState(id) != targetState) {
                    registry.transitionState(id, targetState)
                }
            } catch (t: Throwable) {
                android.util.Log.w("ExtensionEngine", "Unable to transition extension $id to $targetState", t)
            }
        }

        // Heavy content-script restoration / DNR snapshot rebuilding runs off the Main thread
        // so toggling large extensions like AdBlock MV3 never stalls the UI.
        withContext(Dispatchers.Default) {
            if (enabled) {
                quarantinedExtensions.remove(id)
                v8Backend.clearQuarantine(id)
                ExtensionInstallPolicy.clearQuarantineReason(context, id)
                recentInstallOrEnableTimestamps[id] = System.currentTimeMillis()
                if (parsed.contentScripts.isNotEmpty()) {
                    contentScriptManager.registerManifestScripts(parsed)
                }
                contentScriptManager.restorePersistedDynamicContentScripts(id)
                if (parsed.declarativeNetRequest.rulesets.isEmpty() ||
                    dnrAdapter.ruleStore.hasStaticRulesetsLoaded(id)
                ) {
                    dnrAdapter.reactivateExtension(id)
                }
            } else {
                recentInstallOrEnableTimestamps.remove(id)
                ExtensionInstallPolicy.clearStartupAttempt(context, id)
                swWakeController.cancelPendingForExtension(id)
                mv3LifecyclePolicy.reset(id)
                dnrAdapter.deactivateExtension(id)
                contentScriptManager.evictExtensionCache(id)
                contentScriptManager.registry.unregisterAllForExtension(id)
                contentScriptManager.registry.incrementGeneration()
                eventManager.removeActiveListeners(id)
                ExtensionActionAdapter.cleanupExtensionState(id)
                ExtensionContextMenusAdapter.cleanupExtensionState(id)
                ExtensionCommandsAdapter.cleanupExtensionState(id)
                ExtensionOmniboxAdapter.cleanupExtensionState(id)
                ExtensionSidePanelAdapter.cleanupExtensionState(id)
                offscreenAdapter.cleanupExtension(id)
                com.swift.browser.developertoolsengine.DevToolsExtensionPanelRegistry.removePanelsForExtension(id)
                powerAdapter.clearExtension(id)
                runCatching {
                    proxyAdapter.clearSettingsIfOwnedBy(id, removeSavedConfig = false)
                }
                com.swift.browser.extensionengine.nativecore.NativeExtensionCoreBridge.disableExtensionImmediately(id)
            }
        }

        if (enabled &&
            parsed.declarativeNetRequest.rulesets.isNotEmpty() &&
            !dnrAdapter.ruleStore.hasStaticRulesetsLoaded(id)
        ) {
            ioScope.launch(Dispatchers.Default) {
                try {
                    val extDir = ExtensionDirectoryResolver.getCanonicalExtensionDir(context, parsed.id)
                    dnrAdapter.loadStaticRulesets(
                        parsed.id,
                        parsed.declarativeNetRequest.rulesets,
                        extDir,
                        expectedRegistryGeneration = registry.getExtensionGeneration(parsed.id)
                    )
                } catch (t: Throwable) {
                    android.util.Log.w("ExtensionEngine", "Deferred static DNR activation failed for $id; dynamic/session rules remain available", t)
                    runCatching { dnrAdapter.reactivateExtension(id) }
                }
            }
        }

        withContext(Dispatchers.IO) {
            database.extensionDao().updateEnabledState(id, enabled)
        }

        withContext(Dispatchers.Main.immediate) {
            if (parsed.isServiceWorker) {
                if (enabled) {
                    ExtensionInstallPolicy.markStartupAttempt(context, parsed.id, "STARTING")
                    swLifecycleManager.onExtensionInstalled(parsed, reason = "enable", previousVersion = parsed.version)
                } else {
                    swLifecycleManager.onExtensionDisabled(id)
                }
            } else if (parsed.manifestVersion == 2) {
                if (enabled) {
                    val runtime = runtimeMap[id] ?: ExtensionRuntime(
                        parsed, context, backgroundScriptManager,
                        contentScriptManager, popupManager, cachedBootstrapScript(parsed.id)
                    ).also { runtimeMap[id] = it }
                    runtime.start()
                } else {
                    runtimeMap.remove(id)?.stop()
                    backgroundScriptManager.unregisterExtension(id)
                }
            }
            refreshBoundWebViews(newlyActiveExtensionId = if (enabled) id else null)
        }
    }

    override fun shutdown() {
        messageBus.clear()
        runtimeMap.values.forEach { runCatching { it.stop() } }
        runtimeMap.clear()
        if (ttsAdapterDelegate.isInitialized()) runCatching { ttsAdapter.shutdown() }
    }

    override fun setAllowedInPrivate(id: String, allowed: Boolean) {
        permissionManager.setAllowedInPrivate(id, allowed)
        runCatching { dnrAdapter.syncWebViewCustomHeaders() }
    }

    fun syncWebViewCustomHeaders(profileName: String? = null) {
        runCatching { dnrAdapter.syncWebViewCustomHeaders(targetProfileName = profileName) }
    }

    override fun isAllowedInPrivate(id: String): Boolean {
        return permissionManager.isAllowedInPrivate(id)
    }

    override fun setAllowedFileSchemeAccess(id: String, allowed: Boolean) {
        permissionManager.setAllowedFileSchemeAccess(id, allowed)
    }

    override fun isAllowedFileSchemeAccess(id: String): Boolean {
        return permissionManager.isAllowedFileSchemeAccess(id)
    }

    fun grantActiveTabAccess(extensionId: String, tabId: String, url: String?): Boolean {
        return permissionManager.grantActiveTabAccess(extensionId, tabId, url)
    }

    fun revokeActiveTabForTab(tabId: String, newUrl: String? = null) {
        permissionManager.revokeActiveTabForTab(tabId, newUrl)
    }

    fun applyContentSettingsToWebView(webView: WebView, url: String) {
        contentSettingsAdapter.applySettingsToWebView(webView, url)
    }

    fun isContentSettingAllowed(contentType: String, url: String): Boolean {
        return contentSettingsAdapter.isContentAllowed(contentType, url)
    }

    fun clearPrivateSession(privateSessionId: String? = null) {
        storageManager.clearPrivateStorage(privateSessionId)
    }

    fun createBridge(
        webView: WebView?,
        tabId: String? = null,
        isPrivate: Boolean = false,
        privateSessionId: String? = null,
        contextTypeOverride: ExtensionContextType? = null,
        ownExtensionId: String? = null,
        frameId: Int? = null,
        documentId: String? = null,
        registerOnMessageBus: Boolean = true
    ): RuntimeBridge {
        val bridge = RuntimeBridge(
            context = context,
            webView = webView,
            storageManager = storageManager,
            storageBackend = storageBackend,
            messageBus = messageBus,
            delegate = delegate,
            backgroundScriptManager = backgroundScriptManager,
            eventManager = eventManager,
            tabId = tabId,
            frameId = frameId,
            documentId = documentId,
            portManager = portManager,
            tabBridge = tabBridge,
            registry = registry,
            permissionManager = permissionManager,
            isPrivate = isPrivate,
            privateSessionId = privateSessionId,
            tabsAdapter = tabsAdapter,
            windowsAdapter = windowsAdapter,
            tabGroupsAdapter = tabGroupsAdapter,
            sessionsAdapter = sessionsAdapter,
            permissionsAdapter = permissionAdapter,
            cookieAdapter = cookieAdapter,
            bookmarksAdapter = bookmarksAdapter,
            historyAdapter = historyAdapter,
            downloadsAdapter = downloadsAdapter,
            dnrAdapter = dnrAdapter,
            webRequestAdapter = webRequestAdapter,
            scriptingAdapter = scriptingAdapter,
            actionAdapter = actionAdapter,
            contextMenusAdapter = contextMenusAdapter,
            commandsAdapter = commandsAdapter,
            omniboxAdapter = omniboxAdapter,
            sidePanelAdapter = sidePanelAdapter,
            managementAdapter = managementAdapter,
            topSitesAdapter = topSitesAdapter,
            idleAdapter = idleAdapter,
            ttsAdapter = ttsAdapter,
            searchAdapter = searchAdapter,
            alarmsAdapter = alarmsAdapter,
            systemAdapter = systemAdapter,
            notificationsAdapter = notificationsAdapter,
            coreServices = coreServices,
            webNavigationAdapter = webNavigationAdapter,
            browsingDataAdapter = browsingDataAdapter,
            privacyAdapter = privacyAdapter,
            contentSettingsAdapter = contentSettingsAdapter,
            offscreenAdapter = offscreenAdapter,
            userScriptsAdapter = userScriptsAdapter,
            powerAdapter = powerAdapter,
            debuggerAdapter = debuggerAdapter,
            serviceWorkerEventDispatcher = swEventDispatcher,
            messageRouter = messageRouter,
            contextTypeOverride = contextTypeOverride ?: (webView?.tag as? ExtensionContextType),
            forcedOwnExtensionId = ownExtensionId,
            serviceWorkerRegistry = swRegistry,
            serviceWorkerWakeController = swWakeController,
            proxyAdapter = proxyAdapter,
            fontSettingsAdapter = fontSettingsAdapter,
            registerOnMessageBus = registerOnMessageBus,
            onReloadRequested = { reloadedId ->
                val targetExt = registry.getExtension(reloadedId)
                if (targetExt != null && registry.isExtensionEnabled(reloadedId)) {
                    if (targetExt.isServiceWorker) {
                        val worker = swRegistry.getWorker(reloadedId)
                        if (worker != null && (worker.state.isRunningLike() || worker.state == ServiceWorkerState.STARTING || worker.state == ServiceWorkerState.WAKE)) {
                            swShutdownController.suspendWorker(reloadedId, notifyOnSuspend = false, force = true) {
                                swWakeController.wakeAndExecute(reloadedId, null)
                            }
                        } else {
                            swWakeController.wakeAndExecute(reloadedId, null)
                        }
                    } else {
                        ioScope.launch(Dispatchers.Main) {
                            runtimeMap[reloadedId]?.stop()
                            backgroundScriptManager.stopBackgroundWorker(reloadedId)
                            val runtime = ExtensionRuntime(
                                targetExt, context, backgroundScriptManager,
                                contentScriptManager, popupManager, cachedBootstrapScript(reloadedId)
                            )
                            runtimeMap[reloadedId] = runtime
                            runtime.start()
                        }
                    }
                }
            }
        )
        bridge.onWorkerCrash = { extId, reason ->
            val ext = registry.getExtension(extId)
            if (ext?.isServiceWorker == true || (ext?.manifestVersion ?: 0) >= 3) {
                handleServiceWorkerCrash(extId, reason)
            } else {
                backgroundScriptManager.onBackgroundCrash?.invoke(extId, reason)
            }
        }
        return bridge
    }

    internal fun isNativeV8ProcessCrashReason(reason: String): Boolean {
        return reason.contains("REMOTE_V8_PROCESS_DIED", ignoreCase = true) ||
            reason.contains("REMOTE_V8_PROCESS_DISCONNECTED", ignoreCase = true) ||
            reason.contains("REMOTE_V8_BINDING_DIED", ignoreCase = true) ||
            reason.contains("DeadObjectException", ignoreCase = true) ||
            reason.contains("Out of memory", ignoreCase = true) ||
            reason.contains("EXTENSION_V8_QUARANTINED", ignoreCase = true)
    }

    private fun recordLifecycleFailureEvent(
        extensionId: String,
        lineNumber: Int,
        code: String,
        message: String
    ) {
        val extName = registry.getExtension(extensionId)?.name ?: extensionId
        val enriched = ExtensionErrorCatalog.enrich(
            message = message,
            apiName = code,
            explicitStage = "V8_WORKER_LIFECYCLE",
            fallbackSourceFile = "ExtensionEngineImpl.kt",
            fallbackLineNumber = lineNumber
        )
        ExtensionDebuggerEngine.instance.recordEvent(
            ExtensionDiagnosticEvent(
                extensionId = extensionId,
                extensionName = extName,
                context = "SERVICE_WORKER",
                apiOrEventName = code,
                category = "SERVICE_WORKER",
                level = "ERROR",
                success = false,
                details = "stage=${enriched.stage} source=${enriched.sourceFile}:${enriched.lineNumber} $message",
                errorMessage = message,
                sourceFile = enriched.sourceFile,
                lineNumber = enriched.lineNumber,
                columnNumber = enriched.columnNumber,
                stage = enriched.stage,
                suggestedFix = enriched.suggestedFix
            )
        )
    }

    private fun handleTerminalStartupFailure(extensionId: String, reason: String) {
        ExtensionInstallPolicy.clearStartupAttempt(context, extensionId)
        val isNativeDeath = isNativeV8ProcessCrashReason(reason)
        if (!isNativeDeath) {
            // Kiwi / Chromium parity: a JS/bootstrap error or transient startup timeout in an MV3
            // Service Worker must NEVER permanently disable the extension in the UI. Static DNR
            // rules, content scripts, popup, and options remain active, and the worker can wake
            // cleanly on future events or user interaction.
            android.util.Log.w(
                "ExtensionEngine",
                "MV3 worker startup failed for $extensionId ($reason); keeping extension enabled (Kiwi/Chromium parity)"
            )
            recordLifecycleFailureEvent(
                extensionId = extensionId,
                lineNumber = 1451,
                code = "worker.startupNonFatalFailure",
                message = "Service Worker startup did not complete ($reason). Static DNR & content scripts remain active."
            )
            return
        }

        val persistedCrashCount = ExtensionInstallPolicy.recordWorkerCrash(context, extensionId)
        val shouldQuarantine = persistedCrashCount >= ExtensionInstallPolicy.BOOT_QUARANTINE_MIN_CRASH_COUNT ||
            reason.contains("EXTENSION_V8_QUARANTINED", ignoreCase = true)
        recordLifecycleFailureEvent(
            extensionId = extensionId,
            lineNumber = 1463,
            code = "worker.startupNativeCrash",
            message = "Isolated :v8worker native crash during startup (count=$persistedCrashCount, quarantine=$shouldQuarantine): $reason"
        )
        if (shouldQuarantine) {
            quarantineFailedMv3Extension(extensionId, reason, isStartupFailure = true)
        }
    }

    fun handleServiceWorkerCrash(extensionId: String, reason: String) {
        val worker = swRegistry.getWorker(extensionId) ?: return
        if (!worker.isMV3) return

        val wasStarting = worker.state == ServiceWorkerState.STARTING ||
            ExtensionInstallPolicy.isInStartupAttempt(context, extensionId)
        val generation = worker.workerGenerationId
        mv3LifecyclePolicy.handleRuntimeFailure(
            extensionId = extensionId,
            generation = generation,
            reason = reason
        )

        val now = System.currentTimeMillis()
        val recentStart = recentInstallOrEnableTimestamps[extensionId] ?: 0L
        val inStartupWindow = recentStart > 0L && (now - recentStart) <= STARTUP_CRASH_WINDOW_MS
        val isNativeProcessDeath = isNativeV8ProcessCrashReason(reason)
        if (!isNativeProcessDeath) {
            ExtensionInstallPolicy.clearStartupAttempt(context, extensionId)
            recordLifecycleFailureEvent(
                extensionId = extensionId,
                lineNumber = 1493,
                code = "worker.nonFatalFailure",
                message = "Worker non-fatal failure (kept enabled, attempt=${worker.crashCount}): $reason"
            )
            return
        }

        val persistedCrashCount = ExtensionInstallPolicy.recordWorkerCrash(context, extensionId)
        val shouldAutoQuarantine = persistedCrashCount >= ExtensionInstallPolicy.BOOT_QUARANTINE_MIN_CRASH_COUNT ||
            reason.contains("EXTENSION_V8_QUARANTINED", ignoreCase = true)

        recordLifecycleFailureEvent(
            extensionId = extensionId,
            lineNumber = 1506,
            code = "worker.nativeCrash",
            message = "Isolated :v8worker native failure (attempt=${worker.crashCount}, persisted=$persistedCrashCount, quarantine=$shouldAutoQuarantine): $reason"
        )

        if (shouldAutoQuarantine) {
            quarantineFailedMv3Extension(extensionId, reason, isStartupFailure = wasStarting || inStartupWindow)
        }
    }

    fun handleHttpAuthRequest(
        host: String,
        port: Int = 0,
        realm: String? = null,
        url: String = "",
        isProxy: Boolean? = null,
        tabId: String? = null,
        isPrivate: Boolean = false,
        onResult: (AuthRequiredResolution) -> Unit
    ) {
        val challenge = runCatching {
            proxyAdapter.resolveProxyChallenge(host, port)
        }.getOrElse {
            ProxyChallengeInfo(host = host, port = port, isProxy = isProxy ?: false)
        }
        val effectiveIsProxy = isProxy ?: challenge.isProxy
        val effectiveHost = challenge.host.ifBlank { host }
        val effectivePort = if (port > 0) port else challenge.port
        val numericTabId = if (!tabId.isNullOrBlank()) TabIdMapper.getIntId(tabId) else -1
        webRequestAdapter.requestAuthCredentials(
            host = effectiveHost,
            port = effectivePort,
            realm = realm,
            url = url,
            isProxy = effectiveIsProxy,
            tabId = numericTabId,
            isPrivate = isPrivate
        ) { resolution ->
            if (!resolution.handled && !challenge.fallbackUsername.isNullOrBlank()) {
                onResult(
                    AuthRequiredResolution(
                        username = challenge.fallbackUsername,
                        password = challenge.fallbackPassword.orEmpty(),
                        cancel = false,
                        handled = true
                    )
                )
            } else {
                onResult(resolution)
            }
        }
    }

    fun getWebRtcIpHandlingPolicy(): String = privacyAdapter.getWebRtcIpHandlingPolicy()

    private fun quarantineFailedMv3Extension(
        extensionId: String,
        reason: String,
        isStartupFailure: Boolean
    ) {
        val extName = registry.getExtension(extensionId)?.name ?: extensionId
        val crashReason = if (isStartupFailure) {
            "Extension failed during startup: $reason"
        } else {
            "Extension quarantined after repeated worker failures: $reason"
        }
        recordLifecycleFailureEvent(
            extensionId = extensionId,
            lineNumber = 1574,
            code = "worker.autoQuarantine",
            message = crashReason
        )
        ExtensionInstallPolicy.clearStartupAttempt(context, extensionId)
        if (quarantinedExtensions.add(extensionId)) {
            ExtensionInstallPolicy.recordQuarantineReason(context, extensionId, crashReason)
            android.util.Log.w("ExtensionEngine", "AUTO_QUARANTINE: Disabling crash-looping extension $extensionId ($extName): $crashReason")
            onExtensionQuarantined?.invoke(extensionId, extName, crashReason)
            ioScope.launch {
                runCatching { toggleExtension(extensionId, false) }
                    .onFailure { err ->
                        android.util.Log.w("ExtensionEngine", "Auto-quarantine toggleExtension(false) failed for $extensionId", err)
                    }
                withContext(Dispatchers.Main) {
                    runCatching {
                        val shortSummary = reason.lineSequence().firstOrNull()?.take(80)?.trim().orEmpty()
                        val msg = if (shortSummary.isNotBlank()) {
                            "Disabled $extName due to worker startup crash ($shortSummary)"
                        } else {
                            "Disabled $extName due to worker startup crash"
                        }
                        android.widget.Toast.makeText(
                            context,
                            msg,
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun loadExtensionMessagesJson(extensionId: String): String {
        val extensionDir = ExtensionDirectoryResolver.getExtensionDir(context, extensionId)
        val defaultLocale = registry.getExtension(extensionId)?.defaultLocale.orEmpty()
        return ExtensionLocaleResolver.loadMessagesJson(extensionDir, defaultLocale)
    }

    /** Public bootstrap entry point used by extension pages. It is cached so
     * page document-start callbacks cannot rebuild the payload on Main. */
    fun compileBootstrapScript(extensionId: String): String = cachedBootstrapScript(extensionId)

    private fun compileBootstrapScriptUncached(extensionId: String): String {
        val ext = registry.getExtension(extensionId)
        val messagesJsonSafe = loadExtensionMessagesJson(extensionId)
        val rawManifestJsonSafe = bootstrapManifestOverrides[extensionId]
            ?: ext?.manifestJson
            ?: "{}"
        val manifestJsonSafe = ExtensionLocaleResolver.resolveManifestJson(
            manifestJson = rawManifestJsonSafe,
            messagesJson = messagesJsonSafe
        )
        val quotedManifest = org.json.JSONObject.quote(manifestJsonSafe)
        val quotedMessages = org.json.JSONObject.quote(messagesJsonSafe)

        val domUtils = domBridge.compileDomUtilities()
        val postMessageUtils = PostMessageBridge().compilePostMessageScript()

        return """
            (function() {
                const extId = "$extensionId";

                // Inject DOM and PostMessage Utility Helpers
                $domUtils
                $postMessageUtils

                window._swiftManifests = window._swiftManifests || {};
                window._swiftManifests[extId] = $quotedManifest;

                window._swiftExtensionMessages = window._swiftExtensionMessages || {};
                try {
                    window._swiftExtensionMessages[extId] = JSON.parse($quotedMessages);
                } catch(e) {
                    window._swiftExtensionMessages[extId] = {};
                }

                // Bind diagnostic listeners for uncaught errors and promise rejections
                window.addEventListener("error", function(e) {
                    console.error("[UNCAUGHT_ERROR] " + e.message + " (at " + e.filename + ":" + e.lineno + ":" + e.colno + ")");
                });
                window.addEventListener("unhandledrejection", function(e) {
                    console.error("[UNHANDLED_REJECTION] " + (e.reason ? (e.reason.message || e.reason) : "Unknown Promise Rejection"));
                });

                window._extCallbacks = window._extCallbacks || {};
                window._extResponse = function(callbackId, error, result) {
                    const cb = window._extCallbacks[callbackId];
                    if (cb) {
                        delete window._extCallbacks[callbackId];
                        const errorObject = error
                            ? (typeof error === "object" ? error : { error: String(error) })
                            : null;
                        cb(errorObject, result);
                    }
                };

                // Same-world response & incoming message hook for AndroidX WebMessage transport.
                // RuntimeBridge replies through JavaScriptReplyProxy so isolated-world and
                // origin-bound WebMessage bridges receive responses and incoming messages directly.
                window._orionHandleApiResponse = function(message) {
                    try {
                        const data = typeof message === "string" ? JSON.parse(message) : message;
                        if (!data || !data.type) return false;
                        if (data.type === "api-response" && data.callbackId) {
                            const result = data.resultJson !== undefined
                                ? JSON.parse(String(data.resultJson))
                                : null;
                            window._extResponse(data.callbackId, data.error ? { error: String(data.error) } : null, result);
                            return true;
                        }
                        if (data.type === "ext-on-message" && typeof window._extOnMessage === "function") {
                            const parsedMsg = data.messageJson !== undefined
                                ? JSON.parse(String(data.messageJson))
                                : null;
                            const dispatchRes = window._extOnMessage(data.extensionId || extId, parsedMsg, data.sender || {}, data.callbackId || null);
                            if (dispatchRes === "NO_LISTENER" && data.callbackId) {
                                try {
                                    window._orionPostMessage("runtime.noReceiver", [data.callbackId], "norecv_" + Date.now(), data.extensionId || extId);
                                } catch (_) {}
                            }
                            return true;
                        }
                        if (data.type === "ext-port-connect" && typeof window._extPortConnect === "function") {
                            window._extPortConnect(data.channelId, data.portName || "", data.sender || {});
                            return true;
                        }
                        if (data.type === "ext-port-message" && typeof window._extPortMessage === "function") {
                            const parsedPortMsg = data.messageJson !== undefined
                                ? JSON.parse(String(data.messageJson))
                                : null;
                            window._extPortMessage(data.channelId, parsedPortMsg);
                            return true;
                        }
                        if (data.type === "ext-port-disconnect" && typeof window._extPortDisconnect === "function") {
                            window._extPortDisconnect(data.channelId);
                            return true;
                        }
                        return false;
                    } catch (_) {
                        return false;
                    }
                };

                function __orionBindWebMessageBridge(bridgeObj) {
                    if (!bridgeObj || bridgeObj.__orionOnMessageBound) return;
                    try {
                        bridgeObj.__orionOnMessageBound = true;
                        const prevHandler = bridgeObj.onmessage;
                        bridgeObj.onmessage = function(ev) {
                            const handled = window._orionHandleApiResponse(ev && ev.data !== undefined ? ev.data : ev);
                            if (!handled && typeof prevHandler === "function") {
                                try { prevHandler.call(bridgeObj, ev); } catch (_) {}
                            }
                        };
                    } catch (_) {}
                }

                // Bind available WebMessage bridge channels immediately for this extension
                try {
                    const initContentName = "__orionContentBridge_" + extId.replace(/[^A-Za-z0-9_]/g, "_");
                    if (window[initContentName]) __orionBindWebMessageBridge(window[initContentName]);
                    const initExecName = "__orionExtExecBridge_" + extId.replace(/[^A-Za-z0-9_]/g, "_");
                    if (window[initExecName]) __orionBindWebMessageBridge(window[initExecName]);
                    if (typeof __orionExtensionBridge !== 'undefined' && __orionExtensionBridge) {
                        __orionBindWebMessageBridge(__orionExtensionBridge);
                    }
                } catch (_) {}

                // Canonical extension transport for every surface (popup, side panel,
                // options, background, service worker, and content scripts).
                window._orionPostMessage = function(apiName, args, callbackId, targetExtId) {
                    const effectiveExtId = targetExtId || extId;
                    const payload = JSON.stringify({
                        api: apiName,
                        extensionId: effectiveExtId,
                        args: args || [],
                        callbackId: callbackId || ""
                    });
                    try {
                        const contentBridgeName = "__orionContentBridge_" + effectiveExtId.replace(/[^A-Za-z0-9_]/g, "_");
                        const contentBridge = window[contentBridgeName];
                        if (contentBridge && typeof contentBridge.postMessage === 'function') {
                            __orionBindWebMessageBridge(contentBridge);
                            contentBridge.postMessage(payload);
                            return true;
                        }
                    } catch (e) {
                        console.warn("[EXT_BRIDGE] Content WebMessage transport failed", e);
                    }
                    try {
                        const execBridgeName = "__orionExtExecBridge_" + effectiveExtId.replace(/[^A-Za-z0-9_]/g, "_");
                        const execBridge = window[execBridgeName];
                        if (execBridge && typeof execBridge.postMessage === 'function') {
                            __orionBindWebMessageBridge(execBridge);
                            execBridge.postMessage(payload);
                            return true;
                        }
                    } catch (e) {
                        console.warn("[EXT_BRIDGE] Execution-world transport failed", e);
                    }
                    try {
                        if (typeof __orionExtensionBridge !== 'undefined' &&
                            __orionExtensionBridge &&
                            typeof __orionExtensionBridge.postMessage === 'function') {
                            __orionBindWebMessageBridge(__orionExtensionBridge);
                            __orionExtensionBridge.postMessage(payload);
                            return true;
                        }
                    } catch (e) {
                        console.warn("[EXT_BRIDGE] Modern transport failed; trying legacy fallback", e);
                    }
                    try {
                        if (typeof SwiftExtensionBridge !== 'undefined' &&
                            SwiftExtensionBridge &&
                            typeof SwiftExtensionBridge.postMessage === 'function') {
                            SwiftExtensionBridge.postMessage(payload, callbackId || ("msg_" + Date.now()));
                            return true;
                        }
                    } catch (e) {
                        console.error("[EXT_BRIDGE] Legacy transport failed", e);
                    }
                    return false;
                };

                window._swiftExtensionEvents = window._swiftExtensionEvents || {};
                window._swiftDispatchEvent = function(extId, eventName, data) {
                    const extEvents = window._swiftExtensionEvents[extId]
                        || window._swiftExtensionEvents[String(extId || "").toLowerCase()]
                        || {};
                    const listeners = extEvents[eventName] || [];
                    const payload = data || {};
                    if (eventName === "runtime.onConnect" || eventName === "runtime.onConnectExternal" || eventName === "runtime.onUserScriptConnect") {
                        const channelId = payload.channelId || ("ch_" + Date.now());
                        const portName = payload.name || "";
                        const sender = (payload.sender && typeof payload.sender === "object")
                            ? payload.sender
                            : { id: extId, extensionId: extId };
                        if (typeof window._extPortConnect === "function") {
                            window._extPortConnect(channelId, portName, sender);
                            return;
                        }
                    }
                    if (eventName === "port.onMessage" || eventName === "runtime.portMessage") {
                        const channelId = payload.channelId || "";
                        const msg = payload.message !== undefined ? payload.message : payload;
                        if (channelId && typeof window._extPortMessage === "function") {
                            window._extPortMessage(channelId, msg);
                            return;
                        }
                    }
                    if (eventName === "port.onDisconnect" || eventName === "runtime.portDisconnect") {
                        const channelId = payload.channelId || "";
                        if (channelId && typeof window._extPortDisconnect === "function") {
                            window._extPortDisconnect(channelId);
                            return;
                        }
                    }
                    if (eventName === "runtime.onMessage" || eventName === "runtime.onMessageExternal" || eventName === "runtime.onUserScriptMessage") {
                        const msg = payload.message !== undefined ? payload.message : payload;
                        const sender = (payload.sender && typeof payload.sender === "object")
                            ? payload.sender
                            : { id: extId, extensionId: extId };
                        const cbId = payload.callbackId || payload.messageId || "";
                        if (typeof window._extOnMessage === "function") {
                            const dispatchRes = window._extOnMessage(extId, msg, sender, cbId);
                            if (dispatchRes === "NO_LISTENER" && cbId) {
                                try {
                                    window._orionPostMessage("runtime.noReceiver", [cbId], "norecv_" + Date.now(), extId);
                                } catch (_) {}
                            }
                            return;
                        }
                    }
                    if (eventName === "webRequest.onAuthRequired") {
                        const authReqId = payload.authRequestId || (payload.details && payload.details.requestId) || "";
                        const authDetails = payload.details || payload;
                        let authResolved = false;
                        const submitAuth = function(resp) {
                            if (authResolved || !authReqId || !resp || typeof resp !== "object") return;
                            if (!resp.authCredentials && resp.cancel !== true) return;
                            authResolved = true;
                            try {
                                window._orionPostMessage("webRequest.resolveAuthRequired", [{ authRequestId: authReqId, response: resp }], "auth_" + Date.now(), extId);
                            } catch (e) { console.error("resolveAuthRequired error:", e); }
                        };
                        listeners.slice().forEach(cb => {
                            try {
                                const r = cb(authDetails, function(asyncResp) { submitAuth(asyncResp); });
                                if (r && typeof r.then === "function") {
                                    Promise.resolve(r).then(pr => submitAuth(pr)).catch(() => {});
                                } else if (r && typeof r === "object") {
                                    submitAuth(r);
                                }
                            } catch (e) { console.error("webRequest.onAuthRequired listener error:", e); }
                        });
                        return;
                    }
                    let eventArgs = [];
                    if (eventName === "tabs.onUpdated") {
                        const intTabId = payload.tabId || 0;
                        const changeInfo = payload.changeInfo || {};
                        const tab = payload.tab || {};
                        eventArgs = [intTabId, changeInfo, tab];
                    } else if (eventName === "tabs.onActivated") {
                        eventArgs = [payload.activeInfo || payload];
                    } else if (eventName === "tabs.onCreated") {
                        eventArgs = [payload.tab || payload];
                    } else if (eventName === "tabs.onRemoved") {
                        const remTabId = payload.tabId !== undefined ? payload.tabId : payload;
                        const removeInfo = payload.removeInfo || {
                            windowId: payload.windowId !== undefined ? payload.windowId : 1,
                            isWindowClosing: !!payload.isWindowClosing
                        };
                        eventArgs = [remTabId, removeInfo];
                    } else if (eventName === "contextMenus.onClicked") {
                        eventArgs = [payload.info || payload, payload.tab || undefined];
                    } else if (eventName === "action.onClicked" || eventName === "browserAction.onClicked" || eventName === "pageAction.onClicked") {
                        eventArgs = [payload.tab || payload];
                    } else if (eventName === "notifications.onClicked") {
                        eventArgs = [payload.notificationId !== undefined ? payload.notificationId : payload];
                    } else if (eventName === "notifications.onClosed") {
                        eventArgs = [payload.notificationId !== undefined ? payload.notificationId : payload, !!payload.byUser];
                    } else if (eventName === "notifications.onButtonClicked") {
                        eventArgs = [payload.notificationId !== undefined ? payload.notificationId : payload, payload.buttonIndex || 0];
                    } else if (eventName === "idle.onStateChanged") {
                        eventArgs = [payload.newState || payload.state || payload];
                    } else if (eventName === "windows.onFocusChanged") {
                        eventArgs = [payload.windowId !== undefined ? payload.windowId : payload];
                    } else if (eventName === "storage.onChanged") {
                        const changes = payload.changes || {};
                        const areaName = payload.areaName || "local";
                        eventArgs = [changes, areaName];
                    } else if (eventName === "storage.local.onChanged" || eventName === "storage.sync.onChanged" || eventName === "storage.session.onChanged" || eventName === "storage.managed.onChanged") {
                        eventArgs = [payload.changes || payload];
                    } else if (eventName === "windows.onCreated") {
                        eventArgs = [payload.window || payload];
                    } else if (eventName === "windows.onRemoved") {
                        eventArgs = [payload.windowId !== undefined ? payload.windowId : payload];
                    } else if (eventName === "tabs.onMoved") {
                        eventArgs = [payload.tabId || 0, payload.moveInfo || payload];
                    } else if (eventName === "tabs.onAttached") {
                        eventArgs = [payload.tabId || 0, payload.attachInfo || payload];
                    } else if (eventName === "tabs.onDetached") {
                        eventArgs = [payload.tabId || 0, payload.detachInfo || payload];
                    } else if (eventName === "tabs.onHighlighted") {
                        eventArgs = [payload.highlightInfo || payload];
                    } else if (eventName === "tabs.onReplaced") {
                        eventArgs = [payload.addedTabId || 0, payload.removedTabId || 0];
                    } else if (eventName === "tabs.onZoomChange") {
                        eventArgs = [payload.zoomChangeInfo || payload];
                    } else if (eventName === "webNavigation.onCompleted" || eventName === "webNavigation.onHistoryStateUpdated" || eventName === "webNavigation.onBeforeNavigate" || eventName === "webNavigation.onCommitted" || eventName === "webNavigation.onDOMContentLoaded" || eventName === "webNavigation.onErrorOccurred") {
                        eventArgs = [payload.details || payload];
                    } else if (eventName === "alarms.onAlarm") {
                        eventArgs = [payload.alarm || payload];
                    } else if (eventName === "commands.onCommand") {
                        eventArgs = [payload.command || payload.name || payload, payload.tab || undefined];
                    } else if (eventName === "cookies.onChanged") {
                        eventArgs = [payload.changeInfo || payload];
                    } else if (eventName === "downloads.onCreated" || eventName === "downloads.onErased") {
                        eventArgs = [payload.downloadItem || payload.downloadId || payload];
                    } else if (eventName === "downloads.onChanged") {
                        eventArgs = [payload.downloadDelta || payload];
                    } else if (eventName === "history.onVisited") {
                        eventArgs = [payload.historyItem || payload];
                    } else if (eventName === "history.onVisitRemoved") {
                        eventArgs = [payload.removed || payload];
                    } else if (eventName === "permissions.onAdded" || eventName === "permissions.onRemoved") {
                        eventArgs = [payload.permissions || payload];
                    } else if (eventName.startsWith("webRequest.")) {
                        eventArgs = [payload.details || payload];
                    } else if (eventName === "debugger.onEvent") {
                        eventArgs = [payload.source || {}, payload.method || "", payload.params || {}];
                    } else if (eventName === "debugger.onDetach") {
                        eventArgs = [payload.source || {}, payload.reason || ""];
                    } else {
                        eventArgs = [data];
                    }
                    listeners.forEach(cb => {
                        try { cb.apply(null, eventArgs); } catch(e) { console.error("Event execution error for " + eventName, e); }
                    });
                };

                // Privileged host-backed fetch for MV3 Service Workers & Extension Pages with host_permissions.
                window._orionPrivilegedFetch = window._orionPrivilegedFetch || function(targetUrl, resource, init, callerExtId) {
                    const extKey = callerExtId || extId;
                    const reqInit = init || {};
                    const isReqObj = (typeof Request !== "undefined" && resource instanceof Request);
                    const method = (reqInit.method || (isReqObj ? resource.method : "GET") || "GET").toUpperCase();
                    const credentials = reqInit.credentials || (isReqObj ? resource.credentials : "same-origin") || "same-origin";
                    const redirect = reqInit.redirect || (isReqObj ? resource.redirect : "follow") || "follow";

                    const headersObj = {};
                    const addHeaders = function(h) {
                        if (!h) return;
                        if (typeof Headers !== "undefined" && h instanceof Headers) {
                            h.forEach(function(val, key) { headersObj[key] = val; });
                        } else if (Array.isArray(h)) {
                            h.forEach(function(pair) { if (pair && pair.length >= 2) headersObj[String(pair[0])] = String(pair[1]); });
                        } else if (typeof h === "object") {
                            Object.keys(h).forEach(function(key) { headersObj[key] = String(h[key]); });
                        }
                    };
                    if (isReqObj && resource.headers) addHeaders(resource.headers);
                    if (reqInit.headers) addHeaders(reqInit.headers);

                    const encodeBytesToBase64 = function(bytes) {
                        let binary = "";
                        const chunkSize = 0x8000;
                        for (let i = 0; i < bytes.length; i += chunkSize) {
                            binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunkSize));
                        }
                        return btoa(binary);
                    };

                    const extractBodyPromise = (function() {
                        if (method === "GET" || method === "HEAD") return Promise.resolve({ body: null, bodyBase64: null });
                        const rawBody = reqInit.body !== undefined ? reqInit.body : null;
                        if (rawBody == null) {
                            if (isReqObj && typeof resource.clone === "function") {
                                return resource.clone().arrayBuffer().then(function(buf) {
                                    if (!buf || buf.byteLength === 0) return { body: null, bodyBase64: null };
                                    return { body: null, bodyBase64: encodeBytesToBase64(new Uint8Array(buf)) };
                                }).catch(function() { return { body: null, bodyBase64: null }; });
                            }
                            return Promise.resolve({ body: null, bodyBase64: null });
                        }
                        if (typeof rawBody === "string") {
                            return Promise.resolve({ body: rawBody, bodyBase64: null });
                        }
                        if (typeof URLSearchParams !== "undefined" && rawBody instanceof URLSearchParams) {
                            if (!headersObj["Content-Type"] && !headersObj["content-type"]) {
                                headersObj["Content-Type"] = "application/x-www-form-urlencoded;charset=UTF-8";
                            }
                            return Promise.resolve({ body: rawBody.toString(), bodyBase64: null });
                        }
                        if (rawBody instanceof ArrayBuffer) {
                            return Promise.resolve({ body: null, bodyBase64: encodeBytesToBase64(new Uint8Array(rawBody)) });
                        }
                        if (ArrayBuffer.isView(rawBody)) {
                            return Promise.resolve({ body: null, bodyBase64: encodeBytesToBase64(new Uint8Array(rawBody.buffer, rawBody.byteOffset, rawBody.byteLength)) });
                        }
                        if (typeof Blob !== "undefined" && rawBody instanceof Blob && typeof rawBody.arrayBuffer === "function") {
                            return rawBody.arrayBuffer().then(function(buf) {
                                return { body: null, bodyBase64: encodeBytesToBase64(new Uint8Array(buf)) };
                            });
                        }
                        return Promise.resolve({ body: String(rawBody), bodyBase64: null });
                    })();

                    return extractBodyPromise.then(function(bodyPayload) {
                        return new Promise(function(resolve, reject) {
                            const cbId = "fetch_" + Math.random().toString(36).substring(2, 9) + "_" + Date.now();
                            const timeoutId = setTimeout(function() {
                                if (window._extCallbacks[cbId]) {
                                    delete window._extCallbacks[cbId];
                                    reject(new TypeError("Network request timed out"));
                                }
                            }, 35000);

                            window._extCallbacks[cbId] = function(errObj, res) {
                                clearTimeout(timeoutId);
                                delete window._extCallbacks[cbId];
                                if (errObj) {
                                    const errMsg = errObj.error || errObj.message || String(errObj);
                                    reject(new Error(errMsg));
                                    return;
                                }
                                if (res && res.__orionFallbackToNativeFetch === true) {
                                    reject(new Error("CORS_HOST_PERMISSION_DENIED"));
                                    return;
                                }
                                try {
                                    const b64 = (res && res.bodyBase64) ? res.bodyBase64 : "";
                                    let bytes = new Uint8Array(0);
                                    if (b64) {
                                        const binStr = atob(b64);
                                        bytes = new Uint8Array(binStr.length);
                                        for (let i = 0; i < binStr.length; i++) {
                                            bytes[i] = binStr.charCodeAt(i);
                                        }
                                    }
                                    const status = (res && typeof res.status === "number") ? res.status : 200;
                                    const statusText = (res && res.statusText) ? String(res.statusText) : "";
                                    const respHeaders = new Headers();
                                    if (res && res.headers && typeof res.headers === "object") {
                                        Object.keys(res.headers).forEach(function(k) {
                                            try { respHeaders.append(k, String(res.headers[k])); } catch (_) {}
                                        });
                                    }
                                    const nullBodyStatus = (status === 204 || status === 205 || status === 304);
                                    const responseObj = new Response(nullBodyStatus ? null : bytes, {
                                        status: status,
                                        statusText: statusText,
                                        headers: respHeaders
                                    });
                                    try {
                                        Object.defineProperty(responseObj, "url", { value: (res && res.url) || targetUrl });
                                        Object.defineProperty(responseObj, "redirected", { value: !!(res && res.redirected) });
                                    } catch (_) {}
                                    resolve(responseObj);
                                } catch (e) {
                                    reject(e);
                                }
                            };

                            const spec = {
                                url: targetUrl,
                                method: method,
                                headers: headersObj,
                                body: bodyPayload.body,
                                bodyBase64: bodyPayload.bodyBase64,
                                credentials: credentials,
                                redirect: redirect
                            };
                            const posted = window._orionPostMessage("runtime.fetch", [spec], cbId, extKey);
                            if (!posted) {
                                clearTimeout(timeoutId);
                                delete window._extCallbacks[cbId];
                                reject(new Error("CORS_HOST_PERMISSION_DENIED"));
                            }
                        });
                    });
                };

                window._swiftGetExtensionContext = window._swiftGetExtensionContext || function(contextExtId) {
                    const getBridgeTimeoutMs = function(apiName) {
                        if (apiName === "permissions.request" ||
                            apiName === "identity.launchWebAuthFlow" ||
                            apiName === "desktopCapture.chooseDesktopMedia") {
                            return 60000;
                        }
                        if (apiName === "runtime.sendMessage" ||
                            apiName === "tabs.sendMessage" ||
                            apiName === "runtime.fetch" ||
                            apiName === "scripting.executeScript" ||
                            apiName === "offscreen.createDocument" ||
                            apiName === "downloads.download" ||
                            apiName === "tabs.captureVisibleTab") {
                            return 30000;
                        }
                        return 15000;
                    };

                    const bridgeCall = function(apiName, args) {
                        return new Promise((resolve, reject) => {
                            const cbId = "cb_" + Math.random().toString(36).substring(2, 9) + "_" + Date.now();
                            const timeoutMs = getBridgeTimeoutMs(apiName);

                            const timeoutId = setTimeout(() => {
                                if (window._extCallbacks[cbId]) {
                                    delete window._extCallbacks[cbId];
                                    console.warn("[BRIDGE_TIMEOUT] Api '" + apiName + "' timed out after " + timeoutMs + "ms.");
                                    reject(new Error("Timeout calling " + apiName));
                                }
                            }, timeoutMs);

                            window._extCallbacks[cbId] = function(errObj, res) {
                                clearTimeout(timeoutId);
                                delete window._extCallbacks[cbId];
                                if (errObj) {
                                    const errMsg = errObj.error || errObj.message || String(errObj);
                                    if (window.chrome && window.chrome.runtime) {
                                        window.chrome.runtime.lastError = { message: String(errMsg) };
                                    }
                                    if (errMsg === "UNSUPPORTED_BY_ORION") {
                                        console.warn("[UNSUPPORTED_BY_ORION] Api '" + apiName + "' is not supported by Orion.");
                                    }
                                    reject(new Error(errMsg));
                                } else {
                                    if (window.chrome && window.chrome.runtime) {
                                        window.chrome.runtime.lastError = null;
                                    }
                                    resolve(res !== undefined ? res : null);
                                }
                            };
                            try {
                                const posted = window._orionPostMessage(apiName, args || [], cbId, contextExtId);
                                if (!posted) {
                                    clearTimeout(timeoutId);
                                    delete window._extCallbacks[cbId];
                                    reject(new Error("Extension bridge unavailable"));
                                }
                            } catch (e) {
                                clearTimeout(timeoutId);
                                delete window._extCallbacks[cbId];
                                console.error("[BRIDGE_ERROR] Error posting message for '" + apiName + "':", e);
                                reject(e);
                            }
                        });
                    };

                    const attachCallback = function(promise, callback, apiName) {
                        if (typeof callback === "function") {
                            promise.then(res => {
                                try { callback(res); } catch(e) { console.error("Callback error in " + (apiName || "api"), e); }
                            }).catch(() => {
                                try { callback(undefined); } catch(e) { console.error("Callback error in " + (apiName || "api"), e); }
                            });
                            return undefined;
                        }
                        return promise;
                    };

                    const makeAsyncApi = function(apiName, argFormatter) {
                        return function() {
                            const rawArgs = Array.prototype.slice.call(arguments);
                            let callback = null;
                            if (rawArgs.length > 0 && typeof rawArgs[rawArgs.length - 1] === "function") {
                                callback = rawArgs.pop();
                            }
                            const formattedArgs = argFormatter ? argFormatter(rawArgs) : rawArgs;
                            const p = bridgeCall(apiName, formattedArgs);
                            if (callback) {
                                p.then(res => {
                                    try { callback(res); } catch(e) { console.error("Callback error in " + apiName, e); }
                                }).catch(err => {
                                    try { callback(undefined); } catch(e) { console.error("Callback error in " + apiName, e); }
                                });
                                return undefined;
                            }
                            return p;
                        };
                    };

                    const createEvent = function(extId, eventName) {
                        window._swiftExtensionEvents = window._swiftExtensionEvents || {};
                        window._swiftExtensionEvents[extId] = window._swiftExtensionEvents[extId] || {};
                        window._swiftExtensionEvents[extId][eventName] = window._swiftExtensionEvents[extId][eventName] || [];
                        window._swiftListenerMap = window._swiftListenerMap || new WeakMap();

                        return {
                            addListener: function(cb, filter, extraInfoSpec) {
                                if (typeof cb === "function") {
                                    if (!window._swiftExtensionEvents[extId][eventName].includes(cb)) {
                                        window._swiftExtensionEvents[extId][eventName].push(cb);
                                    }
                                    let listenerId = window._swiftListenerMap.get(cb);
                                    if (!listenerId) {
                                        listenerId = "list_" + Math.random().toString(36).substring(2, 9) + "_" + Date.now();
                                        window._swiftListenerMap.set(cb, listenerId);
                                    }
                                    bridgeCall("event.addListener", [eventName, listenerId, filter || null, extraInfoSpec || null]);
                                }
                            },
                            removeListener: function(cb) {
                                if (window._swiftExtensionEvents[extId][eventName]) {
                                    window._swiftExtensionEvents[extId][eventName] =
                                        window._swiftExtensionEvents[extId][eventName].filter(l => l !== cb);
                                }
                                let listenerId = window._swiftListenerMap ? window._swiftListenerMap.get(cb) : null;
                                bridgeCall("event.removeListener", [eventName, listenerId || ""]);
                            },
                            hasListener: function(cb) {
                                if (!window._swiftExtensionEvents[extId][eventName]) return false;
                                return window._swiftExtensionEvents[extId][eventName].includes(cb);
                            },
                            hasListeners: function() {
                                return (window._swiftExtensionEvents[extId][eventName] || []).length > 0;
                            }
                        };
                    };

                    const makeStorageArea = function(areaName) {
                        return {
                            get: function(keys, callback) {
                                let resolvedKeys = keys;
                                let resolvedCallback = callback;
                                if (typeof keys === "function") {
                                    resolvedCallback = keys;
                                    resolvedKeys = null;
                                }
                                return attachCallback(bridgeCall("storage.get", [areaName, resolvedKeys]), resolvedCallback, "storage.get");
                            },
                            set: function(items, callback) {
                                let resolvedCallback = callback;
                                if (typeof items === "function") {
                                    resolvedCallback = items;
                                }
                                return attachCallback(bridgeCall("storage.set", [areaName, items]), resolvedCallback, "storage.set");
                            },
                            remove: function(keys, callback) {
                                let resolvedKeys = keys;
                                let resolvedCallback = callback;
                                if (typeof keys === "function") {
                                    resolvedCallback = keys;
                                    resolvedKeys = null;
                                }
                                return attachCallback(bridgeCall("storage.remove", [areaName, resolvedKeys]), resolvedCallback, "storage.remove");
                            },
                            clear: function(callback) {
                                return attachCallback(bridgeCall("storage.clear", [areaName]), callback, "storage.clear");
                            },
                            getBytesInUse: function(keys, callback) {
                                let resolvedKeys = keys;
                                let resolvedCallback = callback;
                                if (typeof keys === "function") {
                                    resolvedCallback = keys;
                                    resolvedKeys = null;
                                }
                                return attachCallback(bridgeCall("storage.getBytesInUse", [areaName, resolvedKeys]), resolvedCallback, "storage.getBytesInUse");
                            },
                            getKeys: function(callback) {
                                return attachCallback(bridgeCall("storage.getKeys", [areaName]), callback, "storage.getKeys");
                            },
                            setAccessLevel: function(accessOptions, callback) {
                                const level = (accessOptions && accessOptions.accessLevel) ? accessOptions.accessLevel : "TRUSTED_AND_UNTRUSTED_CONTEXTS";
                                return attachCallback(bridgeCall("storage.setAccessLevel", [areaName, level]), callback, "storage.setAccessLevel");
                            },
                            onChanged: createEvent(contextExtId, "storage.onChanged")
                        };
                    };

                    const actionApi = {
                        setIcon: makeAsyncApi("action.setIcon"),
                        setTitle: makeAsyncApi("action.setTitle"),
                        getTitle: makeAsyncApi("action.getTitle"),
                        setPopup: makeAsyncApi("action.setPopup"),
                        getPopup: makeAsyncApi("action.getPopup"),
                        setBadgeText: makeAsyncApi("action.setBadgeText"),
                        getBadgeText: makeAsyncApi("action.getBadgeText"),
                        setBadgeBackgroundColor: makeAsyncApi("action.setBadgeBackgroundColor"),
                        getBadgeBackgroundColor: makeAsyncApi("action.getBadgeBackgroundColor"),
                        setBadgeTextColor: makeAsyncApi("action.setBadgeTextColor"),
                        getBadgeTextColor: makeAsyncApi("action.getBadgeTextColor"),
                        isEnabled: makeAsyncApi("action.isEnabled"),
                        getUserSettings: makeAsyncApi("action.getUserSettings"),
                        enable: makeAsyncApi("action.enable"),
                        disable: makeAsyncApi("action.disable"),
                        openPopup: makeAsyncApi("action.openPopup"),
                        onClicked: createEvent(contextExtId, "action.onClicked")
                    };

                    const browserActionApi = {
                        setIcon: makeAsyncApi("browserAction.setIcon"),
                        setTitle: makeAsyncApi("browserAction.setTitle"),
                        getTitle: makeAsyncApi("browserAction.getTitle"),
                        setPopup: makeAsyncApi("browserAction.setPopup"),
                        getPopup: makeAsyncApi("browserAction.getPopup"),
                        setBadgeText: makeAsyncApi("browserAction.setBadgeText"),
                        getBadgeText: makeAsyncApi("browserAction.getBadgeText"),
                        setBadgeBackgroundColor: makeAsyncApi("browserAction.setBadgeBackgroundColor"),
                        getBadgeBackgroundColor: makeAsyncApi("browserAction.getBadgeBackgroundColor"),
                        setBadgeTextColor: makeAsyncApi("browserAction.setBadgeTextColor"),
                        getBadgeTextColor: makeAsyncApi("browserAction.getBadgeTextColor"),
                        enable: makeAsyncApi("browserAction.enable"),
                        disable: makeAsyncApi("browserAction.disable"),
                        openPopup: makeAsyncApi("browserAction.openPopup"),
                        onClicked: createEvent(contextExtId, "browserAction.onClicked")
                    };

                    const pageActionApi = {
                        setIcon: makeAsyncApi("pageAction.setIcon"),
                        setTitle: makeAsyncApi("pageAction.setTitle"),
                        getTitle: makeAsyncApi("pageAction.getTitle"),
                        setPopup: makeAsyncApi("pageAction.setPopup"),
                        getPopup: makeAsyncApi("pageAction.getPopup"),
                        enable: makeAsyncApi("pageAction.enable"),
                        disable: makeAsyncApi("pageAction.disable"),
                        onClicked: createEvent(contextExtId, "pageAction.onClicked")
                    };

                    // Chrome 148+ also exposes a cross-browser `browser` namespace.
                    // Alias it to the same Orion capability object so Chrome/Firefox-style
                    // extensions share one backend without creating another API implementation.
                    try {
                        if (typeof window.browser === "undefined" || !window.browser) {
                            window.browser = window.chrome;
                        }
                    } catch (_) {}

                    const contextObj = {
                        action: actionApi,
                        browserAction: browserActionApi,
                        pageAction: pageActionApi,
                        sidePanel: {
                            setOptions: makeAsyncApi("sidePanel.setOptions"),
                            getOptions: makeAsyncApi("sidePanel.getOptions"),
                            setPanelBehavior: makeAsyncApi("sidePanel.setPanelBehavior"),
                            getPanelBehavior: makeAsyncApi("sidePanel.getPanelBehavior"),
                            open: makeAsyncApi("sidePanel.open")
                        },
                        contextMenus: {
                            create: function(createProperties, callback) {
                                const p = bridgeCall("contextMenus.create", [createProperties || {}]);
                                if (typeof callback === "function") {
                                    p.then(() => { try { callback(); } catch(_) {} })
                                     .catch(() => { try { callback(); } catch(_) {} });
                                } else {
                                    p.catch(() => {});
                                }
                                return (createProperties && createProperties.id) || ("menu_" + Math.random().toString(36).substring(2, 9));
                            },
                            update: makeAsyncApi("contextMenus.update"),
                            remove: makeAsyncApi("contextMenus.remove"),
                            removeAll: makeAsyncApi("contextMenus.removeAll"),
                            onClicked: createEvent(contextExtId, "contextMenus.onClicked")
                        },
                        commands: {
                            getAll: makeAsyncApi("commands.getAll"),
                            onCommand: createEvent(contextExtId, "commands.onCommand")
                        },
                        omnibox: {
                            setDefaultSuggestion: makeAsyncApi("omnibox.setDefaultSuggestion"),
                            onInputStarted: createEvent(contextExtId, "omnibox.onInputStarted"),
                            onInputChanged: createEvent(contextExtId, "omnibox.onInputChanged"),
                            onInputEntered: createEvent(contextExtId, "omnibox.onInputEntered"),
                            onInputCancelled: createEvent(contextExtId, "omnibox.onInputCancelled")
                        },
                        runtime: {
                            id: contextExtId,
                            lastError: null,
                            ContextType: {
                                TAB: "TAB",
                                POPUP: "POPUP",
                                BACKGROUND: "BACKGROUND",
                                OFFSCREEN_DOCUMENT: "OFFSCREEN_DOCUMENT",
                                SIDE_PANEL: "SIDE_PANEL",
                                DEVELOPER_TOOLS: "DEVELOPER_TOOLS"
                            },
                            OnInstalledReason: {
                                INSTALL: "install",
                                UPDATE: "update",
                                CHROME_UPDATE: "chrome_update",
                                SHARED_MODULE_UPDATE: "shared_module_update"
                            },
                            PlatformOs: {
                                MAC: "mac",
                                WIN: "win",
                                ANDROID: "android",
                                CROS: "cros",
                                LINUX: "linux",
                                OPENBSD: "openbsd"
                            },
                            PlatformArch: {
                                ARM: "arm",
                                ARM64: "arm64",
                                X86_32: "x86-32",
                                X86_64: "x86-64",
                                MIPS: "mips",
                                MIPS64: "mips64"
                            },
                            RequestUpdateCheckStatus: {
                                THROTTLED: "throttled",
                                NO_UPDATE: "no_update",
                                UPDATE_AVAILABLE: "update_available"
                            },
                            getPlatformInfo: function(callback) {
                                const info = { os: "android", arch: "arm64", nacl_arch: "arm64" };
                                if (callback) callback(info);
                                return Promise.resolve(info);
                            },
                            openOptionsPage: function(callback) {
                                const manifest = contextObj.runtime.getManifest();
                                const optionsPage = manifest.options_ui ? (manifest.options_ui.page || "") : (manifest.options_page || "");
                                if (!optionsPage) {
                                    if (window.chrome && window.chrome.runtime) {
                                        window.chrome.runtime.lastError = { message: "No options page declared in manifest." };
                                    }
                                    if (callback) callback(undefined);
                                    return Promise.reject(new Error("No options page declared in manifest."));
                                }
                                const url = contextObj.runtime.getURL(optionsPage);
                                const p = contextObj.tabs.create({ url: url });
                                if (callback) p.then(callback);
                                return p;
                            },
                            reload: function() {
                                bridgeCall("runtime.reload", []);
                            },
                            getURL: function(path) {
                                if (!path) return "chrome-extension://" + contextExtId + "/";
                                if (path.startsWith("/")) path = path.substring(1);
                                return "chrome-extension://" + contextExtId + "/" + path;
                            },
                            getManifest: function() {
                                const str = window._swiftManifests[contextExtId] || "{}";
                                try { return JSON.parse(str); } catch(e) { return {}; }
                            },
                            setUninstallURL: makeAsyncApi("runtime.setUninstallURL"),
                            getBackgroundPage: function(callback) {
                                if (window._isMV2BackgroundPage) {
                                    if (callback) callback(window);
                                    return Promise.resolve(window);
                                }
                                const makeProxy = function(meta) {
                                    if (!meta || !meta.available) return undefined;
                                    return new Proxy({}, {
                                        get: function(_target, property) {
                                            if (property === "then") return undefined;
                                            if (property === "__orionBackgroundPage") return true;
                                            if (property === "location") return { href: meta.url, origin: meta.url };
                                            if (typeof property !== "string") return undefined;
                                            return function() {
                                                return bridgeCall("runtime.backgroundPageCall", [property, Array.prototype.slice.call(arguments)]);
                                            };
                                        }
                                    });
                                };
                                const p = bridgeCall("runtime.getBackgroundPage", []);
                                if (callback) {
                                    p.then(function(meta) { callback(makeProxy(meta)); })
                                     .catch(function() { callback(undefined); });
                                }
                                return p.then(makeProxy);
                            },
                            getViews: function(fetchProperties) {
                                if (window._isServiceWorkerContext) return [];
                                return [window];
                            },
                            getContexts: function(filter, callback) {
                                return attachCallback(
                                    bridgeCall("runtime.getContexts", [filter || {}]),
                                    callback,
                                    "runtime.getContexts"
                                );
                            },
                            onInstalled: createEvent(contextExtId, "runtime.onInstalled"),
                            onStartup: createEvent(contextExtId, "runtime.onStartup"),
                            onSuspend: createEvent(contextExtId, "runtime.onSuspend"),
                            onSuspendCanceled: createEvent(contextExtId, "runtime.onSuspendCanceled"),
                            onUpdateAvailable: createEvent(contextExtId, "runtime.onUpdateAvailable"),
                            onMessage: createEvent(contextExtId, "runtime.onMessage"),
                            onMessageExternal: createEvent(contextExtId, "runtime.onMessageExternal"),
                            onUserScriptMessage: createEvent(contextExtId, "runtime.onUserScriptMessage"),
                            onConnect: createEvent(contextExtId, "runtime.onConnect"),
                            onConnectExternal: createEvent(contextExtId, "runtime.onConnectExternal"),
                            onUserScriptConnect: createEvent(contextExtId, "runtime.onUserScriptConnect"),
                            sendMessage: function() {
                                let targetExtensionId = contextExtId;
                                let message = arguments[0];
                                let options = arguments[1];
                                let responseCallback = arguments[2];

                                const looksLikeExtensionId = function(val) {
                                    if (typeof val !== "string" || !val) return false;
                                    if (val === contextExtId) return true;
                                    if (/^[a-p]{32}$/i.test(val)) return true;
                                    if (/^(ext_|orion_)[a-z0-9_.-]+$/i.test(val)) return true;
                                    if (val.indexOf("@") !== -1 && val.indexOf(" ") === -1) return true;
                                    return false;
                                };

                                if (typeof arguments[0] === "string" &&
                                    arguments.length > 1 &&
                                    typeof arguments[1] !== "function" &&
                                    looksLikeExtensionId(arguments[0])) {
                                    targetExtensionId = arguments[0];
                                    message = arguments[1];
                                    options = arguments[2];
                                    responseCallback = arguments[3];
                                }

                                if (typeof options === "function") {
                                    responseCallback = options;
                                    options = null;
                                }
                                if (typeof message === "function") {
                                    responseCallback = message;
                                    message = arguments[0];
                                }

                                return attachCallback(
                                    bridgeCall("runtime.sendMessage", [targetExtensionId, message]),
                                    responseCallback,
                                    "runtime.sendMessage"
                                );
                            },
                            connect: function() {
                                let targetExtensionId = contextExtId;
                                let connectInfo = null;

                                if (arguments.length === 1) {
                                    if (typeof arguments[0] === "string") {
                                        targetExtensionId = arguments[0];
                                    } else if (typeof arguments[0] === "object") {
                                        connectInfo = arguments[0];
                                    }
                                } else if (arguments.length >= 2) {
                                    targetExtensionId = arguments[0];
                                    connectInfo = arguments[1];
                                }

                                const portName = (connectInfo && connectInfo.name) || "";
                                const channelId = "port_" + Math.random().toString(36).substring(2, 9) + "_" + Date.now();

                                const port = {
                                    name: portName,
                                    disconnect: function() {
                                        if (window._ports) delete window._ports[channelId];
                                        bridgeCall("runtime.portDisconnect", [channelId]).catch(() => {});
                                    },
                                    onDisconnect: {
                                        listeners: [],
                                        addListener: function(cb) { if (typeof cb === "function" && !this.listeners.includes(cb)) this.listeners.push(cb); },
                                        removeListener: function(cb) { this.listeners = this.listeners.filter(l => l !== cb); },
                                        hasListener: function(cb) { return this.listeners.includes(cb); },
                                        hasListeners: function() { return this.listeners.length > 0; }
                                    },
                                    onMessage: {
                                        listeners: [],
                                        addListener: function(cb) { if (typeof cb === "function" && !this.listeners.includes(cb)) this.listeners.push(cb); },
                                        removeListener: function(cb) { this.listeners = this.listeners.filter(l => l !== cb); },
                                        hasListener: function(cb) { return this.listeners.includes(cb); },
                                        hasListeners: function() { return this.listeners.length > 0; }
                                    },
                                    postMessage: function(msg) {
                                        bridgeCall("runtime.portPostMessage", [channelId, msg]).catch(() => {});
                                    }
                                };
                                window._ports = window._ports || {};
                                window._ports[channelId] = port;
                                bridgeCall("runtime.portConnect", [targetExtensionId, channelId, portName]).catch(function() {
                                    if (window._extPortDisconnect) {
                                        window._extPortDisconnect(channelId);
                                    }
                                });
                                return port;
                            }
                        },
                        storage: {
                            onChanged: createEvent(contextExtId, "storage.onChanged"),
                            local: makeStorageArea("local"),
                            sync: makeStorageArea("sync"),
                            session: makeStorageArea("session"),
                            managed: makeStorageArea("managed")
                        },
                        tabs: {
                            onUpdated: createEvent(contextExtId, "tabs.onUpdated"),
                            onActivated: createEvent(contextExtId, "tabs.onActivated"),
                            onCreated: createEvent(contextExtId, "tabs.onCreated"),
                            onRemoved: createEvent(contextExtId, "tabs.onRemoved"),
                            get: makeAsyncApi("tabs.get"),
                            query: makeAsyncApi("tabs.query"),
                            create: makeAsyncApi("tabs.create"),
                            remove: makeAsyncApi("tabs.remove"),
                            reload: makeAsyncApi("tabs.reload"),
                            update: makeAsyncApi("tabs.update"),
                            duplicate: makeAsyncApi("tabs.duplicate"),
                            move: makeAsyncApi("tabs.move"),
                            highlight: makeAsyncApi("tabs.highlight"),
                            detectLanguage: makeAsyncApi("tabs.detectLanguage"),
                            discard: makeAsyncApi("tabs.discard"),
                            getZoomSettings: makeAsyncApi("tabs.getZoomSettings"),
                            setZoomSettings: makeAsyncApi("tabs.setZoomSettings"),
                            getZoom: makeAsyncApi("tabs.getZoom"),
                            setZoom: makeAsyncApi("tabs.setZoom"),
                            group: makeAsyncApi("tabs.group"),
                            ungroup: makeAsyncApi("tabs.ungroup"),
                            executeScript: function(tabId, details, callback) {
                                let resolvedTabId = tabId;
                                let resolvedDetails = details;
                                let resolvedCallback = callback;
                                if (typeof tabId === "object") {
                                    resolvedCallback = details;
                                    resolvedDetails = tabId;
                                    resolvedTabId = null;
                                }
                                return attachCallback(bridgeCall("tabs.executeScript", [resolvedTabId, resolvedDetails || {}]), resolvedCallback, "tabs.executeScript");
                            },
                            insertCSS: function(tabId, details, callback) {
                                let resolvedTabId = tabId;
                                let resolvedDetails = details;
                                let resolvedCallback = callback;
                                if (typeof tabId === "object") {
                                    resolvedCallback = details;
                                    resolvedDetails = tabId;
                                    resolvedTabId = null;
                                }
                                return attachCallback(bridgeCall("tabs.insertCSS", [resolvedTabId, resolvedDetails || {}]), resolvedCallback, "tabs.insertCSS");
                            },
                            removeCSS: function(tabId, details, callback) {
                                let resolvedTabId = tabId;
                                let resolvedDetails = details;
                                let resolvedCallback = callback;
                                if (typeof tabId === "object") {
                                    resolvedCallback = details;
                                    resolvedDetails = tabId;
                                    resolvedTabId = null;
                                }
                                return attachCallback(bridgeCall("tabs.removeCSS", [resolvedTabId, resolvedDetails || {}]), resolvedCallback, "tabs.removeCSS");
                            },
                            goBack: makeAsyncApi("tabs.goBack"),
                            goForward: makeAsyncApi("tabs.goForward"),
                            captureVisibleTab: function(windowId, options, callback) {
                                let resolvedWinId = (typeof windowId === "number") ? windowId : -1;
                                let resolvedOpts = (typeof windowId === "object" && windowId !== null) ? windowId : ((typeof options === "object" && options !== null) ? options : {});
                                let cb = (typeof windowId === "function") ? windowId : ((typeof options === "function") ? options : callback);
                                return attachCallback(bridgeCall("tabs.captureVisibleTab", [resolvedWinId, resolvedOpts]), cb, "tabs.captureVisibleTab");
                            },
                            sendMessage: function(tabId, message, options, callback) {
                                const finalCb = (typeof options === "function") ? options : callback;
                                const hasFrameId = options && typeof options === "object" && Number.isInteger(options.frameId);
                                const hasDocumentId = options && typeof options === "object" &&
                                    typeof options.documentId === "string" && options.documentId.length > 0;
                                if (hasFrameId && hasDocumentId) {
                                    const rejected = Promise.reject(new Error("Cannot specify both frameId and documentId."));
                                    if (finalCb) rejected.catch(function() { finalCb(undefined); });
                                    return rejected;
                                }
                                const targetOptions = hasFrameId
                                    ? { frameId: options.frameId }
                                    : (hasDocumentId ? { documentId: options.documentId } : null);
                                return attachCallback(
                                    bridgeCall("tabs.sendMessage", [
                                        tabId != null ? tabId.toString() : "",
                                        message,
                                        targetOptions
                                    ]),
                                    finalCb,
                                    "tabs.sendMessage"
                                );
                            },
                            connect: function(tabId, connectInfo) {
                                const portName = (connectInfo && connectInfo.name) || "";
                                const channelId = "port_" + Math.random().toString(36).substring(2, 9) + "_" + Date.now();

                                const port = {
                                    name: portName,
                                    disconnect: function() {
                                        if (window._ports) delete window._ports[channelId];
                                        bridgeCall("runtime.portDisconnect", [channelId]).catch(() => {});
                                    },
                                    onDisconnect: {
                                        listeners: [],
                                        addListener: function(cb) { this.listeners.push(cb); },
                                        removeListener: function(cb) { this.listeners = this.listeners.filter(l => l !== cb); }
                                    },
                                    onMessage: {
                                        listeners: [],
                                        addListener: function(cb) { this.listeners.push(cb); },
                                        removeListener: function(cb) { this.listeners = this.listeners.filter(l => l !== cb); }
                                    },
                                    postMessage: function(msg) {
                                        bridgeCall("runtime.portPostMessage", [channelId, msg]);
                                    }
                                };
                                window._ports = window._ports || {};
                                window._ports[channelId] = port;
                                const frameId = (connectInfo && typeof connectInfo === "object" && Number.isInteger(connectInfo.frameId)) ? connectInfo.frameId : null;
                                const documentId = (connectInfo && typeof connectInfo === "object" && typeof connectInfo.documentId === "string" && connectInfo.documentId.length > 0) ? connectInfo.documentId : null;
                                if (frameId !== null && documentId !== null) {
                                    throw new Error("frameId and documentId are mutually exclusive.");
                                }
                                bridgeCall("tabs.connect", [
                                    tabId != null ? tabId.toString() : "",
                                    channelId,
                                    portName,
                                    frameId,
                                    documentId
                                ]).catch(function() {
                                    if (window._extPortDisconnect) {
                                        window._extPortDisconnect(channelId);
                                    }
                                });
                                return port;
                            }
                        },
                        windows: {
                            onCreated: createEvent(contextExtId, "windows.onCreated"),
                            onRemoved: createEvent(contextExtId, "windows.onRemoved"),
                            onFocusChanged: createEvent(contextExtId, "windows.onFocusChanged"),
                            get: function(windowId, queryOptions, callback) {
                                if (typeof queryOptions === "function") {
                                    callback = queryOptions;
                                    queryOptions = null;
                                }
                                const populate = queryOptions ? !!queryOptions.populate : false;
                                return attachCallback(bridgeCall("windows.get", [windowId, populate]), callback, "windows.get");
                            },
                            getCurrent: function(queryOptions, callback) {
                                if (typeof queryOptions === "function") {
                                    callback = queryOptions;
                                    queryOptions = null;
                                }
                                const populate = queryOptions ? !!queryOptions.populate : false;
                                return attachCallback(bridgeCall("windows.getCurrent", [populate]), callback, "windows.getCurrent");
                            },
                            getLastFocused: function(queryOptions, callback) {
                                if (typeof queryOptions === "function") {
                                    callback = queryOptions;
                                    queryOptions = null;
                                }
                                const populate = queryOptions ? !!queryOptions.populate : false;
                                return attachCallback(bridgeCall("windows.getLastFocused", [populate]), callback, "windows.getLastFocused");
                            },
                            getAll: function(queryOptions, callback) {
                                if (typeof queryOptions === "function") {
                                    callback = queryOptions;
                                    queryOptions = null;
                                }
                                const populate = queryOptions ? !!queryOptions.populate : false;
                                return attachCallback(bridgeCall("windows.getAll", [populate]), callback, "windows.getAll");
                            },
                            create: makeAsyncApi("windows.create"),
                            update: makeAsyncApi("windows.update"),
                            remove: makeAsyncApi("windows.remove")
                        },
                        tabGroups: {
                            onCreated: createEvent(contextExtId, "tabGroups.onCreated"),
                            onUpdated: createEvent(contextExtId, "tabGroups.onUpdated"),
                            onMoved: createEvent(contextExtId, "tabGroups.onMoved"),
                            onRemoved: createEvent(contextExtId, "tabGroups.onRemoved"),
                            query: function(queryInfo, callback) {
                                if (typeof queryInfo === "function") {
                                    callback = queryInfo;
                                    queryInfo = null;
                                }
                                return attachCallback(bridgeCall("tabGroups.query", [queryInfo || {}]), callback, "tabGroups.query");
                            },
                            get: makeAsyncApi("tabGroups.get"),
                            update: function(groupId, updateProperties, callback) {
                                return attachCallback(bridgeCall("tabGroups.update", [groupId, updateProperties || {}]), callback, "tabGroups.update");
                            },
                            move: function(groupId, moveProperties, callback) {
                                return attachCallback(bridgeCall("tabGroups.move", [groupId, moveProperties || {}]), callback, "tabGroups.move");
                            }
                        },
                        sessions: {
                            onChanged: createEvent(contextExtId, "sessions.onChanged"),
                            restore: function(sessionId, callback) {
                                if (typeof sessionId === "function") {
                                    callback = sessionId;
                                    sessionId = null;
                                }
                                return attachCallback(bridgeCall("sessions.restore", sessionId ? [sessionId] : []), callback, "sessions.restore");
                            },
                            getDevices: makeAsyncApi("sessions.getDevices"),
                            getRecentlyClosed: makeAsyncApi("sessions.getRecentlyClosed")
                        },
                        scripting: {
                            ExecutionWorld: {
                                ISOLATED: "ISOLATED",
                                MAIN: "MAIN"
                            },
                            executeScript: function(spec, callback) {
                                const payload = spec ? Object.assign({}, spec) : {};
                                if (payload.func && typeof payload.func === "function") {
                                    payload.func = payload.func.toString();
                                }
                                return attachCallback(bridgeCall("scripting.executeScript", [payload]), callback, "scripting.executeScript");
                            },
                            insertCSS: makeAsyncApi("scripting.insertCSS"),
                            removeCSS: makeAsyncApi("scripting.removeCSS"),
                            registerContentScripts: makeAsyncApi("scripting.registerContentScripts"),
                            unregisterContentScripts: makeAsyncApi("scripting.unregisterContentScripts"),
                            updateContentScripts: makeAsyncApi("scripting.updateContentScripts"),
                            getRegisteredContentScripts: makeAsyncApi("scripting.getRegisteredContentScripts")
                        },
                        cookies: {
                            get: makeAsyncApi("cookies.get"),
                            getAll: makeAsyncApi("cookies.getAll"),
                            set: makeAsyncApi("cookies.set"),
                            remove: makeAsyncApi("cookies.remove"),
                            getAllCookieStores: makeAsyncApi("cookies.getAllCookieStores"),
                            onChanged: createEvent(contextExtId, "cookies.onChanged")
                        },
                        declarativeNetRequest: {
                            DYNAMIC_RULESET_ID: "_dynamic",
                            SESSION_RULESET_ID: "_session",
                            GUARANTEED_MINIMUM_STATIC_RULES: 30000,
                            MAX_NUMBER_OF_DYNAMIC_RULES: 5000,
                            MAX_NUMBER_OF_SESSION_RULES: 5000,
                            MAX_NUMBER_OF_DYNAMIC_AND_SESSION_RULES: 5000,
                            MAX_NUMBER_OF_UNSAFE_DYNAMIC_RULES: 5000,
                            MAX_NUMBER_OF_UNSAFE_SESSION_RULES: 5000,
                            MAX_NUMBER_OF_REGEX_RULES: 1000,
                            MAX_NUMBER_OF_ENABLED_STATIC_RULESETS: 50,
                            MAX_NUMBER_OF_STATIC_RULESETS: 100,
                            MAX_NUMBER_OF_DISABLED_STATIC_RULES_PER_RULESET: 5000,
                            MAX_GETMATCHEDRULES_CALLS_PER_INTERVAL: 20,
                            GETMATCHEDRULES_QUOTA_INTERVAL: 10,
                            RuleActionType: {
                                BLOCK: "block",
                                REDIRECT: "redirect",
                                ALLOW: "allow",
                                UPGRADE_SCHEME: "upgradeScheme",
                                MODIFY_HEADERS: "modifyHeaders",
                                ALLOW_ALL_REQUESTS: "allowAllRequests"
                            },
                            ResourceType: {
                                MAIN_FRAME: "main_frame",
                                SUB_FRAME: "sub_frame",
                                STYLESHEET: "stylesheet",
                                SCRIPT: "script",
                                IMAGE: "image",
                                FONT: "font",
                                OBJECT: "object",
                                XMLHTTPREQUEST: "xmlhttprequest",
                                PING: "ping",
                                CSP_REPORT: "csp_report",
                                MEDIA: "media",
                                WEBSOCKET: "websocket",
                                WEBTRANSPORT: "webtransport",
                                WEBBUNDLE: "webbundle",
                                OTHER: "other"
                            },
                            DomainType: {
                                FIRST_PARTY: "firstParty",
                                THIRD_PARTY: "thirdParty"
                            },
                            HeaderOperation: {
                                APPEND: "append",
                                SET: "set",
                                REMOVE: "remove"
                            },
                            RequestMethod: {
                                CONNECT: "connect",
                                DELETE: "delete",
                                GET: "get",
                                HEAD: "head",
                                OPTIONS: "options",
                                OTHER: "other",
                                PATCH: "patch",
                                POST: "post",
                                PUT: "put"
                            },
                            UnsupportedRegexReason: {
                                SYNTAX_ERROR: "syntaxError",
                                MEMORY_LIMIT_EXCEEDED: "memoryLimitExceeded"
                            },
                            updateDynamicRules: makeAsyncApi("declarativeNetRequest.updateDynamicRules"),
                            getDynamicRules: makeAsyncApi("declarativeNetRequest.getDynamicRules"),
                            updateSessionRules: makeAsyncApi("declarativeNetRequest.updateSessionRules"),
                            getSessionRules: makeAsyncApi("declarativeNetRequest.getSessionRules"),
                            getMatchedRules: makeAsyncApi("declarativeNetRequest.getMatchedRules"),
                            isRegexSupported: makeAsyncApi("declarativeNetRequest.isRegexSupported"),
                            setExtensionActionOptions: makeAsyncApi("declarativeNetRequest.setExtensionActionOptions"),
                            getEnabledRulesets: makeAsyncApi("declarativeNetRequest.getEnabledRulesets"),
                            updateEnabledRulesets: makeAsyncApi("declarativeNetRequest.updateEnabledRulesets"),
                            updateStaticRules: makeAsyncApi("declarativeNetRequest.updateStaticRules"),
                            getDisabledRuleIds: makeAsyncApi("declarativeNetRequest.getDisabledRuleIds"),
                            getAvailableStaticRuleCount: makeAsyncApi("declarativeNetRequest.getAvailableStaticRuleCount"),
                            testMatchOutcome: makeAsyncApi("declarativeNetRequest.testMatchOutcome"),
                            onRuleMatchedDebug: createEvent(contextExtId, "declarativeNetRequest.onRuleMatchedDebug")
                        },
                        webRequest: {
                            onBeforeRequest: createEvent(contextExtId, "webRequest.onBeforeRequest"),
                            onBeforeSendHeaders: createEvent(contextExtId, "webRequest.onBeforeSendHeaders"),
                            onSendHeaders: createEvent(contextExtId, "webRequest.onSendHeaders"),
                            onHeadersReceived: createEvent(contextExtId, "webRequest.onHeadersReceived"),
                            onAuthRequired: createEvent(contextExtId, "webRequest.onAuthRequired"),
                            onResponseStarted: createEvent(contextExtId, "webRequest.onResponseStarted"),
                            onBeforeRedirect: createEvent(contextExtId, "webRequest.onBeforeRedirect"),
                            onCompleted: createEvent(contextExtId, "webRequest.onCompleted"),
                            onErrorOccurred: createEvent(contextExtId, "webRequest.onErrorOccurred")
                        },
                        permissions: {
                            contains: makeAsyncApi("permissions.contains"),
                            request: makeAsyncApi("permissions.request"),
                            remove: makeAsyncApi("permissions.remove"),
                            getAll: makeAsyncApi("permissions.getAll"),
                            onAdded: createEvent(contextExtId, "permissions.onAdded"),
                            onRemoved: createEvent(contextExtId, "permissions.onRemoved")
                        },
                        bookmarks: {
                            get: makeAsyncApi("bookmarks.get"),
                            getChildren: makeAsyncApi("bookmarks.getChildren"),
                            getRecent: makeAsyncApi("bookmarks.getRecent"),
                            getTree: makeAsyncApi("bookmarks.getTree"),
                            getSubTree: makeAsyncApi("bookmarks.getSubTree"),
                            search: makeAsyncApi("bookmarks.search"),
                            create: makeAsyncApi("bookmarks.create"),
                            update: makeAsyncApi("bookmarks.update"),
                            move: makeAsyncApi("bookmarks.move"),
                            remove: makeAsyncApi("bookmarks.remove"),
                            removeTree: makeAsyncApi("bookmarks.removeTree"),
                            onCreated: createEvent(contextExtId, "bookmarks.onCreated"),
                            onRemoved: createEvent(contextExtId, "bookmarks.onRemoved"),
                            onChanged: createEvent(contextExtId, "bookmarks.onChanged"),
                            onMoved: createEvent(contextExtId, "bookmarks.onMoved"),
                            onChildrenReordered: createEvent(contextExtId, "bookmarks.onChildrenReordered"),
                            onImportBegan: createEvent(contextExtId, "bookmarks.onImportBegan"),
                            onImportEnded: createEvent(contextExtId, "bookmarks.onImportEnded")
                        },
                        history: {
                            search: makeAsyncApi("history.search"),
                            getVisits: makeAsyncApi("history.getVisits"),
                            addUrl: makeAsyncApi("history.addUrl"),
                            deleteUrl: makeAsyncApi("history.deleteUrl"),
                            deleteRange: makeAsyncApi("history.deleteRange"),
                            deleteAll: makeAsyncApi("history.deleteAll"),
                            onVisited: createEvent(contextExtId, "history.onVisited"),
                            onVisitRemoved: createEvent(contextExtId, "history.onVisitRemoved")
                        },
                        downloads: {
                            download: makeAsyncApi("downloads.download"),
                            search: makeAsyncApi("downloads.search"),
                            pause: makeAsyncApi("downloads.pause"),
                            resume: makeAsyncApi("downloads.resume"),
                            cancel: makeAsyncApi("downloads.cancel"),
                            removeFile: makeAsyncApi("downloads.removeFile"),
                            erase: makeAsyncApi("downloads.erase"),
                            open: makeAsyncApi("downloads.open"),
                            show: makeAsyncApi("downloads.show"),
                            showDefaultFolder: makeAsyncApi("downloads.showDefaultFolder"),
                            setShelfEnabled: makeAsyncApi("downloads.setShelfEnabled"),
                            acceptDanger: makeAsyncApi("downloads.acceptDanger"),
                            getFileIcon: makeAsyncApi("downloads.getFileIcon"),
                            onCreated: createEvent(contextExtId, "downloads.onCreated"),
                            onErased: createEvent(contextExtId, "downloads.onErased"),
                            onChanged: createEvent(contextExtId, "downloads.onChanged")
                        },
                        notifications: {
                            TemplateType: {
                                BASIC: "basic",
                                IMAGE: "image",
                                LIST: "list",
                                PROGRESS: "progress"
                            },
                            PermissionLevel: {
                                GRANTED: "granted",
                                DENIED: "denied"
                            },
                            create: function(idOrOptions, optionsOrCb, callback) {
                                var notifId = "";
                                var opts = {};
                                var cb = undefined;
                                if (typeof idOrOptions === "string" || idOrOptions === null || idOrOptions === undefined) {
                                    notifId = typeof idOrOptions === "string" ? idOrOptions : "";
                                    opts = (optionsOrCb && typeof optionsOrCb === "object") ? optionsOrCb : {};
                                    cb = typeof callback === "function" ? callback : (typeof optionsOrCb === "function" ? optionsOrCb : undefined);
                                } else if (typeof idOrOptions === "object") {
                                    opts = idOrOptions || {};
                                    cb = typeof optionsOrCb === "function" ? optionsOrCb : (typeof callback === "function" ? callback : undefined);
                                }
                                var p = bridgeCall("notifications.create", notifId ? [notifId, opts] : [opts]).then(function(res) {
                                    return (res && typeof res === "object" && typeof res.notificationId === "string") ? res.notificationId : res;
                                });
                                return attachCallback(p, cb, "notifications.create");
                            },
                            update: function(id, options, callback) {
                                var p = bridgeCall("notifications.update", [id, options || {}]).then(function(res) {
                                    return (res && typeof res === "object" && typeof res.updated === "boolean") ? res.updated : res;
                                });
                                return attachCallback(p, callback, "notifications.update");
                            },
                            clear: function(id, callback) {
                                var p = bridgeCall("notifications.clear", [id]).then(function(res) {
                                    return (res && typeof res === "object" && typeof res.cleared === "boolean") ? res.cleared : res;
                                });
                                return attachCallback(p, callback, "notifications.clear");
                            },
                            getAll: makeAsyncApi("notifications.getAll"),
                            getPermissionLevel: makeAsyncApi("notifications.getPermissionLevel"),
                            onClosed: createEvent(contextExtId, "notifications.onClosed"),
                            onClicked: createEvent(contextExtId, "notifications.onClicked"),
                            onButtonClicked: createEvent(contextExtId, "notifications.onButtonClicked"),
                            onShowSettings: createEvent(contextExtId, "notifications.onShowSettings")
                        },
                        idle: {
                            queryState: makeAsyncApi("idle.queryState"),
                            setDetectionInterval: makeAsyncApi("idle.setDetectionInterval"),
                            onStateChanged: createEvent(contextExtId, "idle.onStateChanged")
                        },
                        management: {
                            get: makeAsyncApi("management.get"),
                            getSelf: makeAsyncApi("management.getSelf"),
                            getAll: makeAsyncApi("management.getAll"),
                            setEnabled: makeAsyncApi("management.setEnabled"),
                            uninstall: makeAsyncApi("management.uninstall"),
                            uninstallSelf: makeAsyncApi("management.uninstallSelf"),
                            getPermissionWarningsById: makeAsyncApi("management.getPermissionWarningsById"),
                            getPermissionWarningsByManifest: makeAsyncApi("management.getPermissionWarningsByManifest"),
                            onInstalled: createEvent(contextExtId, "management.onInstalled"),
                            onUninstalled: createEvent(contextExtId, "management.onUninstalled"),
                            onEnabled: createEvent(contextExtId, "management.onEnabled"),
                            onDisabled: createEvent(contextExtId, "management.onDisabled")
                        },
                        alarms: {
                            create: function(name, alarmInfo, callback) {
                                let resolvedName = name;
                                let resolvedAlarmInfo = alarmInfo;
                                let resolvedCallback = callback;
                                if (typeof name === "object") {
                                    resolvedCallback = alarmInfo;
                                    resolvedAlarmInfo = name;
                                    resolvedName = "";
                                }
                                if (typeof name === "function") {
                                    resolvedCallback = name;
                                    resolvedAlarmInfo = {};
                                    resolvedName = "";
                                }
                                if (typeof alarmInfo === "function") {
                                    resolvedCallback = alarmInfo;
                                    resolvedAlarmInfo = {};
                                }
                                return attachCallback(bridgeCall("alarms.create", [resolvedName, resolvedAlarmInfo]), resolvedCallback, "alarms.create");
                            },
                            get: function(name, callback) {
                                let resolvedName = name;
                                let resolvedCallback = callback;
                                if (typeof name === "function") {
                                    resolvedCallback = name;
                                    resolvedName = "";
                                }
                                return attachCallback(bridgeCall("alarms.get", [resolvedName]), resolvedCallback, "alarms.get");
                            },
                            getAll: makeAsyncApi("alarms.getAll"),
                            clear: function(name, callback) {
                                let resolvedName = name;
                                let resolvedCallback = callback;
                                if (typeof name === "function") {
                                    resolvedCallback = name;
                                    resolvedName = "";
                                }
                                return attachCallback(bridgeCall("alarms.clear", [resolvedName]), resolvedCallback, "alarms.clear");
                            },
                            clearAll: makeAsyncApi("alarms.clearAll"),
                            onAlarm: createEvent(contextExtId, "alarms.onAlarm")
                        },
                        system: {
                            cpu: {
                                getInfo: makeAsyncApi("system.cpu.getInfo")
                            },
                            memory: {
                                getInfo: makeAsyncApi("system.memory.getInfo")
                            },
                            storage: {
                                getInfo: makeAsyncApi("system.storage.getInfo")
                            },
                            display: {
                                getInfo: makeAsyncApi("system.display.getInfo")
                            }
                        },
                        tts: {
                            speak: function(utterance, options, callback) {
                                if (typeof options === "function") {
                                    callback = options;
                                    options = {};
                                }
                                return attachCallback(bridgeCall("tts.speak", [utterance, options || {}]), callback, "tts.speak");
                            },
                            stop: makeAsyncApi("tts.stop"),
                            pause: makeAsyncApi("tts.pause"),
                            resume: makeAsyncApi("tts.resume"),
                            isSpeaking: makeAsyncApi("tts.isSpeaking"),
                            getVoices: makeAsyncApi("tts.getVoices")
                        },
                        topSites: {
                            get: makeAsyncApi("topSites.get")
                        },
                        search: {
                            query: makeAsyncApi("search.query")
                        },
                        i18n: {
                            getMessage: function(messageName, substitutions) {
                                if (messageName === "@@extension_id") return contextExtId;
                                if (messageName === "@@ui_locale") return (navigator.language || "en_US").replace("-", "_");
                                if (messageName === "@@bidi_dir") return "ltr";
                                const msgs = window._swiftExtensionMessages[contextExtId] || {};
                                let item = msgs[messageName] || msgs[messageName.toLowerCase()];
                                if (!item) {
                                    const lowerKey = String(messageName).toLowerCase();
                                    for (const k in msgs) {
                                        if (Object.prototype.hasOwnProperty.call(msgs, k) && k.toLowerCase() === lowerKey) {
                                            item = msgs[k];
                                            break;
                                        }
                                    }
                                }
                                if (!item) return messageName;
                                let msg = item.message || "";
                                if (!msg) return messageName;

                                if (substitutions) {
                                    if (!Array.isArray(substitutions)) {
                                        substitutions = [substitutions];
                                    }
                                    substitutions.forEach((sub, i) => {
                                        const phIndex = i + 1;
                                        msg = msg.replace(new RegExp("\\$" + phIndex, "g"), String(sub));
                                    });
                                }

                                if (item.placeholders) {
                                    for (const phName in item.placeholders) {
                                        const phObj = item.placeholders[phName];
                                        const content = phObj.content || "";
                                        let resolvedContent = content;
                                        if (substitutions) {
                                            substitutions.forEach((sub, i) => {
                                                const phIndex = i + 1;
                                                resolvedContent = resolvedContent.replace(new RegExp("\\$" + phIndex, "g"), String(sub));
                                            });
                                        }
                                        msg = msg.split("$" + phName + "$").join(resolvedContent);
                                        msg = msg.split("$" + phName.toLowerCase() + "$").join(resolvedContent);
                                    }
                                }
                                return msg;
                            },
                            getAcceptLanguages: function(callback) {
                                const langs = [navigator.language || "en-US"];
                                if (callback) callback(langs);
                                return Promise.resolve(langs);
                            },
                            getUILanguage: function() {
                                return navigator.language || "en-US";
                            },
                            detectLanguage: function(text, callback) {
                                const res = { isReliable: true, languages: [{ language: "en", percentage: 100 }] };
                                if (callback) callback(res);
                                return Promise.resolve(res);
                            }
                        },
                        extension: {
                            getURL: function(path) {
                                return contextObj.runtime.getURL(path);
                            },
                            getBackgroundPage: function(callback) {
                                return contextObj.runtime.getBackgroundPage(callback);
                            },
                            getViews: function(fetchProperties) {
                                return contextObj.runtime.getViews(fetchProperties);
                            },
                            isAllowedIncognitoAccess: function(callback) {
                                const p = bridgeCall("extension.isAllowedIncognitoAccess", []);
                                if (callback) p.then(callback);
                                return p;
                            },
                            isAllowedFileSchemeAccess: function(callback) {
                                const p = bridgeCall("extension.isAllowedFileSchemeAccess", []);
                                if (callback) p.then(callback);
                                return p;
                            },
                            sendMessage: function(msg, cb) {
                                return contextObj.runtime.sendMessage(msg, cb);
                            },
                            connect: function(info) {
                                return contextObj.runtime.connect(info);
                            },
                            inIncognitoContext: false
                        },
                        webNavigation: {
                            getFrame: makeAsyncApi("webNavigation.getFrame"),
                            getAllFrames: makeAsyncApi("webNavigation.getAllFrames"),
                            onCompleted: createEvent(contextExtId, "webNavigation.onCompleted"),
                            onHistoryStateUpdated: createEvent(contextExtId, "webNavigation.onHistoryStateUpdated"),
                            onBeforeNavigate: createEvent(contextExtId, "webNavigation.onBeforeNavigate"),
                            onCommitted: createEvent(contextExtId, "webNavigation.onCommitted"),
                            onDOMContentLoaded: createEvent(contextExtId, "webNavigation.onDOMContentLoaded"),
                            onErrorOccurred: createEvent(contextExtId, "webNavigation.onErrorOccurred"),
                            onCreatedNavigationTarget: createEvent(contextExtId, "webNavigation.onCreatedNavigationTarget"),
                            onReferenceFragmentUpdated: createEvent(contextExtId, "webNavigation.onReferenceFragmentUpdated"),
                            onTabReplaced: createEvent(contextExtId, "webNavigation.onTabReplaced")
                        },
                        declarativeContent: {
                            onPageChanged: createEvent(contextExtId, "declarativeContent.onPageChanged"),
                            ShowPageAction: function() { throw new Error("declarativeContent actions are not implemented on Android WebView"); },
                            PageStateMatcher: function() { throw new Error("declarativeContent matchers are not implemented on Android WebView"); }
                        },
                        identity: {
                            getAuthToken: makeAsyncApi("identity.getAuthToken"),
                            getProfileUserInfo: makeAsyncApi("identity.getProfileUserInfo"),
                            getRedirectURL: function(path) {
                                const cleanPath = path ? String(path).replace(/^\/+/, "") : "";
                                return "https://" + contextExtId.toLowerCase() + ".chromiumapp.org/" + cleanPath;
                            },
                            launchWebAuthFlow: makeAsyncApi("identity.launchWebAuthFlow"),
                            removeCachedAuthToken: makeAsyncApi("identity.removeCachedAuthToken"),
                            clearAllCachedAuthTokens: makeAsyncApi("identity.clearAllCachedAuthTokens"),
                            onSignInChanged: createEvent(contextExtId, "identity.onSignInChanged")
                        },
                        desktopCapture: {
                            chooseDesktopMedia: function(sources, targetTab, callback) {
                                const finalCb = typeof targetTab === "function" ? targetTab : callback;
                                const p = bridgeCall("desktopCapture.chooseDesktopMedia", [sources]);
                                if (finalCb) p.then(streamId => finalCb(streamId));
                                return p;
                            },
                            cancelChooseDesktopMedia: makeAsyncApi("desktopCapture.cancelChooseDesktopMedia")
                        },
                        debugger: {
                            attach: makeAsyncApi("debugger.attach"),
                            detach: makeAsyncApi("debugger.detach"),
                            sendCommand: makeAsyncApi("debugger.sendCommand"),
                            getTargets: makeAsyncApi("debugger.getTargets"),
                            onEvent: createEvent(contextExtId, "debugger.onEvent"),
                            onDetach: createEvent(contextExtId, "debugger.onDetach")
                        },
                        devtools: {
                            inspectedWindow: {
                                tabId: null,
                                eval: makeAsyncApi("devtools.inspectedWindow.eval"),
                                reload: makeAsyncApi("devtools.inspectedWindow.reload")
                            },
                            network: {
                                getHAR: makeAsyncApi("devtools.network.getHAR"),
                                onRequestFinished: createEvent(contextExtId, "devtools.network.onRequestFinished")
                            },
                            panels: {
                                create: makeAsyncApi("devtools.panels.create"),
                                elements: { createSidebarPane: makeAsyncApi("devtools.panels.elements.createSidebarPane") }
                            }
                        },
                        proxy: {
                            settings: {
                                get: makeAsyncApi("proxy.settings.get"),
                                set: makeAsyncApi("proxy.settings.set"),
                                clear: makeAsyncApi("proxy.settings.clear"),
                                onChange: createEvent(contextExtId, "proxy.settings.onChange")
                            },
                            onProxyError: createEvent(contextExtId, "proxy.onProxyError")
                        },
                        privacy: (function() {
                            const mkSetting = function(path) {
                                return {
                                    get: makeAsyncApi(path + ".get"),
                                    set: makeAsyncApi(path + ".set"),
                                    clear: makeAsyncApi(path + ".clear"),
                                    onChange: createEvent(contextExtId, path + ".onChange")
                                };
                            };
                            return {
                                network: {
                                    networkPredictionEnabled: mkSetting("privacy.network.networkPredictionEnabled"),
                                    webRTCIPHandlingPolicy: mkSetting("privacy.network.webRTCIPHandlingPolicy")
                                },
                                services: {
                                    alternateErrorPagesEnabled: mkSetting("privacy.services.alternateErrorPagesEnabled"),
                                    autofillEnabled: mkSetting("privacy.services.autofillEnabled"),
                                    autofillAddressEnabled: mkSetting("privacy.services.autofillAddressEnabled"),
                                    autofillCreditCardEnabled: mkSetting("privacy.services.autofillCreditCardEnabled"),
                                    passwordSavingEnabled: mkSetting("privacy.services.passwordSavingEnabled"),
                                    safeBrowsingEnabled: mkSetting("privacy.services.safeBrowsingEnabled"),
                                    safeBrowsingExtendedReportingEnabled: mkSetting("privacy.services.safeBrowsingExtendedReportingEnabled"),
                                    searchSuggestEnabled: mkSetting("privacy.services.searchSuggestEnabled"),
                                    spellingServiceEnabled: mkSetting("privacy.services.spellingServiceEnabled"),
                                    translationServiceEnabled: mkSetting("privacy.services.translationServiceEnabled")
                                },
                                websites: {
                                    thirdPartyCookiesAllowed: mkSetting("privacy.websites.thirdPartyCookiesAllowed"),
                                    hyperlinkAuditingEnabled: mkSetting("privacy.websites.hyperlinkAuditingEnabled"),
                                    referrersEnabled: mkSetting("privacy.websites.referrersEnabled"),
                                    protectedContentEnabled: mkSetting("privacy.websites.protectedContentEnabled"),
                                    doNotTrackEnabled: mkSetting("privacy.websites.doNotTrackEnabled")
                                }
                            };
                        })(),
                        contentSettings: (function() {
                            const cs = {};
                            ["cookies", "images", "javascript", "location", "plugins", "popups", "notifications", "fullscreen", "mouselock", "microphone", "camera", "unsandboxedPlugins", "automaticDownloads"].forEach(function(ct) {
                                cs[ct] = {
                                    get: makeAsyncApi("contentSettings." + ct + ".get"),
                                    set: makeAsyncApi("contentSettings." + ct + ".set"),
                                    clear: makeAsyncApi("contentSettings." + ct + ".clear"),
                                    getResourceIdentifiers: makeAsyncApi("contentSettings." + ct + ".getResourceIdentifiers"),
                                    onChange: createEvent(contextExtId, "contentSettings." + ct + ".onChange")
                                };
                            });
                            return cs;
                        })(),
                        fontSettings: {
                            getFont: makeAsyncApi("fontSettings.getFont"),
                            setFont: makeAsyncApi("fontSettings.setFont"),
                            clearFont: makeAsyncApi("fontSettings.clearFont"),
                            getFontList: makeAsyncApi("fontSettings.getFontList"),
                            getDefaultFontSize: makeAsyncApi("fontSettings.getDefaultFontSize"),
                            setDefaultFontSize: makeAsyncApi("fontSettings.setDefaultFontSize"),
                            clearDefaultFontSize: makeAsyncApi("fontSettings.clearDefaultFontSize"),
                            getDefaultFixedFontSize: makeAsyncApi("fontSettings.getDefaultFixedFontSize"),
                            setDefaultFixedFontSize: makeAsyncApi("fontSettings.setDefaultFixedFontSize"),
                            clearDefaultFixedFontSize: makeAsyncApi("fontSettings.clearDefaultFixedFontSize"),
                            getMinimumFontSize: makeAsyncApi("fontSettings.getMinimumFontSize"),
                            setMinimumFontSize: makeAsyncApi("fontSettings.setMinimumFontSize"),
                            clearMinimumFontSize: makeAsyncApi("fontSettings.clearMinimumFontSize"),
                            onFontChanged: createEvent(contextExtId, "fontSettings.onFontChanged"),
                            onDefaultFontSizeChanged: createEvent(contextExtId, "fontSettings.onDefaultFontSizeChanged"),
                            onDefaultFixedFontSizeChanged: createEvent(contextExtId, "fontSettings.onDefaultFixedFontSizeChanged"),
                            onMinimumFontSizeChanged: createEvent(contextExtId, "fontSettings.onMinimumFontSizeChanged")
                        },
                        power: {
                            requestKeepAwake: makeAsyncApi("power.requestKeepAwake"),
                            releaseKeepAwake: makeAsyncApi("power.releaseKeepAwake")
                        },
                        gcm: {
                            register: makeAsyncApi("gcm.register"),
                            unregister: makeAsyncApi("gcm.unregister"),
                            send: makeAsyncApi("gcm.send"),
                            onMessage: createEvent(contextExtId, "gcm.onMessage"),
                            onMessagesDeleted: createEvent(contextExtId, "gcm.onMessagesDeleted"),
                            onSendError: createEvent(contextExtId, "gcm.onSendError")
                        },
                        instanceID: {
                            getID: makeAsyncApi("instanceID.getID"),
                            getToken: makeAsyncApi("instanceID.getToken"),
                            deleteToken: makeAsyncApi("instanceID.deleteToken"),
                            deleteID: makeAsyncApi("instanceID.deleteID")
                        },
                        browsingData: {
                            remove: makeAsyncApi("browsingData.remove"),
                            removeCache: makeAsyncApi("browsingData.removeCache"),
                            removeCookies: makeAsyncApi("browsingData.removeCookies"),
                            removeHistory: makeAsyncApi("browsingData.removeHistory"),
                            removeDownloads: makeAsyncApi("browsingData.removeDownloads"),
                            removeBookmarks: makeAsyncApi("browsingData.removeBookmarks"),
                            settings: makeAsyncApi("browsingData.settings")
                        },
                        offscreen: {
                            Reason: {
                                TESTING: "TESTING",
                                AUDIO_PLAYBACK: "AUDIO_PLAYBACK",
                                IFRAME_SCRIPTING: "IFRAME_SCRIPTING",
                                DOM_SCRAPING: "DOM_SCRAPING",
                                BLOBS: "BLOBS",
                                DOM_PARSER: "DOM_PARSER",
                                USER_MEDIA: "USER_MEDIA",
                                DISPLAY_MEDIA: "DISPLAY_MEDIA",
                                WEB_RTC: "WEB_RTC",
                                CLIPBOARD: "CLIPBOARD",
                                LOCAL_STORAGE: "LOCAL_STORAGE",
                                WORKERS: "WORKERS",
                                BATTERY_STATUS: "BATTERY_STATUS",
                                MATCH_MEDIA: "MATCH_MEDIA",
                                GEOLOCATION: "GEOLOCATION"
                            },
                            createDocument: makeAsyncApi("offscreen.createDocument"),
                            closeDocument: makeAsyncApi("offscreen.closeDocument"),
                            hasDocument: makeAsyncApi("offscreen.hasDocument")
                        },
                        userScripts: {
                            register: makeAsyncApi("userScripts.register"),
                            unregister: makeAsyncApi("userScripts.unregister"),
                            getScripts: makeAsyncApi("userScripts.getScripts"),
                            execute: makeAsyncApi("userScripts.execute"),
                            configureWorld: makeAsyncApi("userScripts.configureWorld"),
                            getWorldConfigurations: makeAsyncApi("userScripts.getWorldConfigurations"),
                            resetWorldConfiguration: makeAsyncApi("userScripts.resetWorldConfiguration")
                        }
                    };

                    const _missingEventCache = {};
                    const _ignoredProxyProps = {
                        __esModule: true, default: true, then: true, catch: true,
                        finally: true, toJSON: true, valueOf: true, toString: true,
                        constructor: true, prototype: true, nodeType: true, "\u0024\u0024typeof": true
                    };
                    const _wrapNamespaceEvents = function(obj, prefix) {
                        if (!obj || typeof obj !== "object" || typeof Proxy === "undefined") return obj;
                        Object.keys(obj).forEach(function(k) {
                            const v = obj[k];
                            if (v && typeof v === "object" && !Array.isArray(v) && typeof v.addListener !== "function") {
                                obj[k] = _wrapNamespaceEvents(v, prefix ? (prefix + "." + k) : k);
                            }
                        });
                        return new Proxy(obj, {
                            get: function(target, prop) {
                                if (prop in target && target[prop] !== undefined) return target[prop];
                                if (typeof prop !== "string" || _ignoredProxyProps[prop]) return target[prop];
                                const fullPath = prefix ? (prefix + "." + prop) : prop;
                                if (/^on[A-Z]/.test(prop)) {
                                    if (!_missingEventCache[fullPath]) {
                                        _missingEventCache[fullPath] = createEvent(contextExtId, fullPath);
                                        try { console.warn("[EXT_EVENT_SHIM] Synthesized missing event:", fullPath); } catch (_) {}
                                    }
                                    return _missingEventCache[fullPath];
                                }
                                return target[prop];
                            }
                        });
                    };

                    return _wrapNamespaceEvents(contextObj, "");
                };

                window._swiftExtensionContexts = window._swiftExtensionContexts || {};
                const extContext = window._swiftExtensionContexts[extId] || window._swiftGetExtensionContext(extId);
                window._swiftExtensionContexts[extId] = extContext;
                // Both namespaces point to the exact same extension capability object.
                // This keeps promise-based Chrome APIs and browser.* compatibility on one backend.
                window.browser = extContext;
                window.chrome = extContext;
                if (typeof self !== 'undefined') {
                    self.browser = extContext;
                    self.chrome = extContext;
                }

                window._ports = window._ports || {};

                window._extPortMessage = function(channelId, msg) {
                    const port = window._ports[channelId];
                    if (port) {
                        port.onMessage.listeners.slice().forEach(cb => {
                            try { cb(msg, port); } catch(e) { console.error("Port onMessage listener error", e); }
                        });
                    }
                };

                window._extPortDisconnect = function(channelId) {
                    const port = window._ports[channelId];
                    if (port) {
                        delete window._ports[channelId];
                        port.onDisconnect.listeners.slice().forEach(cb => {
                            try { cb(port); } catch(e) { console.error("Port onDisconnect listener error", e); }
                        });
                    }
                };

                window._extPortConnect = function(channelId, portName, senderInfo) {
                    const sender = (senderInfo && typeof senderInfo === "object")
                        ? senderInfo
                        : { id: senderInfo, extensionId: senderInfo };
                    const port = {
                        name: portName,
                        sender: sender,
                        disconnect: function() {
                            if (window._ports) delete window._ports[channelId];
                            window._orionPostMessage("runtime.portDisconnect", [channelId], "dis_" + Date.now(), extId);
                        },
                        onDisconnect: {
                            listeners: [],
                            addListener: function(cb) { if (typeof cb === "function" && !this.listeners.includes(cb)) this.listeners.push(cb); },
                            removeListener: function(cb) { this.listeners = this.listeners.filter(l => l !== cb); },
                            hasListener: function(cb) { return this.listeners.includes(cb); },
                            hasListeners: function() { return this.listeners.length > 0; }
                        },
                        onMessage: {
                            listeners: [],
                            addListener: function(cb) { if (typeof cb === "function" && !this.listeners.includes(cb)) this.listeners.push(cb); },
                            removeListener: function(cb) { this.listeners = this.listeners.filter(l => l !== cb); },
                            hasListener: function(cb) { return this.listeners.includes(cb); },
                            hasListeners: function() { return this.listeners.length > 0; }
                        },
                        postMessage: function(msg) {
                            window._orionPostMessage("runtime.portPostMessage", [channelId, msg], "msg_" + Date.now(), extId);
                        }
                    };
                    window._ports[channelId] = port;

                    const extEvents = window._swiftExtensionEvents[extId]
                        || window._swiftExtensionEvents[String(extId || "").toLowerCase()]
                        || {};
                    const dedicated = sender && sender.contextType === "USER_SCRIPT";
                    const isExternal = sender && sender.id && String(sender.id).toLowerCase() !== String(extId).toLowerCase();
                    const eventKey = dedicated
                        ? "runtime.onUserScriptConnect"
                        : (isExternal ? "runtime.onConnectExternal" : "runtime.onConnect");
                    const connListeners = extEvents[eventKey] || [];
                    connListeners.slice().forEach(cb => {
                        try { cb(port); } catch(e) { console.error("runtime.onConnect listener error", e); }
                    });
                };

                window._extOnMessage = function(targetExtId, message, sender, callbackId) {
                    const resolvedId = targetExtId || extId;
                    if (message && message.type === "EVENT_DISPATCH") {
                        const eventName = message.eventName;
                        const data = message.data || {};
                        window._swiftDispatchEvent(resolvedId, eventName, data);
                        return;
                    }
                    const extEvents = window._swiftExtensionEvents[resolvedId]
                        || window._swiftExtensionEvents[String(resolvedId || "").toLowerCase()]
                        || {};
                    const dedicated = sender && sender.contextType === "USER_SCRIPT";
                    const isExternal = sender && sender.id && String(sender.id).toLowerCase() !== String(resolvedId).toLowerCase();
                    const eventKey = dedicated
                        ? "runtime.onUserScriptMessage"
                        : (isExternal ? "runtime.onMessageExternal" : "runtime.onMessage");
                    const listeners = extEvents[eventKey] || [];
                    let responseSent = false;
                    let keepaliveHandle = null;
                    const endKeepalive = function() {
                        if (keepaliveHandle && window._isServiceWorkerContext) {
                            const h = keepaliveHandle;
                            keepaliveHandle = null;
                            try {
                                window._orionPostMessage("runtime.keepalive", ["endMessageResponse", h], "ka_" + Date.now(), resolvedId);
                            } catch (_) {}
                        }
                    };
                    const sendResponse = function(resp) {
                        if (responseSent) return;
                        responseSent = true;
                        endKeepalive();
                        if (callbackId) {
                            try {
                                window._orionPostMessage("runtime.response", [callbackId, resp], "resp_" + Date.now(), resolvedId);
                            } catch(e) {
                                console.error("sendResponse error: ", e);
                            }
                        }
                    };
                    let asyncPending = false;
                    let explicitAsyncTrue = false;
                    let pendingAsyncPromises = 0;
                    listeners.slice().forEach(cb => {
                        try {
                            const res = cb(message, sender, sendResponse);
                            if (res === true) {
                                asyncPending = true;
                                explicitAsyncTrue = true;
                                if (window._isServiceWorkerContext && callbackId && !responseSent && !keepaliveHandle) {
                                    keepaliveHandle = "msg_" + callbackId;
                                    try {
                                        window._orionPostMessage("runtime.keepalive", ["startMessageResponse", keepaliveHandle, 30000], "ka_" + Date.now(), resolvedId);
                                    } catch (_) {}
                                }
                            } else if (res && typeof res.then === "function") {
                                asyncPending = true;
                                pendingAsyncPromises++;
                                if (window._isServiceWorkerContext && callbackId && !responseSent && !keepaliveHandle) {
                                    keepaliveHandle = "msg_" + callbackId;
                                    try {
                                        window._orionPostMessage("runtime.keepalive", ["startMessageResponse", keepaliveHandle, 30000], "ka_" + Date.now(), resolvedId);
                                    } catch (_) {}
                                }
                                res.then(val => {
                                    pendingAsyncPromises = Math.max(0, pendingAsyncPromises - 1);
                                    if (!responseSent && (val !== undefined || (!explicitAsyncTrue && pendingAsyncPromises === 0))) {
                                        sendResponse(val !== undefined ? val : null);
                                    }
                                }).catch(err => {
                                    pendingAsyncPromises = Math.max(0, pendingAsyncPromises - 1);
                                    if (!responseSent && !explicitAsyncTrue && pendingAsyncPromises === 0 && callbackId) {
                                        sendResponse(null);
                                    } else if (!responseSent && pendingAsyncPromises === 0) {
                                        endKeepalive();
                                    }
                                    console.error("Async runtime.onMessage listener rejected:", err);
                                });
                            }
                        } catch(e) {
                            console.error("runtime.onMessage listener error:", e);
                        }
                    });
                    if (callbackId && !responseSent && !asyncPending) {
                        if (listeners.length > 0) {
                            sendResponse(null);
                            return "HANDLED";
                        }
                        return "NO_LISTENER";
                    }
                    return asyncPending ? "ASYNC" : (listeners.length > 0 ? "HANDLED" : "NO_LISTENER");
                };

                // Rewrite chrome-extension://<id>/... and swift-extension://<id>/... to the
                // synthetic WebView origin so fetch(chrome.runtime.getURL(...)) and XHR work
                // across MV2 background pages, popups, options, side panels, and content scripts.
                // On extension origins, also bridge external http(s):// fetches via runtime.fetch
                // when host_permissions allow CORS bypass (with transparent fallback to native fetch).
                if (!window.__orionFetchRewritten) {
                    window.__orionFetchRewritten = true;
                    const __rewriteExtensionSchemeUrl = function(inputUrl) {
                        if (typeof inputUrl !== "string") return inputUrl;
                        if (inputUrl.indexOf("chrome-extension://") === 0) {
                            const slashIdx = inputUrl.indexOf("/", 19);
                            const targetId = (slashIdx > 19 ? inputUrl.substring(19, slashIdx) : inputUrl.substring(19)).toLowerCase();
                            const rest = slashIdx > 19 ? inputUrl.substring(slashIdx) : "/";
                            return "https://" + targetId + ".extension.orion.invalid" + rest;
                        }
                        if (inputUrl.indexOf("swift-extension://") === 0) {
                            const slashIdx = inputUrl.indexOf("/", 18);
                            const targetId = (slashIdx > 18 ? inputUrl.substring(18, slashIdx) : inputUrl.substring(18)).toLowerCase();
                            const rest = slashIdx > 18 ? inputUrl.substring(slashIdx) : "/";
                            return "https://" + targetId + ".extension.orion.invalid" + rest;
                        }
                        return inputUrl;
                    };
                    if (typeof window.fetch === "function") {
                        const __origFetch = window.fetch.bind(window);
                        const __isExtHostOrigin = (typeof location !== "undefined" &&
                            location.hostname &&
                            location.hostname.endsWith(".extension.orion.invalid"));
                        window.fetch = function(resource, init) {
                            const rawUrl = (typeof resource === "string")
                                ? resource
                                : (resource && typeof resource.url === "string" ? resource.url : "");
                            const rewritten = __rewriteExtensionSchemeUrl(rawUrl);
                            if (rewritten !== rawUrl) {
                                if (typeof resource === "string") return __origFetch(rewritten, init);
                                return __origFetch(new Request(rewritten, resource), init);
                            }
                            if (__isExtHostOrigin &&
                                typeof window._orionPrivilegedFetch === "function" &&
                                (rawUrl.indexOf("https://") === 0 || rawUrl.indexOf("http://") === 0) &&
                                rawUrl.indexOf(".extension.orion.invalid") === -1) {
                                return window._orionPrivilegedFetch(rawUrl, resource, init, extId)
                                    .catch(function(err) {
                                        const msg = err && err.message ? String(err.message) : String(err || "");
                                        if (msg.indexOf("CORS_HOST_PERMISSION_DENIED") !== -1) {
                                            return __origFetch(resource, init);
                                        }
                                        throw err;
                                    });
                            }
                            return __origFetch(resource, init);
                        };
                    }
                    if (window.XMLHttpRequest && window.XMLHttpRequest.prototype && window.XMLHttpRequest.prototype.open) {
                        const __origXhrOpen = window.XMLHttpRequest.prototype.open;
                        window.XMLHttpRequest.prototype.open = function(method, url) {
                            const args = Array.prototype.slice.call(arguments);
                            if (typeof url === "string") args[1] = __rewriteExtensionSchemeUrl(url);
                            return __origXhrOpen.apply(this, args);
                        };
                    }
                }
            })();
        """.trimIndent()
    }
}
