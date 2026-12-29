package com.swift.browser.extensionengine

import org.json.JSONArray
import org.json.JSONObject

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
/**
 * Canonical Router for JavaScript Extension Bridge API calls.
 * Routes raw JS calls safely to canonical adapter implementations.
 */
class ExtensionJsBridgeRouter(
    private val registry: ExtensionRegistry,
    private val permissionAdapter: ExtensionPermissionAdapter,
    private val storageBackend: ExtensionStorageBackend,
    private val messageBus: MessageBus,
    private val eventManager: EventManager,
    private val tabsAdapter: ExtensionTabsAdapter,
    private val windowsAdapter: ExtensionWindowsAdapter,
    private val tabGroupsAdapter: ExtensionTabGroupsAdapter,
    private val sessionsAdapter: ExtensionSessionsAdapter,
    private val cookieAdapter: ExtensionCookieAdapter,
    private val bookmarksAdapter: ExtensionBookmarksAdapter,
    private val historyAdapter: ExtensionHistoryAdapter,
    private val downloadsAdapter: ExtensionDownloadsAdapter,
    private val dnrAdapter: ExtensionDnrAdapter,
    val webRequestAdapter: ExtensionWebRequestAdapter,
    private val scriptingAdapter: ExtensionScriptingAdapter,
    private val actionAdapter: ExtensionActionAdapter,
    private val contextMenusAdapter: ExtensionContextMenusAdapter,
    private val commandsAdapter: ExtensionCommandsAdapter,
    private val omniboxAdapter: ExtensionOmniboxAdapter,
    private val sidePanelAdapter: ExtensionSidePanelAdapter,
    private val managementAdapter: ExtensionManagementAdapter,
    private val topSitesAdapter: ExtensionTopSitesAdapter,
    private val idleAdapter: ExtensionIdleAdapter,
    private val ttsAdapter: ExtensionTtsAdapter,
    private val searchAdapter: ExtensionSearchAdapter,
    private val alarmsAdapter: ExtensionAlarmsAdapter,
    private val systemAdapter: ExtensionSystemAdapter,
    private val notificationsAdapter: ExtensionNotificationsAdapter,
    private val browsingDataAdapter: ExtensionBrowsingDataAdapter? = null,
    private val context: android.content.Context? = null,
    private val delegate: BrowserDelegate? = null,
    val webNavigationAdapter: ExtensionWebNavigationAdapter = ExtensionWebNavigationAdapter(permissionAdapter, registry, eventManager),
    private val i18nAdapter: ExtensionI18nAdapter? = null,
    private val privacyAdapter: ExtensionPrivacyAdapter? = null,
    private val contentSettingsAdapter: ExtensionContentSettingsAdapter? = null,
    private val offscreenAdapter: ExtensionOffscreenAdapter? = null,
    private val userScriptsAdapter: ExtensionUserScriptsAdapter? = null,
    private val powerAdapter: ExtensionPowerAdapter? = null,
    private val debuggerAdapter: com.swift.browser.extensionengine.chromedebugger.ChromeDebuggerAdapter? = null,
    private val serviceWorkerRegistry: ServiceWorkerRegistry? = null,
    private val onReloadRequested: ((String) -> Unit)? = null,
    private val proxyAdapter: ExtensionProxyAdapter? = null,
    private val fontSettingsAdapter: ExtensionFontSettingsAdapter? = null
) {
    private val webViewIdbProxy: WebViewIndexedDbProxy by lazy {
        WebViewIndexedDbProxy.getInstance(appCtx)
    }

    private val indexedDbStore: ExtensionIndexedDbStore by lazy {
        ExtensionIndexedDbStore.getInstance(appCtx)
    }

    private val cacheStore: ExtensionCacheStore by lazy {
        ExtensionCacheStore.getInstance(appCtx)
    }

    private val appCtx: android.content.Context by lazy {
        context?.applicationContext ?: run {
            val resolved = try {
                val at = Class.forName("android.app.ActivityThread")
                at.getMethod("currentApplication").invoke(null) as? android.content.Context
            } catch (_: Throwable) {
                null
            }
            resolved?.applicationContext
                ?: error("ExtensionJsBridgeRouter requires a valid Android Context")
        }
    }
    private val resolvedPermissionManager: PermissionManager by lazy { PermissionManager(appCtx, permissionAdapter) }
    private val resolvedI18nAdapter: ExtensionI18nAdapter by lazy { i18nAdapter ?: ExtensionI18nAdapter(appCtx, registry) }
    private val resolvedPrivacyAdapter: ExtensionPrivacyAdapter by lazy { privacyAdapter ?: ExtensionPrivacyAdapter(appCtx, resolvedPermissionManager, registry, eventManager, tabsAdapter.tabEngine) }
    private val resolvedContentSettingsAdapter: ExtensionContentSettingsAdapter by lazy { contentSettingsAdapter ?: ExtensionContentSettingsAdapter(appCtx, resolvedPermissionManager, registry) }
    private val resolvedOffscreenAdapter: ExtensionOffscreenAdapter by lazy { offscreenAdapter ?: ExtensionOffscreenAdapter(appCtx, resolvedPermissionManager, registry) }
    private val resolvedUserScriptsAdapter: ExtensionUserScriptsAdapter by lazy {
        userScriptsAdapter ?: ExtensionUserScriptsAdapter(appCtx, resolvedPermissionManager, registry, scriptingAdapter.worldAwareScriptExecutor)
    }
    private val resolvedPowerAdapter: ExtensionPowerAdapter by lazy { powerAdapter ?: ExtensionPowerAdapter(appCtx, resolvedPermissionManager, registry) }
    private val resolvedIdentityAdapter: ExtensionIdentityAdapter by lazy { ExtensionIdentityAdapter(appCtx, resolvedPermissionManager, registry) }
    private val resolvedProxyAdapter: ExtensionProxyAdapter by lazy { proxyAdapter ?: ExtensionProxyAdapter(appCtx, resolvedPermissionManager, registry, eventManager) }
    private val resolvedFontSettingsAdapter: ExtensionFontSettingsAdapter by lazy { fontSettingsAdapter ?: ExtensionFontSettingsAdapter(appCtx, resolvedPermissionManager, registry, eventManager, tabsAdapter.tabEngine) }
    private val resolvedDesktopCaptureAdapter: ExtensionDesktopCaptureAdapter by lazy { ExtensionDesktopCaptureAdapter(appCtx, resolvedPermissionManager, registry) }
    private val resolvedDevToolsAdapter: ExtensionDevToolsAdapter by lazy { ExtensionDevToolsAdapter(appCtx, registry, tabsAdapter.tabEngine) }
    private val resolvedPlatformApisAdapter: ExtensionPlatformApisAdapter by lazy {
        ExtensionPlatformApisAdapter(appCtx, registry, resolvedPermissionManager, eventManager)
    }
    private val resolvedSocketsAdapter: ExtensionSocketsAdapter by lazy {
        ExtensionSocketsAdapter(registry, permissionAdapter, eventManager)
    }
    private val resolvedPageCaptureAdapter: ExtensionPageCaptureAdapter by lazy {
        ExtensionPageCaptureAdapter(appCtx, registry, permissionAdapter, tabsAdapter.tabEngine)
    }
    private val resolvedAppPlatformAdapter: ExtensionAppPlatformAdapter by lazy {
        ExtensionAppPlatformAdapter(registry)
    }
    private val resolvedPrivateApisAdapter: ExtensionPrivateApisAdapter by lazy {
        ExtensionPrivateApisAdapter(appCtx, registry, eventManager, onReloadRequested)
    }
    private val resolvedNetworkingAdapter: ExtensionNetworkingAdapter by lazy {
        ExtensionNetworkingAdapter(appCtx, registry, eventManager)
    }
    private val resolvedVpnProviderAdapter: ExtensionVpnProviderAdapter by lazy {
        ExtensionVpnProviderAdapter(appCtx, registry, eventManager)
    }
    private val resolvedTabCaptureAdapter: ExtensionTabCaptureAdapter by lazy {
        ExtensionTabCaptureAdapter(registry)
    }
    private val resolvedAudioAdapter: ExtensionAudioAdapter by lazy {
        ExtensionAudioAdapter(appCtx, registry)
    }
    private val resolvedBluetoothAdapter: ExtensionBluetoothAdapter by lazy {
        ExtensionBluetoothAdapter(appCtx, registry)
    }
    private val resolvedUsbHidSerialAdapter: ExtensionUsbHidSerialAdapter by lazy {
        ExtensionUsbHidSerialAdapter(appCtx, registry)
    }
    private val resolvedDeviceMediaAdapter: ExtensionDeviceMediaAdapter by lazy {
        ExtensionDeviceMediaAdapter(appCtx, registry)
    }
    private val resolvedDebuggerAdapter: com.swift.browser.extensionengine.chromedebugger.ChromeDebuggerAdapter by lazy {
        debuggerAdapter ?: com.swift.browser.extensionengine.chromedebugger.ChromeDebuggerAdapter(
            tabEngine = tabsAdapter.tabEngine,
            registry = registry,
            permissionManager = resolvedPermissionManager,
            permissionAdapter = permissionAdapter,
            eventManager = eventManager
        )
    }

    private fun requireDirectNamespaceMethod(api: String, namespace: String) {
        val prefix = "$namespace."
        val method = api.removePrefix(prefix)
        if (!api.startsWith(prefix) || method.isBlank() || method.contains('.')) {
            throw UnsupportedOperationException("Unsupported $namespace API route: $api")
        }
    }

    private fun validateStorageRoute(api: String) {
        val parts = api.split('.')
        val areas = setOf("local", "sync", "session", "managed")
        val methods = setOf("get", "set", "remove", "clear", "getBytesInUse", "getKeys", "setAccessLevel", "getAccessLevel")
        val valid = when (parts.size) {
            2 -> parts[0] == "storage" && parts[1] in methods
            3 -> parts[0] == "storage" && parts[1] in areas && parts[2] in methods
            else -> false
        }
        if (!valid) throw UnsupportedOperationException("Unsupported storage API route: $api")
    }

    private fun validateSystemRoute(api: String) {
        val supported = setOf("system.cpu.getInfo", "system.memory.getInfo", "system.storage.getInfo", "system.display.getInfo")
        if (api !in supported) throw UnsupportedOperationException("Unsupported system API route: $api")
    }

    private fun validateSettingRoute(api: String, namespace: String, allowedTypes: Set<String>, methods: Set<String>) {
        val prefix = "$namespace."
        if (!api.startsWith(prefix)) throw UnsupportedOperationException("Unsupported $namespace API route: $api")
        val parts = api.removePrefix(prefix).split('.')
        if (parts.size < 2 || parts.last() !in methods) {
            throw UnsupportedOperationException("Unsupported $namespace API route: $api")
        }
        val contentType = parts.dropLast(1).joinToString(".")
        if (contentType !in allowedTypes) {
            throw UnsupportedOperationException("Unsupported $namespace setting '$contentType'; no state was changed")
        }
    }

    private fun verifyApiPermission(extensionId: String, requiredPermission: String) {
        val ext = registry.getExtension(extensionId)
            ?: throw SecurityException("SecurityError: Extension $extensionId not found")
        if (!registry.isExtensionEnabled(extensionId)) {
            throw SecurityException("SecurityError: Extension $extensionId is disabled")
        }
        val reqClean = requiredPermission.trim().lowercase()
        if (reqClean == "storage" || reqClean == "runtime" || reqClean == "tabs" || reqClean == "activetab") {
            if (permissionAdapter.getPermissionDecision(extensionId, reqClean) == "BLOCK") {
                throw SecurityException("SecurityError: Extension permission '$requiredPermission' is blocked by user.")
            }
            return
        }
        if (reqClean == "sidepanel" && ext.sidePanelPath.isNotBlank()) {
            if (permissionAdapter.getPermissionDecision(extensionId, reqClean) == "BLOCK") {
                throw SecurityException("SecurityError: Extension permission 'sidePanel' is blocked by user.")
            }
            return
        }
        if (reqClean == "action" && (ext.actionSpec.hasAction || ext.popupPath.isNotBlank() || ext.actionPopup.isNotBlank())) {
            if (permissionAdapter.getPermissionDecision(extensionId, reqClean) == "BLOCK") {
                throw SecurityException("SecurityError: Extension permission 'action' is blocked by user.")
            }
            return
        }

        if (reqClean == "webrequest") {
            val wrPerms = listOf("webRequest", "webRequestBlocking", "webRequestAuthProvider")
            if (wrPerms.any { permissionAdapter.hasApiPermission(extensionId, it) }) return
            throw SecurityException("SecurityError: Extension does not have 'webRequest' permission.")
        }

        if (reqClean == "declarativenetrequest") {
            val dnrPerms = listOf(
                "declarativeNetRequest",
                "declarativeNetRequestWithHostAccess",
                "declarativeNetRequestFeedback"
            )
            if (dnrPerms.any { permissionAdapter.hasApiPermission(extensionId, it) }) return
            throw SecurityException("SecurityError: Extension does not have 'declarativeNetRequest' permission.")
        }

        if (!permissionAdapter.hasApiPermission(extensionId, requiredPermission)) {
            throw SecurityException("SecurityError: Extension does not have '$requiredPermission' permission.")
        }
    }

    suspend fun handleCall(
        sender: ExtensionSender,
        api: String,
        args: JSONArray,
        isPrivate: Boolean = false,
        privateSessionId: String? = null,
        browserDelegate: BrowserDelegate? = null
    ): Any? {
        val extId = sender.extensionId
        if (api.startsWith("default.")) {
            return handleCall(
                sender = sender,
                api = api.removePrefix("default."),
                args = args,
                isPrivate = isPrivate,
                privateSessionId = privateSessionId,
                browserDelegate = browserDelegate
            )
        }

        // Verify private mode access if in private session
        if (isPrivate && !permissionAdapter.isAllowedInPrivate(extId)) {
            throw SecurityException("SecurityError: Extension $extId is not allowed in private mode.")
        }

        return when {
            // Canonical Android SQLite-backed IndexedDB & Cache API host bridges for headless :v8worker
            api.startsWith("indexeddb.") -> handleIndexedDbHost(extId, api.removePrefix("indexeddb."), args)
            api.startsWith("caches.") -> handleCachesHost(extId, api.removePrefix("caches."), args)

            // Unified Chromium BoringSSL SubtleCrypto host bridge for headless :v8worker (all 12 W3C methods)
            api.startsWith("runtime.crypto.") -> handleSubtleCryptoHost(extId, api.removePrefix("runtime.crypto."), args)

            // Storage API
            api.startsWith("storage.") -> {
                validateStorageRoute(api)
                verifyApiPermission(extId, "storage")
                val route = ApiArgNormalizer.resolveStorageRoute(api, args)
                val area = route.area
                val argIdx = route.payloadIndex
                when {
                    api.endsWith(".get") -> storageBackend.get(extId, area, args.opt(argIdx), isPrivate, privateSessionId)
                    api.endsWith(".set") -> {
                        val items = args.optJSONObject(argIdx) ?: JSONObject()
                        storageBackend.set(extId, area, items, isPrivate, privateSessionId)
                        null
                    }
                    api.endsWith(".remove") -> {
                        val keysList = ApiArgNormalizer.toStringList(args.opt(argIdx))
                        storageBackend.remove(extId, area, keysList, isPrivate, privateSessionId)
                        null
                    }
                    api.endsWith(".clear") -> {
                        storageBackend.clear(extId, area, isPrivate, privateSessionId)
                        null
                    }
                    api.endsWith(".getBytesInUse") -> {
                        storageBackend.getBytesInUse(extId, area, args.opt(argIdx), isPrivate, privateSessionId)
                    }
                    api.endsWith(".getKeys") -> {
                        JSONArray(storageBackend.getKeys(extId, area, isPrivate, privateSessionId))
                    }
                    api.endsWith(".setAccessLevel") -> {
                        val level = args.optString(argIdx, "TRUSTED_AND_UNTRUSTED_CONTEXTS")
                        storageBackend.setAccessLevel(extId, area, level)
                        null
                    }
                    api.endsWith(".getAccessLevel") -> {
                        storageBackend.getAccessLevel(extId, area)
                    }
                    else -> throw IllegalArgumentException("Unsupported storage operation: $api")
                }
            }

            // Tabs API
            api == "tabs.get" -> tabsAdapter.getTab(sender, args.opt(0))
            api == "tabs.query" -> tabsAdapter.queryTabs(sender, args.optJSONObject(0) ?: JSONObject())
            api == "tabs.create" -> tabsAdapter.createTab(sender, args.optJSONObject(0) ?: JSONObject())
            api == "tabs.remove" -> {
                val ids = args.opt(0)
                val targets = if (ids is JSONArray) {
                    buildList {
                        for (i in 0 until ids.length()) add(ids.opt(i))
                    }
                } else {
                    listOf(ids)
                }
                tabsAdapter.removeTabs(sender, targets)
            }
            api == "tabs.reload" -> {
                tabsAdapter.reloadTab(sender, args.opt(0))
                null
            }
            api == "tabs.update" -> tabsAdapter.updateTab(sender, args.opt(0), args.optJSONObject(1) ?: JSONObject())
            api == "tabs.duplicate" -> tabsAdapter.duplicateTab(sender, args.opt(0))
            api == "tabs.move" -> {
                val ids = args.opt(0)
                val moveProperties = args.optJSONObject(1) ?: JSONObject()
                if (ids is JSONArray) {
                    val list = mutableListOf<Any>()
                    for (i in 0 until ids.length()) list.add(ids.get(i))
                    tabsAdapter.moveTabs(sender, list, moveProperties)
                } else {
                    tabsAdapter.moveTab(sender, ids, moveProperties)
                }
            }
            api == "tabs.highlight" -> tabsAdapter.highlight(sender, args.optJSONObject(0) ?: JSONObject())
            api == "tabs.detectLanguage" -> tabsAdapter.detectLanguage(sender, if (args.length() > 0) args.optInt(0) else null)
            api == "tabs.discard" -> tabsAdapter.discard(sender, if (args.length() > 0) args.optInt(0) else null)
            api == "tabs.getZoomSettings" -> tabsAdapter.getZoomSettings(sender, if (args.length() > 0) args.optInt(0) else null)
            api == "tabs.setZoomSettings" -> tabsAdapter.setZoomSettings(sender, if (args.length() > 0) args.optInt(0) else null, args.optJSONObject(1) ?: JSONObject())
            api == "tabs.getZoom" -> tabsAdapter.getZoom(sender, if (args.length() > 0) args.opt(0) else null)
            api == "tabs.setZoom" -> {
                val tabId = if (args.length() > 1) args.opt(0) else null
                val factor = if (args.length() > 1) args.optDouble(1, 1.0) else args.optDouble(0, 1.0)
                tabsAdapter.setZoom(sender, tabId, factor)
            }
            api == "tabs.group" -> tabsAdapter.group(sender, args.optJSONObject(0) ?: JSONObject())
            api == "tabs.ungroup" -> {
                val ids = args.opt(0)
                val list = mutableListOf<Int>()
                if (ids is JSONArray) {
                    for (i in 0 until ids.length()) list.add(ids.getInt(i))
                } else if (ids is Number) {
                    list.add(ids.toInt())
                }
                tabsAdapter.ungroup(sender, list)
            }
            api == "tabs.executeScript" -> {
                val tabId = if (args.opt(0) is Number) args.optInt(0) else null
                val details = (if (args.opt(0) is JSONObject) args.optJSONObject(0) else args.optJSONObject(1)) ?: JSONObject()
                val (res, err) = kotlinx.coroutines.withTimeout(20_000L) {
                    suspendCancellableCoroutine<Pair<JSONArray?, String?>> { continuation ->
                        tabsAdapter.executeScript(sender, tabId, details) { r, e ->
                            if (continuation.isActive) continuation.resume(r to e)
                        }
                    }
                }
                if (err != null) throw IllegalArgumentException(err)
                res ?: throw IllegalStateException("tabs.executeScript completed without an injection result")
            }
            api == "tabs.insertCSS" -> {
                val tabId = if (args.opt(0) is Number) args.optInt(0) else null
                val details = (if (args.opt(0) is JSONObject) args.optJSONObject(0) else args.optJSONObject(1)) ?: JSONObject()
                val (res, err) = kotlinx.coroutines.withTimeout(20_000L) {
                    suspendCancellableCoroutine<Pair<Boolean, String?>> { continuation ->
                        tabsAdapter.insertCSS(sender, tabId, details) { r, e ->
                            if (continuation.isActive) continuation.resume(r to e)
                        }
                    }
                }
                if (err != null) throw IllegalArgumentException(err)
                if (!res) throw IllegalStateException("tabs.insertCSS failed: the target frame rejected CSS injection")
                null
            }
            api == "tabs.removeCSS" -> {
                val tabId = if (args.opt(0) is Number) args.optInt(0) else null
                val details = (if (args.opt(0) is JSONObject) args.optJSONObject(0) else args.optJSONObject(1)) ?: JSONObject()
                val (res, err) = kotlinx.coroutines.withTimeout(20_000L) {
                    suspendCancellableCoroutine<Pair<Boolean, String?>> { continuation ->
                        tabsAdapter.removeCSS(sender, tabId, details) { r, e ->
                            if (continuation.isActive) continuation.resume(r to e)
                        }
                    }
                }
                if (err != null) throw IllegalArgumentException(err)
                if (!res) throw IllegalStateException("tabs.removeCSS failed: the target frame did not remove the stylesheet")
                null
            }
            api == "tabs.sendMessage" -> {
                val targetTabId = args.opt(0)
                val messageJson = buildTabMessagePayload(
                    rawMessage = args.opt(1),
                    options = args.opt(2) as? JSONObject
                )
                val callbackId = "tab_msg_${java.util.UUID.randomUUID()}"
                val deferred = kotlinx.coroutines.CompletableDeferred<Any?>()
                val noReceiverCount = java.util.concurrent.atomic.AtomicInteger(0)
                val responseListener = object : MessageListener {
                    override fun canReceiveTabMessage(targetTabId: String): Boolean = false
                    override fun canReceiveRuntimeMessage(targetExtensionId: String, sender: ExtensionSender): Boolean = false
                    override fun onMessageReceived(
                        extensionId: String,
                        senderTabId: String?,
                        message: JSONObject,
                        callbackId: String?,
                        targetTabId: String?
                    ) = Unit

                    override fun onResponseReceived(extensionId: String, cbId: String, response: Any) {
                        if (cbId == callbackId && !deferred.isCompleted) {
                            if (response is JSONObject && response.optBoolean("__orionNoReceiver", false)) {
                                noReceiverCount.incrementAndGet()
                                return
                            }
                            deferred.complete(response)
                        }
                    }
                }
                messageBus.registerListener(responseListener)
                try {
                    val targetUuid = TabIdMapper.getUuidFromString(targetTabId?.toString() ?: "")
                    if (!messageBus.hasAnyTargetForTab(targetUuid)) {
                        throw IllegalStateException("Could not establish connection. Receiving end does not exist.")
                    }
                    tabsAdapter.sendMessageToTab(sender, targetTabId, messageJson, callbackId)
                    kotlinx.coroutines.coroutineScope {
                        val noRecvWatcher = launch {
                            while (!deferred.isCompleted) {
                                if (noReceiverCount.get() > 0) {
                                    kotlinx.coroutines.delay(150L)
                                    if (!deferred.isCompleted) {
                                        deferred.completeExceptionally(
                                            IllegalStateException("Could not establish connection. Receiving end does not exist.")
                                        )
                                    }
                                    break
                                }
                                kotlinx.coroutines.delay(25L)
                            }
                        }
                        try {
                            kotlinx.coroutines.withTimeout(10_000L) { deferred.await() }
                        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                            throw IllegalStateException(
                                "tabs.sendMessage timed out: no receiver response for tab $targetTabId (request $callbackId)",
                                timeout
                            )
                        } finally {
                            noRecvWatcher.cancel()
                        }
                    }
                } finally {
                    messageBus.unregisterListener(responseListener)
                }
            }
            api == "tabs.connect" -> {
                val targetTabId = args.opt(0)
                val connectInfo = args.optJSONObject(1) ?: run {
                    val channelId = args.optString(1, "")
                    val name = args.optString(2, "")
                    val frameId = args.optInt(3, -1)
                    JSONObject().apply {
                        if (channelId.isNotBlank()) put("channelId", channelId)
                        if (name.isNotBlank()) put("name", name)
                        if (frameId >= 0) put("frameId", frameId)
                    }
                }
                tabsAdapter.connectToTab(sender, targetTabId, connectInfo).let { connection ->
                    JSONObject().apply {
                        put("channelId", connection.channelId)
                        put("name", connection.name)
                    }
                }
            }
            api == "tabs.captureVisibleTab" -> {
                val captureArgs = ApiArgNormalizer.resolveCaptureVisibleTabArgs(args)
                tabsAdapter.captureVisibleTab(sender, captureArgs.windowId, captureArgs.options)
            }
            api == "tabs.goBack" -> {
                if (!tabsAdapter.goBack(sender, args.opt(0))) throw IllegalStateException("The target tab has no back history entry")
                null
            }
            api == "tabs.goForward" -> {
                if (!tabsAdapter.goForward(sender, args.opt(0))) throw IllegalStateException("The target tab has no forward history entry")
                null
            }

            // Windows API
            api == "windows.get" -> windowsAdapter.getWindow(sender, args.optInt(0, 1), ApiArgNormalizer.resolveWindowPopulate(args, 1))
            api == "windows.getCurrent" -> windowsAdapter.getCurrentWindow(sender, ApiArgNormalizer.resolveWindowPopulate(args, 0))
            api == "windows.getLastFocused" -> windowsAdapter.getLastFocusedWindow(sender, ApiArgNormalizer.resolveWindowPopulate(args, 0))
            api == "windows.getAll" -> windowsAdapter.getAllWindows(sender, ApiArgNormalizer.resolveWindowPopulate(args, 0))
            api == "windows.create" -> windowsAdapter.createWindow(sender, args.optJSONObject(0) ?: JSONObject())
            api == "windows.update" -> windowsAdapter.updateWindow(sender, args.optInt(0, 1), args.optJSONObject(1) ?: JSONObject())
            api == "windows.remove" -> {
                windowsAdapter.removeWindow(sender, args.optInt(0, 1))
                null
            }

            // TabGroups API
            api.startsWith("tabGroups.") -> {
                requireDirectNamespaceMethod(api, "tabGroups")
                verifyApiPermission(extId, "tabGroups")
                when {
                    api.endsWith(".query") -> tabGroupsAdapter.queryGroups(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".get") -> tabGroupsAdapter.getGroup(sender, args.opt(0))
                    api.endsWith(".update") -> tabGroupsAdapter.updateGroup(sender, args.opt(0), args.optJSONObject(1) ?: JSONObject())
                    api.endsWith(".move") -> tabGroupsAdapter.moveGroup(sender, args.opt(0), args.optJSONObject(1) ?: JSONObject())
                    else -> throw IllegalArgumentException("Unsupported tabGroups API: $api")
                }
            }

            // Sessions API
            api.startsWith("sessions.") -> {
                requireDirectNamespaceMethod(api, "sessions")
                verifyApiPermission(extId, "sessions")
                when {
                    api.endsWith(".restore") -> {
                        val sessionId = if (args.length() > 0) args.optString(0, null) else null
                        sessionsAdapter.restore(sender, sessionId)
                    }
                    api.endsWith(".getDevices") -> sessionsAdapter.getDevices(sender)
                    api.endsWith(".getRecentlyClosed") -> sessionsAdapter.getRecentlyClosed(sender, args.optJSONObject(0))
                    else -> throw IllegalArgumentException("Unsupported sessions API: $api")
                }
            }

            // Scripting API
            api.startsWith("scripting.") -> {
                requireDirectNamespaceMethod(api, "scripting")
                verifyApiPermission(extId, "scripting")
                val activeContext = context ?: throw IllegalStateException("Context required for scripting API")
                val activeDelegate = browserDelegate ?: delegate
                when {
                    api.endsWith(".executeScript") -> {
                        val (scriptResult, scriptError) = kotlinx.coroutines.withTimeout(20_000L) {
                            suspendCancellableCoroutine<Pair<JSONArray?, String?>> { continuation ->
                                scriptingAdapter.executeScript(
                                    sender = sender,
                                    spec = args.optJSONObject(0) ?: JSONObject(),
                                    delegate = activeDelegate,
                                    context = activeContext,
                                    callback = { res, err ->
                                        if (continuation.isActive) continuation.resume(res to err)
                                    }
                                )
                            }
                        }
                        if (scriptError != null) throw IllegalArgumentException(scriptError)
                        scriptResult ?: throw IllegalStateException("scripting.executeScript completed without a result payload")
                    }
                    api.endsWith(".insertCSS") -> scriptingAdapter.insertCSS(sender, args.optJSONObject(0) ?: JSONObject(), activeDelegate, activeContext)
                    api.endsWith(".removeCSS") -> scriptingAdapter.removeCSS(sender, args.optJSONObject(0) ?: JSONObject(), activeDelegate, activeContext)
                    api.endsWith(".registerContentScripts") -> scriptingAdapter.registerContentScripts(sender, args.optJSONArray(0) ?: JSONArray())
                    api.endsWith(".unregisterContentScripts") -> scriptingAdapter.unregisterContentScripts(sender, ApiArgNormalizer.resolveUnregisterScriptIds(args))
                    api.endsWith(".updateContentScripts") -> scriptingAdapter.updateContentScripts(sender, args.optJSONArray(0) ?: JSONArray())
                    api.endsWith(".getRegisteredContentScripts") -> scriptingAdapter.getRegisteredContentScripts(sender)
                    else -> throw IllegalArgumentException("Unsupported scripting API: $api")
                }
            }

            // Cookies API
            api.startsWith("cookies.") -> {
                requireDirectNamespaceMethod(api, "cookies")
                verifyApiPermission(extId, "cookies")
                when {
                    api.endsWith(".get") -> cookieAdapter.get(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getAll") -> cookieAdapter.getAll(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".set") -> withContext(Dispatchers.IO) { cookieAdapter.set(sender, args.optJSONObject(0) ?: JSONObject()) }
                    api.endsWith(".remove") -> withContext(Dispatchers.IO) { cookieAdapter.remove(sender, args.optJSONObject(0) ?: JSONObject()) }
                    api.endsWith(".getAllCookieStores") -> cookieAdapter.getAllCookieStores(sender)
                    else -> throw IllegalArgumentException("Unsupported cookies API: $api")
                }
            }

            // Bookmarks API
            api.startsWith("bookmarks.") -> {
                requireDirectNamespaceMethod(api, "bookmarks")
                verifyApiPermission(extId, "bookmarks")
                when {
                    api.endsWith(".get") -> bookmarksAdapter.get(sender, args.opt(0))
                    api.endsWith(".getChildren") -> bookmarksAdapter.getChildren(sender, args.optString(0, "1"))
                    api.endsWith(".getRecent") -> bookmarksAdapter.getRecent(sender, args.optInt(0, 10))
                    api.endsWith(".getTree") -> bookmarksAdapter.getTree(sender)
                    api.endsWith(".getSubTree") -> bookmarksAdapter.getSubTree(sender, args.optString(0, "1"))
                    api.endsWith(".search") -> bookmarksAdapter.search(sender, args.opt(0))
                    api.endsWith(".create") -> bookmarksAdapter.create(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".update") -> bookmarksAdapter.update(sender, args.optString(0, ""), args.optJSONObject(1) ?: JSONObject())
                    api.endsWith(".move") -> bookmarksAdapter.move(sender, args.optString(0, ""), args.optJSONObject(1) ?: JSONObject())
                    api.endsWith(".remove") -> bookmarksAdapter.remove(sender, args.optString(0, ""))
                    api.endsWith(".removeTree") -> bookmarksAdapter.removeTree(sender, args.optString(0, ""))
                    else -> throw IllegalArgumentException("Unsupported bookmarks API: $api")
                }
            }

            // History API
            api.startsWith("history.") -> {
                requireDirectNamespaceMethod(api, "history")
                verifyApiPermission(extId, "history")
                when {
                    api.endsWith(".search") -> historyAdapter.search(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getVisits") -> historyAdapter.getVisits(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".addUrl") -> historyAdapter.addUrl(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".deleteUrl") -> historyAdapter.deleteUrl(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".deleteRange") -> historyAdapter.deleteRange(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".deleteAll") -> historyAdapter.deleteAll(sender)
                    else -> throw IllegalArgumentException("Unsupported history API: $api")
                }
            }

            // Downloads API
            api.startsWith("downloads.") -> {
                requireDirectNamespaceMethod(api, "downloads")
                verifyApiPermission(extId, "downloads")
                when {
                    api.endsWith(".download") -> downloadsAdapter.download(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".search") -> downloadsAdapter.search(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".pause") -> downloadsAdapter.pause(sender, args.optLong(0, -1L))
                    api.endsWith(".resume") -> downloadsAdapter.resume(sender, args.optLong(0, -1L))
                    api.endsWith(".cancel") -> downloadsAdapter.cancel(sender, args.optLong(0, -1L))
                    api.endsWith(".removeFile") -> downloadsAdapter.removeFile(sender, args.optLong(0, -1L))
                    api.endsWith(".erase") -> downloadsAdapter.erase(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".open") -> {
                        verifyApiPermission(extId, "downloads.open")
                        downloadsAdapter.open(sender, args.optLong(0, -1L))
                    }
                    api.endsWith(".show") -> downloadsAdapter.show(sender, args.optLong(0, -1L))
                    api.endsWith(".showDefaultFolder") -> downloadsAdapter.showDefaultFolder(sender)
                    api.endsWith(".setShelfEnabled") -> downloadsAdapter.setShelfEnabled(sender, args.optBoolean(0, true))
                    api.endsWith(".acceptDanger") -> downloadsAdapter.acceptDanger(sender, args.optLong(0, -1L))
                    api.endsWith(".getFileIcon") -> downloadsAdapter.getFileIcon(sender, args.optLong(0, -1L), args.optJSONObject(1))
                    else -> throw IllegalArgumentException("Unsupported downloads API: $api")
                }
            }

            // DeclarativeNetRequest API
            api.startsWith("declarativeNetRequest.") -> {
                requireDirectNamespaceMethod(api, "declarativeNetRequest")
                verifyApiPermission(extId, "declarativeNetRequest")
                when {
                    api.endsWith(".updateDynamicRules") -> dnrAdapter.updateDynamicRules(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getDynamicRules") -> dnrAdapter.getDynamicRules(sender)
                    api.endsWith(".updateSessionRules") -> dnrAdapter.updateSessionRules(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getSessionRules") -> dnrAdapter.getSessionRules(sender)
                    api.endsWith(".getMatchedRules") -> dnrAdapter.getMatchedRules(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".isRegexSupported") -> dnrAdapter.isRegexSupported(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".setExtensionActionOptions") -> dnrAdapter.setExtensionActionOptions(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getEnabledRulesets") -> dnrAdapter.getEnabledRulesets(sender)
                    api.endsWith(".updateEnabledRulesets") -> dnrAdapter.updateEnabledRulesets(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".updateStaticRules") -> dnrAdapter.updateStaticRules(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getDisabledRuleIds") -> dnrAdapter.getDisabledRuleIds(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getAvailableStaticRuleCount") -> dnrAdapter.getAvailableStaticRuleCount(sender)
                    api.endsWith(".testMatchOutcome") -> dnrAdapter.testMatchOutcome(sender, args.optJSONObject(0) ?: JSONObject())
                    else -> throw IllegalArgumentException("Unsupported declarativeNetRequest API: $api")
                }
            }

            // Permissions API
            api.startsWith("permissions.") -> {
                requireDirectNamespaceMethod(api, "permissions")
                val requested = args.optJSONObject(0) ?: JSONObject()
                val permsObj = ExtensionPermissionsObject.fromJsonObject(requested)
                val requestedPermissions = permsObj.permissions
                val requestedOrigins = permsObj.origins
                when {
                    api.endsWith(".contains") -> permissionAdapter.contains(
                        extensionId = extId,
                        permissions = requestedPermissions,
                        origins = requestedOrigins,
                        isPrivate = sender.isPrivate
                    )
                    api.endsWith(".getAll") -> permissionAdapter.getAll(
                        extensionId = extId,
                        isPrivate = sender.isPrivate
                    ).toJsonObject()
                    api.endsWith(".request") -> suspendCancellableCoroutine<Any?> { continuation ->
                        permissionAdapter.request(
                            ExtensionPermissionRequest(
                                extensionId = extId,
                                permissions = requestedPermissions,
                                origins = requestedOrigins,
                                sourceContext = sender.contextType.name,
                                tabId = sender.tabId?.let { TabIdMapper.getIntId(it) },
                                documentId = sender.documentId,
                                frameId = sender.frameId,
                                origin = sender.origin,
                                isPrivate = sender.isPrivate,
                                privateSessionId = sender.privateSessionId,
                                isUserGesture = sender.hasUserGesture ||
                                    sender.contextType == ExtensionContextType.POPUP ||
                                    sender.contextType == ExtensionContextType.OPTIONS
                            )
                        ) { result ->
                            if (!continuation.isActive) return@request
                            continuation.resume(
                                when (result) {
                                    is ExtensionPermissionResult.Granted ->
                                        JSONObject()
                                            .put("granted", true)
                                            .put("permissions", JSONArray(result.permissions))
                                            .put("origins", JSONArray(result.origins))
                                    is ExtensionPermissionResult.Denied ->
                                        JSONObject().put("granted", false).put("reason", result.reason)
                                    is ExtensionPermissionResult.Error ->
                                        JSONObject().put("granted", false)
                                            .put("error", result.message)
                                            .put("code", result.code)
                                }
                            )
                        }
                    }
                    api.endsWith(".remove") -> suspendCancellableCoroutine<Any?> { continuation ->
                        permissionAdapter.remove(
                            extensionId = extId,
                            permissions = requestedPermissions,
                            origins = requestedOrigins,
                            isPrivate = sender.isPrivate
                        ) { result ->
                            if (!continuation.isActive) return@remove
                            continuation.resume(
                                when (result) {
                                    is ExtensionPermissionResult.Granted ->
                                        JSONObject().put("removed", true)
                                    is ExtensionPermissionResult.Denied ->
                                        JSONObject().put("removed", false).put("reason", result.reason)
                                    is ExtensionPermissionResult.Error ->
                                        JSONObject().put("removed", false)
                                            .put("error", result.message)
                                            .put("code", result.code)
                                }
                            )
                        }
                    }
                    else -> throw IllegalArgumentException("Unsupported permissions API: $api")
                }
            }

            // Action / BrowserAction / PageAction API
            api.startsWith("action.") || api.startsWith("browserAction.") || api.startsWith("pageAction.") -> {
                requireDirectNamespaceMethod(api, api.substringBefore('.'))
                when {
                    api.endsWith(".setIcon") -> actionAdapter.setIcon(sender, args.optJSONObject(0) ?: JSONObject(), context)
                    api.endsWith(".setTitle") -> actionAdapter.setTitle(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getTitle") -> actionAdapter.getTitle(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".setPopup") -> actionAdapter.setPopup(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getPopup") -> actionAdapter.getPopup(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".setBadgeText") -> actionAdapter.setBadgeText(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getBadgeText") -> actionAdapter.getBadgeText(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".setBadgeBackgroundColor") -> actionAdapter.setBadgeBackgroundColor(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getBadgeBackgroundColor") -> actionAdapter.getBadgeBackgroundColor(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".setBadgeTextColor") -> actionAdapter.setBadgeTextColor(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getBadgeTextColor") -> actionAdapter.getBadgeTextColor(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".isEnabled") -> actionAdapter.isEnabled(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getUserSettings") -> actionAdapter.getUserSettings(sender)
                    api.endsWith(".enable") -> actionAdapter.enable(sender, ApiArgNormalizer.resolveTabIdDetails(args))
                    api.endsWith(".disable") -> actionAdapter.disable(sender, ApiArgNormalizer.resolveTabIdDetails(args))
                    api.endsWith(".openPopup") -> actionAdapter.openPopup(sender, args.optJSONObject(0) ?: JSONObject(), browserDelegate ?: delegate)
                    else -> throw IllegalArgumentException("Unsupported action API: $api")
                }
            }

            // ContextMenus API
            api.startsWith("contextMenus.") -> {
                requireDirectNamespaceMethod(api, "contextMenus")
                verifyApiPermission(extId, "contextMenus")
                when {
                    api.endsWith(".create") -> contextMenusAdapter.create(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".update") -> contextMenusAdapter.update(sender, args.optString(0, ""), args.optJSONObject(1) ?: JSONObject())
                    api.endsWith(".remove") -> contextMenusAdapter.remove(sender, args.optString(0, ""))
                    api.endsWith(".removeAll") -> contextMenusAdapter.removeAll(sender)
                    else -> throw IllegalArgumentException("Unsupported contextMenus API: $api")
                }
            }

            // Commands API
            api == "commands.getAll" -> commandsAdapter.getAll(sender)

            // Omnibox API
            api == "omnibox.setDefaultSuggestion" -> omniboxAdapter.setDefaultSuggestion(sender, args.optJSONObject(0) ?: JSONObject())

            // SidePanel API
            api.startsWith("sidePanel.") -> {
                requireDirectNamespaceMethod(api, "sidePanel")
                verifyApiPermission(extId, "sidePanel")
                when {
                    api.endsWith(".setOptions") -> sidePanelAdapter.setOptions(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getOptions") -> sidePanelAdapter.getOptions(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".setPanelBehavior") -> sidePanelAdapter.setPanelBehavior(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getPanelBehavior") -> sidePanelAdapter.getPanelBehavior(sender)
                    api.endsWith(".open") -> sidePanelAdapter.open(sender, args.optJSONObject(0) ?: JSONObject(), appCtx)
                    else -> throw IllegalArgumentException("Unsupported sidePanel API: $api")
                }
            }

            // Management API (getSelf & uninstallSelf do not require "management" permission per Chrome spec)
            api.startsWith("management.") -> {
                requireDirectNamespaceMethod(api, "management")
                val requiresManagementPermission = !api.endsWith(".getSelf") && !api.endsWith(".uninstallSelf")
                if (requiresManagementPermission) {
                    verifyApiPermission(extId, "management")
                }
                when {
                    api.endsWith(".get") -> managementAdapter.get(sender, args.optString(0, ""))
                    api.endsWith(".getSelf") -> managementAdapter.getSelf(sender)
                    api.endsWith(".getAll") -> managementAdapter.getAll(sender)
                    api.endsWith(".setEnabled") -> managementAdapter.setEnabled(sender, args.optString(0, ""), args.optBoolean(1, true))
                    api.endsWith(".uninstall") -> managementAdapter.uninstall(sender, args.optString(0, ""), args.optJSONObject(1))
                    api.endsWith(".uninstallSelf") -> managementAdapter.uninstallSelf(sender, args.optJSONObject(0))
                    api.endsWith(".getPermissionWarningsById") -> managementAdapter.getPermissionWarningsById(sender, args.optString(0, ""))
                    api.endsWith(".getPermissionWarningsByManifest") -> managementAdapter.getPermissionWarningsByManifest(sender, args.optString(0, ""))
                    else -> throw IllegalArgumentException("Unsupported management API: $api")
                }
            }

            // TopSites API
            api == "topSites.get" -> {
                verifyApiPermission(extId, "topSites")
                topSitesAdapter.get(sender, browserDelegate ?: delegate)
            }

            // Idle API
            api.startsWith("idle.") -> {
                requireDirectNamespaceMethod(api, "idle")
                verifyApiPermission(extId, "idle")
                when {
                    api.endsWith(".queryState") -> idleAdapter.queryState(sender, args.optInt(0, 60), context)
                    api.endsWith(".setDetectionInterval") -> idleAdapter.setDetectionInterval(sender, args.optInt(0, 60))
                    else -> throw IllegalArgumentException("Unsupported idle API: $api")
                }
            }

            // TTS API
            api.startsWith("tts.") -> {
                requireDirectNamespaceMethod(api, "tts")
                verifyApiPermission(extId, "tts")
                when {
                    api.endsWith(".speak") -> ttsAdapter.speak(sender, args.optString(0, ""), args.optJSONObject(1) ?: JSONObject(), context)
                    api.endsWith(".stop") -> ttsAdapter.stop(sender)
                    api.endsWith(".pause") -> ttsAdapter.pause(sender)
                    api.endsWith(".resume") -> ttsAdapter.resume(sender)
                    api.endsWith(".isSpeaking") -> ttsAdapter.isSpeaking(sender)
                    api.endsWith(".getVoices") -> ttsAdapter.getVoices(sender, context)
                    else -> throw IllegalArgumentException("Unsupported tts API: $api")
                }
            }

            // Search API
            api == "search.query" -> searchAdapter.query(sender, args.optJSONObject(0) ?: JSONObject(), browserDelegate ?: delegate)

            // Alarms API
            api.startsWith("alarms.") -> {
                requireDirectNamespaceMethod(api, "alarms")
                verifyApiPermission(extId, "alarms")
                when {
                    api.endsWith(".create") -> {
                        val alarmArgs = ApiArgNormalizer.resolveAlarmCreateArgs(args)
                        alarmsAdapter.create(sender, alarmArgs.name, alarmArgs.info)
                    }
                    api.endsWith(".get") -> alarmsAdapter.get(sender, args.optString(0, ""))
                    api.endsWith(".getAll") -> alarmsAdapter.getAll(sender)
                    api.endsWith(".clear") -> alarmsAdapter.clear(sender, args.optString(0, ""))
                    api.endsWith(".clearAll") -> alarmsAdapter.clearAll(sender)
                    else -> throw IllegalArgumentException("Unsupported alarms API: $api")
                }
            }

            // System API
            api.startsWith("system.") -> {
                validateSystemRoute(api)
                when {
                    api.endsWith(".cpu.getInfo") -> systemAdapter.getCpuInfo(sender, context)
                    api.endsWith(".memory.getInfo") -> systemAdapter.getMemoryInfo(sender, context)
                    api.endsWith(".storage.getInfo") -> systemAdapter.getStorageInfo(sender, context)
                    api.endsWith(".display.getInfo") -> systemAdapter.getDisplayInfo(sender, context)
                    else -> throw IllegalArgumentException("Unsupported system API: $api")
                }
            }

            // Notifications API
            api.startsWith("notifications.") -> {
                requireDirectNamespaceMethod(api, "notifications")
                verifyApiPermission(extId, "notifications")
                val activeDelegate = browserDelegate ?: delegate
                when {
                    api.endsWith(".create") -> notificationsAdapter.create(sender, if (args.opt(0) is String) args.optString(0) else null, args.optJSONObject(if (args.opt(0) is String) 1 else 0) ?: JSONObject(), activeDelegate)
                    api.endsWith(".update") -> notificationsAdapter.update(sender, args.optString(0, ""), args.optJSONObject(1) ?: JSONObject())
                    api.endsWith(".clear") -> notificationsAdapter.clear(sender, args.optString(0, ""))
                    api.endsWith(".getAll") -> notificationsAdapter.getAll(sender)
                    api.endsWith(".getPermissionLevel") -> notificationsAdapter.getPermissionLevel(sender)
                    else -> throw IllegalArgumentException("Unsupported notifications API: $api")
                }
            }

            // WebNavigation API
            api.startsWith("webNavigation.") -> {
                requireDirectNamespaceMethod(api, "webNavigation")
                verifyApiPermission(extId, "webNavigation")
                when {
                    api.endsWith(".getFrame") -> webNavigationAdapter.getFrame(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getAllFrames") -> webNavigationAdapter.getAllFrames(sender, args.optJSONObject(0) ?: JSONObject())
                    else -> throw IllegalArgumentException("Unsupported webNavigation API method: $api")
                }
            }

            // Runtime API helpers
            api == "runtime.getURL" -> {
                val rawPath = args.optString(0, "")
                buildCanonicalExtensionUrl(extId, rawPath)
            }
            api == "runtime.getManifest" -> {
                val ext = registry.getExtension(extId)
                    ?: throw IllegalArgumentException("EXTENSION_NOT_FOUND: $extId")
                JSONObject(ext.manifestJson)
            }
            api == "runtime.getPlatformInfo" -> {
                val primaryAbi = android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty().lowercase()
                val arch = when {
                    primaryAbi.startsWith("arm64") -> "arm64"
                    primaryAbi.startsWith("armeabi") -> "arm"
                    primaryAbi == "x86_64" -> "x86-64"
                    primaryAbi == "x86" -> "x86-32"
                    primaryAbi.startsWith("mips") -> "mips"
                    else -> "unknown"
                }
                val naclArch = when (arch) {
                    "arm64", "arm" -> "arm"
                    "x86-64" -> "x86-64"
                    "x86-32" -> "x86-32"
                    "mips" -> "mips"
                    else -> "unknown"
                }
                JSONObject().apply {
                    put("os", "android")
                    put("arch", arch)
                    put("nacl_arch", naclArch)
                }
            }
            api == "runtime.openOptionsPage" -> {
                val ext = registry.getExtension(extId) ?: throw IllegalArgumentException("EXTENSION_NOT_FOUND: $extId")
                val activeContext = context ?: throw IllegalStateException("Context required to resolve options surface")

                val surface = ExtensionSurfaceResolver.resolveOptionsSurface(activeContext, ext)
                if (surface.surfaceType == ExtensionSurfaceType.OPTIONS_PAGE && !surface.fullUrl.isNullOrEmpty()) {
                    val activeDelegate = browserDelegate ?: delegate
                    if (ext.optionsInTab) {
                        val activeDelegate = browserDelegate ?: delegate
                            ?: throw IllegalStateException("runtime.openOptionsPage cannot create a tab: BrowserDelegate is not connected")
                        activeDelegate.createTab(surface.fullUrl, true)
                    } else {
                        val uiHost = ExtensionEngineApi.getInstance(activeContext)
                        val opened = kotlinx.coroutines.withContext(Dispatchers.Main) {
                            uiHost.openOptionsPage(extId)
                            uiHost.uiState.value.showExtensionPage || uiHost.uiState.value.showDetailDialog || uiHost.uiState.value.showManagerOverlay
                        }
                        if (!opened) throw IllegalStateException("runtime.openOptionsPage UI host did not open the options surface")
                    }
                    JSONObject().put("url", surface.fullUrl)
                } else {
                    throw IllegalArgumentException("NO_OPTIONS_PAGE: Extension $extId has no valid options page file")
                }
            }
            api == "runtime.setUninstallURL" -> {
                val uninstallUrl = args.optString(0, "").trim()
                val activeContext = context ?: throw IllegalStateException("Context required to persist runtime.setUninstallURL")
                if (uninstallUrl.isNotEmpty()) {
                    val parsedUrl = android.net.Uri.parse(uninstallUrl)
                    val scheme = parsedUrl.scheme?.lowercase().orEmpty()
                    if ((scheme != "https" && scheme != "http") || parsedUrl.host.isNullOrBlank()) {
                        throw IllegalArgumentException("runtime.setUninstallURL requires a valid HTTP(S) URL")
                    }
                    if (parsedUrl.userInfo != null) throw IllegalArgumentException("runtime.setUninstallURL must not contain user-info")
                }
                val preferences = activeContext.getSharedPreferences("extension_uninstall_urls", android.content.Context.MODE_PRIVATE)
                val editor = preferences.edit()
                if (uninstallUrl.isEmpty()) editor.remove(extId) else editor.putString(extId, uninstallUrl)
                editor.apply()
                null
            }
            api == "runtime.reload" -> {
                registry.getExtension(extId)
                    ?: throw IllegalArgumentException("EXTENSION_NOT_FOUND: $extId")
                val reload = onReloadRequested
                    ?: throw IllegalStateException("runtime.reload is unavailable: extension lifecycle controller is not connected")
                reload.invoke(extId)
                null
            }
            api == "runtime.getContexts" -> {
                resolveRuntimeContexts(extId, sender, args.optJSONObject(0))
            }

            // i18n API
            api.startsWith("i18n.") -> {
                requireDirectNamespaceMethod(api, "i18n")
                when {
                    api.endsWith(".getMessage") -> {
                        val messageName = args.optString(0, "")
                        val substitutions = args.opt(1)
                        resolvedI18nAdapter.getMessage(sender, messageName, substitutions)
                    }
                    api.endsWith(".getUILanguage") -> resolvedI18nAdapter.getUILanguage()
                    api.endsWith(".getAcceptLanguages") -> resolvedI18nAdapter.getAcceptLanguages()
                    api.endsWith(".detectLanguage") -> resolvedI18nAdapter.detectLanguage(args.optString(0, ""))
                    else -> throw IllegalArgumentException("Unsupported i18n API: $api")
                }
            }

            // Privacy API
            api.startsWith("privacy.") -> {
                validateSettingRoute(api, "privacy", ExtensionPrivacyAdapter.supportedSettingKeys, setOf("get", "set", "clear"))
                verifyApiPermission(extId, "privacy")
                val settingKey = api.removePrefix("privacy.").substringBeforeLast(".")
                when {
                    api.endsWith(".get") -> resolvedPrivacyAdapter.getSetting(sender, settingKey, args.optJSONObject(0))
                    api.endsWith(".set") -> { resolvedPrivacyAdapter.setSetting(sender, settingKey, args.optJSONObject(0) ?: JSONObject()); null }
                    api.endsWith(".clear") -> { resolvedPrivacyAdapter.clearSetting(sender, settingKey, args.optJSONObject(0)); null }
                    else -> throw IllegalArgumentException("Unsupported privacy API: $api")
                }
            }

            // ContentSettings API
            api.startsWith("contentSettings.") -> {
                validateSettingRoute(api, "contentSettings", ExtensionContentSettingsAdapter.supportedContentTypes, setOf("get", "set", "clear", "getResourceIdentifiers"))
                verifyApiPermission(extId, "contentSettings")
                val contentType = api.removePrefix("contentSettings.").substringBeforeLast(".")
                when {
                    api.endsWith(".get") -> resolvedContentSettingsAdapter.getSetting(sender, contentType, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".set") -> { resolvedContentSettingsAdapter.setSetting(sender, contentType, args.optJSONObject(0) ?: JSONObject()); null }
                    api.endsWith(".clear") -> { resolvedContentSettingsAdapter.clearSetting(sender, contentType, args.optJSONObject(0)); null }
                    api.endsWith(".getResourceIdentifiers") -> resolvedContentSettingsAdapter.getResourceIdentifiers(sender, contentType)
                    else -> throw IllegalArgumentException("Unsupported contentSettings API: $api")
                }
            }

            // Offscreen API
            api.startsWith("offscreen.") -> {
                requireDirectNamespaceMethod(api, "offscreen")
                verifyApiPermission(extId, "offscreen")
                when {
                    api.endsWith(".createDocument") -> resolvedOffscreenAdapter.createDocument(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".closeDocument") -> resolvedOffscreenAdapter.closeDocument(sender)
                    api.endsWith(".hasDocument") -> resolvedOffscreenAdapter.hasDocument(sender)
                    else -> throw IllegalArgumentException("Unsupported offscreen API: $api")
                }
            }

            // UserScripts API
            api.startsWith("userScripts.") -> {
                requireDirectNamespaceMethod(api, "userScripts")
                verifyApiPermission(extId, "userScripts")
                when {
                    api.endsWith(".register") -> resolvedUserScriptsAdapter.register(sender, args.optJSONArray(0) ?: JSONArray())
                    api.endsWith(".unregister") -> resolvedUserScriptsAdapter.unregister(sender, args.optJSONObject(0))
                    api.endsWith(".update") -> resolvedUserScriptsAdapter.update(sender, args.optJSONArray(0) ?: JSONArray())
                    api.endsWith(".getScripts") -> resolvedUserScriptsAdapter.getScripts(sender, args.optJSONObject(0))
                    api.endsWith(".execute") -> {
                        val (result, error) = kotlinx.coroutines.withTimeout(20_000L) {
                            kotlinx.coroutines.suspendCancellableCoroutine<Pair<JSONArray?, String?>> { continuation ->
                                resolvedUserScriptsAdapter.execute(sender, args.optJSONObject(0) ?: JSONObject(), browserDelegate ?: delegate) { r, e ->
                                    if (continuation.isActive) continuation.resume(r to e)
                                }
                            }
                        }
                        if (error != null) throw IllegalStateException(error)
                        result ?: throw IllegalStateException("userScripts.execute completed without a result payload")
                    }
                    api.endsWith(".configureWorld") -> resolvedUserScriptsAdapter.configureWorld(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".getWorldConfigurations") -> resolvedUserScriptsAdapter.getWorldConfigurations(sender)
                    api.endsWith(".resetWorldConfiguration") -> {
                        val properties = args.optJSONObject(0)
                        val worldId = properties?.optString("worldId", "default")
                            ?: args.optString(0, "default")
                        resolvedUserScriptsAdapter.resetWorldConfiguration(sender, worldId)
                    }
                    else -> throw IllegalArgumentException("Unsupported userScripts API: $api")
                }
            }

            // Identity API: real OAuth redirect interception and token management
            api.startsWith("identity.") -> {
                requireDirectNamespaceMethod(api, "identity")
                if (!api.endsWith(".getRedirectURL")) {
                    verifyApiPermission(extId, "identity")
                }
                when {
                    api.endsWith(".getRedirectURL") -> resolvedIdentityAdapter.getRedirectURL(sender, args.optString(0, null))
                    api.endsWith(".getAuthToken") -> resolvedIdentityAdapter.getAuthToken(sender, args.optJSONObject(0), browserDelegate ?: delegate)
                    api.endsWith(".launchWebAuthFlow") -> resolvedIdentityAdapter.launchWebAuthFlow(sender, args.optJSONObject(0) ?: JSONObject(), browserDelegate ?: delegate)
                    api.endsWith(".getProfileUserInfo") -> resolvedIdentityAdapter.getProfileUserInfo(sender, args.optJSONObject(0))
                    api.endsWith(".removeCachedAuthToken") -> resolvedIdentityAdapter.removeCachedAuthToken(sender, args.optJSONObject(0) ?: JSONObject())
                    api.endsWith(".clearAllCachedAuthTokens") -> resolvedIdentityAdapter.clearAllCachedAuthTokens(sender)
                    else -> throw IllegalArgumentException("Unsupported identity API: $api")
                }
            }

            // Canonical chrome.proxy.settings.* API (backed by AndroidX WebView ProxyController + OkHttp ProxySelector)
            api.startsWith("proxy.") -> {
                val canonicalApi = when (api) {
                    "proxy.get" -> "proxy.settings.get"
                    "proxy.set" -> "proxy.settings.set"
                    "proxy.clear" -> "proxy.settings.clear"
                    else -> api
                }
                if (canonicalApi !in setOf("proxy.settings.get", "proxy.settings.set", "proxy.settings.clear")) {
                    throw UnsupportedOperationException("Unsupported proxy API route: $api")
                }
                verifyApiPermission(extId, "proxy")
                when (canonicalApi) {
                    "proxy.settings.get" -> resolvedProxyAdapter.getSettings(sender, args.optJSONObject(0))
                    "proxy.settings.set" -> resolvedProxyAdapter.setSettings(sender, args.optJSONObject(0) ?: JSONObject())
                    "proxy.settings.clear" -> resolvedProxyAdapter.clearSettings(sender, args.optJSONObject(0))
                    else -> throw IllegalArgumentException("Unsupported proxy API: $api")
                }
            }

            // WebRequest Auth Provider resolution from MV3 Service Worker onAuthRequired listeners
            api == "webRequest.resolveAuthRequired" -> {
                verifyApiPermission(extId, "webRequest")
                val payload = args.optJSONObject(0) ?: JSONObject()
                val authRequestId = payload.optString("authRequestId", "")
                val response = payload.optJSONObject("response")
                webRequestAdapter.resolveAuthRequired(sender, authRequestId, response)
            }

            // DesktopCapture API
            api.startsWith("desktopCapture.") -> {
                requireDirectNamespaceMethod(api, "desktopCapture")
                verifyApiPermission(extId, "desktopCapture")
                when {
                    api.endsWith(".chooseDesktopMedia") -> resolvedDesktopCaptureAdapter.chooseDesktopMedia(
                        sender,
                        args.optJSONArray(0),
                        args.optJSONObject(1)
                    )
                    api.endsWith(".cancelChooseDesktopMedia") -> resolvedDesktopCaptureAdapter.cancelChooseDesktopMedia(
                        sender,
                        args.optInt(0, -1)
                    )
                    else -> throw IllegalArgumentException("Unsupported desktopCapture API: $api")
                }
            }

            // DevTools Extension API: custom extension panels and inspectedWindow evaluation
            api.startsWith("devtools.") -> {
                if (api !in setOf("devtools.panels.create", "devtools.inspectedWindow.eval", "devtools.inspectedWindow.reload", "devtools.inspectedWindow.tabId")) {
                    throw UnsupportedOperationException("Unsupported DevTools API route: $api")
                }
                when {
                    api.endsWith(".panels.create") -> resolvedDevToolsAdapter.createPanel(
                        sender = sender,
                        title = args.optString(0, ""),
                        iconPath = args.optString(1, ""),
                        pagePath = args.optString(2, "")
                    )
                    api.endsWith(".inspectedWindow.eval") -> resolvedDevToolsAdapter.evalInInspectedWindow(
                        sender = sender,
                        expression = args.optString(0, ""),
                        options = args.optJSONObject(1)
                    )
                    api.endsWith(".inspectedWindow.reload") -> resolvedDevToolsAdapter.reloadInspectedWindow(
                        sender = sender,
                        reloadOptions = args.optJSONObject(0)
                    )
                    api.endsWith(".inspectedWindow.tabId") -> resolvedDevToolsAdapter.getInspectedTabId(sender)
                    else -> throw IllegalArgumentException("Unsupported devtools API: $api")
                }
            }

            // BrowsingData API: clear only through canonical Orion engines.
            api.startsWith("browsingData.") -> {
                if (api !in setOf("browsingData.remove", "browsingData.removeHistory", "browsingData.removeDownloads", "browsingData.removeCookies", "browsingData.removeCache", "browsingData.removeBookmarks", "browsingData.settings")) {
                    throw UnsupportedOperationException("Unsupported browsingData API route: $api")
                }
                verifyApiPermission(extId, "browsingData")
                val bda = browsingDataAdapter ?: throw UnsupportedOperationException("browsingData backend is not registered")
                when {
                    api == "browsingData.remove" -> { bda.remove(sender, ApiArgNormalizer.resolveBrowsingDataRemoveArgs(args)); null }
                    api == "browsingData.removeHistory" -> { bda.removeHistory(sender, args.optJSONObject(0) ?: JSONObject()); null }
                    api == "browsingData.removeDownloads" -> { bda.removeDownloads(sender, args.optJSONObject(0) ?: JSONObject()); null }
                    api == "browsingData.removeCookies" -> { bda.removeCookies(sender, args.optJSONObject(0) ?: JSONObject()); null }
                    api == "browsingData.removeCache" -> { bda.removeCache(sender, args.optJSONObject(0) ?: JSONObject()); null }
                    api == "browsingData.removeBookmarks" -> { bda.removeBookmarks(sender, args.optJSONObject(0) ?: JSONObject()); null }
                    api == "browsingData.settings" -> bda.settings(sender)
                    else -> throw IllegalArgumentException("Unsupported browsingData API: $api")
                }
            }

            // Android power API: uses the canonical WakeLock-backed adapter.
            api.startsWith("power.") -> {
                requireDirectNamespaceMethod(api, "power")
                verifyApiPermission(extId, "power")
                when {
                    api.endsWith(".requestKeepAwake") -> resolvedPowerAdapter.requestKeepAwake(
                        sender, args.optString(0, "")
                    )
                    api.endsWith(".releaseKeepAwake") -> resolvedPowerAdapter.releaseKeepAwake(sender)
                    else -> throw IllegalArgumentException("Unsupported power API: $api")
                }
            }

            // Chrome Debugger API
            api.startsWith("debugger.") -> {
                verifyApiPermission(extId, "debugger")
                resolvedDebuggerAdapter.handleBridgeCall(sender, api, args)
            }

            // FontSettings API: backed by ExtensionFontSettingsAdapter
            api.startsWith("fontSettings.") -> {
                verifyApiPermission(extId, "fontSettings")
                when (api) {
                    "fontSettings.getFont" -> resolvedFontSettingsAdapter.getFont(sender, args.optJSONObject(0) ?: JSONObject())
                    "fontSettings.setFont" -> resolvedFontSettingsAdapter.setFont(sender, args.optJSONObject(0) ?: JSONObject())
                    "fontSettings.clearFont" -> resolvedFontSettingsAdapter.clearFont(sender, args.optJSONObject(0) ?: JSONObject())
                    "fontSettings.getFontList" -> resolvedFontSettingsAdapter.getFontList(sender)
                    "fontSettings.getDefaultFontSize" -> resolvedFontSettingsAdapter.getDefaultFontSize(sender)
                    "fontSettings.setDefaultFontSize" -> resolvedFontSettingsAdapter.setDefaultFontSize(sender, args.optJSONObject(0) ?: JSONObject())
                    "fontSettings.clearDefaultFontSize" -> resolvedFontSettingsAdapter.clearDefaultFontSize(sender)
                    "fontSettings.getDefaultFixedFontSize" -> resolvedFontSettingsAdapter.getDefaultFixedFontSize(sender)
                    "fontSettings.setDefaultFixedFontSize" -> resolvedFontSettingsAdapter.setDefaultFixedFontSize(sender, args.optJSONObject(0) ?: JSONObject())
                    "fontSettings.clearDefaultFixedFontSize" -> resolvedFontSettingsAdapter.clearDefaultFixedFontSize(sender)
                    "fontSettings.getMinimumFontSize" -> resolvedFontSettingsAdapter.getMinimumFontSize(sender)
                    "fontSettings.setMinimumFontSize" -> resolvedFontSettingsAdapter.setMinimumFontSize(sender, args.optJSONObject(0) ?: JSONObject())
                    "fontSettings.clearMinimumFontSize" -> resolvedFontSettingsAdapter.clearMinimumFontSize(sender)
                    else -> throw IllegalArgumentException("Unsupported fontSettings API: $api")
                }
            }

            // APIs that require ChromeOS/legacy Google services not applicable on Android
            api.startsWith("gcm.") ||
            api.startsWith("instanceID.") ||
            api.startsWith("wallpaper.") -> {
                throw UnsupportedOperationException("Chrome API '$api' has no native Orion backend")
            }

            // Extension / Permissions Queries
            api == "extension.getURL" -> buildCanonicalExtensionUrl(extId, args.optString(0, ""))
            api == "extension.isAllowedIncognitoAccess" -> permissionAdapter.isAllowedInPrivate(extId)
            api == "extension.isAllowedFileSchemeAccess" -> permissionAdapter.isAllowedFileSchemeAccess(extId)

            resolvedSocketsAdapter.canHandle(api) -> {
                val perm = when {
                    api.startsWith("sockets.") -> "sockets"
                    api.startsWith("socket.") -> "socket"
                    api.startsWith("cast.") -> "cast"
                    api.startsWith("diagnostics.") -> "diagnostics"
                    else -> api.substringBefore('.')
                }
                verifyApiPermission(extId, perm)
                resolvedSocketsAdapter.handleCall(sender, api, args)
            }

            resolvedPageCaptureAdapter.canHandle(api) -> {
                val perm = if (api.startsWith("pageCapture.")) "pageCapture" else "processes"
                verifyApiPermission(extId, perm)
                resolvedPageCaptureAdapter.handleCall(sender, api, args)
            }

            resolvedAppPlatformAdapter.canHandle(api) -> {
                val perm = if (api.startsWith("fileSystem.")) "fileSystem" else "app.window"
                verifyApiPermission(extId, perm)
                resolvedAppPlatformAdapter.handleCall(sender, api, args)
            }

            resolvedPrivateApisAdapter.canHandle(api) -> {
                resolvedPrivateApisAdapter.handleCall(sender, api, args)
            }

            resolvedNetworkingAdapter.canHandle(api) -> {
                val perm = if (api.startsWith("mdns.")) "mdns" else api.substringBeforeLast('.')
                verifyApiPermission(extId, perm)
                resolvedNetworkingAdapter.handleCall(sender, api, args)
            }

            resolvedVpnProviderAdapter.canHandle(api) -> {
                verifyApiPermission(extId, "vpnProvider")
                resolvedVpnProviderAdapter.handleCall(sender, api, args)
            }

            resolvedTabCaptureAdapter.canHandle(api) -> {
                verifyApiPermission(extId, "tabCapture")
                resolvedTabCaptureAdapter.handleCall(sender, api, args)
            }

            resolvedAudioAdapter.canHandle(api) -> {
                verifyApiPermission(extId, "audio")
                resolvedAudioAdapter.handleCall(sender, api, args)
            }

            resolvedBluetoothAdapter.canHandle(api) -> {
                verifyApiPermission(extId, "bluetooth")
                resolvedBluetoothAdapter.handleCall(sender, api, args)
            }

            resolvedUsbHidSerialAdapter.canHandle(api) -> {
                verifyApiPermission(extId, api.substringBefore('.'))
                resolvedUsbHidSerialAdapter.handleCall(sender, api, args)
            }

            resolvedDeviceMediaAdapter.canHandle(api) -> {
                verifyApiPermission(extId, api.substringBefore('.'))
                resolvedDeviceMediaAdapter.handleCall(sender, api, args)
            }

            resolvedPlatformApisAdapter.canHandle(api) -> {
                resolvedPlatformApisAdapter.handleCall(sender, api, args)
            }

            else -> {
                throw UnsupportedOperationException("Chrome API '$api' is not implemented by the canonical Orion adapter graph")
            }
        }
    }

    private fun buildCanonicalExtensionUrl(extId: String, rawPath: String?): String {
        if (rawPath.isNullOrBlank()) return "chrome-extension://$extId/"
        val trimmed = rawPath.trim()
        if (trimmed.startsWith("chrome-extension://$extId/")) return trimmed
        if (trimmed.startsWith("chrome-extension://")) return trimmed

        val queryHashIdx = trimmed.indexOfFirst { it == '?' || it == '#' }
        val (basePath, suffix) = if (queryHashIdx != -1) {
            Pair(trimmed.substring(0, queryHashIdx), trimmed.substring(queryHashIdx))
        } else {
            Pair(trimmed, "")
        }

        val segments = basePath.split('/').filter { it.isNotEmpty() && it != "." }
        val normalizedStack = mutableListOf<String>()
        for (segment in segments) {
            if (segment == "..") {
                if (normalizedStack.isNotEmpty()) {
                    normalizedStack.removeAt(normalizedStack.size - 1)
                }
            } else {
                normalizedStack.add(segment)
            }
        }
        val cleanPath = normalizedStack.joinToString("/")
        return "chrome-extension://$extId/$cleanPath$suffix"
    }

    private fun resolveRuntimeContexts(
        extId: String,
        sender: ExtensionSender,
        filter: JSONObject?
    ): JSONArray {
        val cleanId = extId.lowercase().trim()
        val extOrigin = "chrome-extension://$cleanId"
        val candidates = mutableListOf<JSONObject>()

        val worker = serviceWorkerRegistry?.getWorker(extId) ?: serviceWorkerRegistry?.getWorker(cleanId)
        if (worker != null && worker.enabled &&
            (worker.state.isRunningLike() || worker.state == ServiceWorkerState.STARTING || worker.state == ServiceWorkerState.WAKE)
        ) {
            val cleanSwPath = worker.scriptPath.trim().removePrefix("/").removePrefix("./")
            candidates.add(JSONObject().apply {
                put("contextType", "BACKGROUND")
                put("contextId", "sw_$cleanId")
                put("documentUrl", "$extOrigin/$cleanSwPath")
                put("documentOrigin", extOrigin)
                put("frameId", -1)
                put("tabId", -1)
                put("windowId", -1)
                put("incognito", false)
            })
        }

        val offscreenDoc = runCatching {
            resolvedOffscreenAdapter.getActiveDocument(extId) ?: resolvedOffscreenAdapter.getActiveDocument(cleanId)
        }.getOrNull()
        if (offscreenDoc != null) {
            candidates.add(JSONObject().apply {
                put("contextType", "OFFSCREEN_DOCUMENT")
                put("contextId", "offscreen_$cleanId")
                put("documentId", "offscreen_doc_$cleanId")
                put("documentUrl", offscreenDoc.url)
                put("documentOrigin", extOrigin)
                put("frameId", 0)
                put("tabId", -1)
                put("windowId", -1)
                put("incognito", false)
            })
        }

        // Active popup/options/side-panel extension WebViews are independent clients
        // of a background Service Worker. Include them in the host context registry.
        RuntimeBridge.activeContextSnapshots(cleanId).forEach { activeContext ->
            val id = activeContext.optString("contextId", "")
            if (id.isNotBlank() && candidates.none { it.optString("contextId") == id }) {
                candidates.add(activeContext)
            }
        }

        val callerContextType = when (sender.contextType) {
            ExtensionContextType.SERVICE_WORKER, ExtensionContextType.BACKGROUND -> "BACKGROUND"
            ExtensionContextType.DEVTOOLS -> "DEVELOPER_TOOLS"
            ExtensionContextType.EXTENSION_PAGE -> {
                val u = (sender.url ?: "").lowercase()
                when {
                    u.contains("popup") -> "POPUP"
                    u.contains("options") -> "OPTIONS"
                    u.contains("sidepanel") || u.contains("side_panel") -> "SIDE_PANEL"
                    else -> "TAB"
                }
            }
            else -> sender.contextType.name
        }

        val callerContextId = sender.documentId ?: "${callerContextType.lowercase()}_$cleanId"
        val callerAlreadyCovered = when (callerContextType) {
            "BACKGROUND" -> candidates.any { it.optString("contextType") == "BACKGROUND" }
            "OFFSCREEN_DOCUMENT" -> candidates.any { it.optString("contextType") == "OFFSCREEN_DOCUMENT" }
            else -> candidates.any { it.optString("contextId") == callerContextId }
        }

        if (!callerAlreadyCovered) {
            val parsedExtUrl = sender.url?.let {
                com.swift.browser.extensionengine.origin.ExtensionUrl.parseExtensionUrl(it)
            }
            val canonicalDocUrl = if (parsedExtUrl != null) {
                "chrome-extension://${parsedExtUrl.extensionId}/${parsedExtUrl.resourcePath}"
            } else {
                sender.url ?: "$extOrigin/"
            }
            val canonicalDocOrigin = if (parsedExtUrl != null) {
                "chrome-extension://${parsedExtUrl.extensionId}"
            } else {
                sender.origin ?: extOrigin
            }
            val tabIntId = sender.tabId?.let { TabIdMapper.getIntId(it) } ?: -1
            val winIntId = sender.windowId ?: if (tabIntId >= 0) (if (sender.isPrivate) 2 else 1) else -1
            candidates.add(JSONObject().apply {
                put("contextType", callerContextType)
                put("contextId", sender.documentId ?: "${callerContextType.lowercase()}_$cleanId")
                if (!sender.documentId.isNullOrBlank()) put("documentId", sender.documentId)
                put("documentUrl", canonicalDocUrl)
                put("documentOrigin", canonicalDocOrigin)
                put("frameId", sender.frameId ?: 0)
                put("tabId", tabIntId)
                put("windowId", winIntId)
                put("incognito", sender.isPrivate)
            })
        }

        if (filter == null || filter.length() == 0) {
            return JSONArray().apply { candidates.forEach { put(it) } }
        }

        fun stringSet(key: String): Set<String>? {
            val arr = filter.optJSONArray(key) ?: return null
            return buildSet {
                for (i in 0 until arr.length()) {
                    add(arr.optString(i, ""))
                }
            }
        }
        fun intSet(key: String): Set<Int>? {
            val arr = filter.optJSONArray(key) ?: return null
            return buildSet {
                for (i in 0 until arr.length()) {
                    add(arr.optInt(i, Int.MIN_VALUE))
                }
            }
        }

        val contextTypes = stringSet("contextTypes")
        val contextIds = stringSet("contextIds")
        val documentIds = stringSet("documentIds")
        val documentOrigins = stringSet("documentOrigins")
        val documentUrls = stringSet("documentUrls")
        val frameIds = intSet("frameIds")
        val tabIds = intSet("tabIds")
        val windowIds = intSet("windowIds")
        val hasIncognitoFilter = filter.has("incognito")
        val expectedIncognito = filter.optBoolean("incognito", false)

        val result = JSONArray()
        for (ctx in candidates) {
            if (contextTypes != null && ctx.optString("contextType") !in contextTypes) continue
            if (contextIds != null && ctx.optString("contextId") !in contextIds) continue
            if (documentIds != null && ctx.optString("documentId") !in documentIds) continue
            if (documentOrigins != null && ctx.optString("documentOrigin") !in documentOrigins) continue
            if (documentUrls != null && ctx.optString("documentUrl") !in documentUrls) continue
            if (frameIds != null && ctx.optInt("frameId", -1) !in frameIds) continue
            if (tabIds != null && ctx.optInt("tabId", -1) !in tabIds) continue
            if (windowIds != null && ctx.optInt("windowId", -1) !in windowIds) continue
            if (hasIncognitoFilter && ctx.optBoolean("incognito", false) != expectedIncognito) continue
            result.put(ctx)
        }
        return result
    }

    private suspend fun handleSubtleCryptoHost(extId: String, op: String, args: JSONArray): Any {
        val req = args.optJSONObject(0) ?: throw IllegalArgumentException("Missing crypto payload")
        return webViewIdbProxy.dispatchAsync(extId, "crypto.$op", req)
    }

    private suspend fun handleIndexedDbHost(extId: String, op: String, args: JSONArray): Any {
        val req = args.optJSONObject(0) ?: JSONObject()
        // Primary: execute on real Android System WebView (Chromium Blink + LevelDB) IndexedDB
        // using non-blocking CompletableDeferred coroutines (zero Dispatchers.IO thread starvation).
        // Fallback: SQLite ExtensionIndexedDbStore only if WebView proxy cannot initialize (e.g. JVM tests).
        try {
            return webViewIdbProxy.dispatchAsync(extId, op, req)
        } catch (t: Throwable) {
            val msg = t.message.orEmpty()
            val isProxyInfraFailure = msg.startsWith("WEBVIEW_IDB_PROXY_UNAVAILABLE") ||
                msg.startsWith("WEBVIEW_IDB_PROXY_INIT_TIMEOUT") ||
                t is NoClassDefFoundError ||
                t is UnsatisfiedLinkError
            if (!isProxyInfraFailure) throw t
        }
        val dbName = req.optString("dbName", "")
        val storeName = req.optString("storeName", "")
        val indexName = req.optString("indexName", "").takeIf { it.isNotEmpty() }
        val query = req.optJSONObject("query")
        return when (op) {
            "databases" -> indexedDbStore.listDatabases(extId)
            "open" -> {
                val reqVer = if (req.has("version") && !req.isNull("version")) req.optLong("version") else null
                indexedDbStore.openDatabase(extId, dbName, reqVer)
            }
            "commitUpgrade" -> indexedDbStore.commitUpgrade(extId, dbName, req.optLong("version", 1L))
            "deleteDatabase" -> indexedDbStore.deleteDatabase(extId, dbName)
            "createObjectStore" -> indexedDbStore.createObjectStore(
                extId = extId,
                dbName = dbName,
                storeName = storeName,
                keyPathAny = if (req.has("keyPath") && !req.isNull("keyPath")) req.opt("keyPath") else null,
                autoIncrement = req.optBoolean("autoIncrement", false)
            )
            "deleteObjectStore" -> indexedDbStore.deleteObjectStore(extId, dbName, storeName)
            "createIndex" -> indexedDbStore.createIndex(
                extId = extId,
                dbName = dbName,
                storeName = storeName,
                indexName = indexName ?: throw IllegalArgumentException("DataError: Index name is required"),
                keyPathAny = if (req.has("keyPath") && !req.isNull("keyPath")) req.opt("keyPath") else null,
                unique = req.optBoolean("unique", false),
                multiEntry = req.optBoolean("multiEntry", false)
            )
            "deleteIndex" -> indexedDbStore.deleteIndex(
                extId = extId,
                dbName = dbName,
                storeName = storeName,
                indexName = indexName ?: throw IllegalArgumentException("DataError: Index name is required")
            )
            "put", "add" -> indexedDbStore.putRecord(
                extId = extId,
                dbName = dbName,
                storeName = storeName,
                rawValue = if (req.has("value")) req.opt("value") else null,
                hasExplicitKey = req.has("hasExplicitKey") && req.optBoolean("hasExplicitKey", false),
                explicitKey = if (req.has("key")) req.opt("key") else null,
                isAddOnly = op == "add"
            )
            "get" -> indexedDbStore.getRecord(extId, dbName, storeName, query, indexName, keysOnly = false)
            "getKey" -> indexedDbStore.getRecord(extId, dbName, storeName, query, indexName, keysOnly = true)
            "getAll" -> indexedDbStore.getAll(
                extId = extId,
                dbName = dbName,
                storeName = storeName,
                query = query,
                countLimit = if (req.has("count") && !req.isNull("count")) req.optInt("count") else null,
                indexName = indexName,
                keysOnly = false,
                direction = req.optString("direction", "next")
            )
            "getAllKeys" -> indexedDbStore.getAll(
                extId = extId,
                dbName = dbName,
                storeName = storeName,
                query = query,
                countLimit = if (req.has("count") && !req.isNull("count")) req.optInt("count") else null,
                indexName = indexName,
                keysOnly = true,
                direction = req.optString("direction", "next")
            )
            "cursor" -> indexedDbStore.getCursorEntries(
                extId = extId,
                dbName = dbName,
                storeName = storeName,
                query = query,
                indexName = indexName,
                direction = req.optString("direction", "next")
            )
            "count" -> indexedDbStore.count(extId, dbName, storeName, query, indexName)
            "delete" -> indexedDbStore.deleteRecord(extId, dbName, storeName, query)
            "clear" -> indexedDbStore.clearStore(extId, dbName, storeName)
            else -> throw IllegalArgumentException("Unsupported indexeddb operation: $op")
        }
    }

    private fun handleCachesHost(extId: String, op: String, args: JSONArray): Any {
        val req = args.optJSONObject(0) ?: JSONObject()
        val cacheName = req.optString("cacheName", "")
        val url = req.optString("url", "")
        return when (op) {
            "open" -> cacheStore.openCache(extId, cacheName)
            "has" -> JSONObject().put("exists", cacheStore.hasCache(extId, cacheName))
            "keys" -> cacheStore.listCaches(extId)
            "deleteCache" -> JSONObject().put("deleted", cacheStore.deleteCache(extId, cacheName))
            "put" -> cacheStore.putEntry(
                extId = extId,
                cacheName = cacheName,
                url = url,
                status = req.optInt("status", 200),
                statusText = req.optString("statusText", "OK"),
                headersJson = (req.optJSONObject("headers") ?: JSONObject()).toString(),
                bodyBase64 = req.optString("bodyBase64", "")
            )
            "match" -> cacheStore.matchEntry(extId, cacheName, url)
            "matchAll" -> cacheStore.matchAll(extId, cacheName, url.takeIf { it.isNotEmpty() })
            "matchGlobal" -> cacheStore.matchAcrossAll(extId, url, cacheName.takeIf { it.isNotEmpty() })
            "delete" -> JSONObject().put("deleted", cacheStore.deleteEntry(extId, cacheName, url))
            "entryKeys" -> cacheStore.listKeys(extId, cacheName, url.takeIf { it.isNotEmpty() })
            else -> throw IllegalArgumentException("Unsupported caches operation: $op")
        }
    }

    companion object {
        internal fun buildTabMessagePayload(rawMessage: Any?, options: JSONObject?): JSONObject {
            val messageVal = rawMessage ?: JSONObject()
            val baseMessage = if (messageVal is JSONObject) {
                messageVal
            } else {
                JSONObject().put("__is_wrapped__", true).put("value", messageVal)
            }
            val targetFrameId = options
                ?.takeIf { it.has("frameId") && !it.isNull("frameId") }
                ?.optInt("frameId", -1)
                ?.takeIf { it >= 0 }
            val targetDocumentId = options
                ?.optString("documentId", "")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (targetFrameId != null && targetDocumentId != null) {
                throw IllegalArgumentException("Cannot specify both frameId and documentId.")
            }
            return if (targetFrameId != null || targetDocumentId != null) {
                JSONObject().apply {
                    put("__payload__", baseMessage)
                    if (targetFrameId != null) put("__targetFrameId__", targetFrameId)
                    if (targetDocumentId != null) put("__targetDocumentId__", targetDocumentId)
                }
            } else {
                baseMessage
            }
        }
    }
}
