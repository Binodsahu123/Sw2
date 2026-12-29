package com.swift.browser.extensionengine

import android.content.Context
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import androidx.webkit.JavaScriptReplyProxy
import com.swift.browser.extensionengine.nativecore.WebViewExtensionWorldBridge
import java.util.concurrent.ConcurrentHashMap
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit

interface BrowserDelegate {
    fun queryTabs(queryInfo: JSONObject): JSONArray
    fun createTab(url: String, active: Boolean)
    fun removeTab(tabId: String)
    fun reloadTab(tabId: String)
    fun updateTab(tabId: String, url: String)
    fun showNotification(title: String, message: String)
    fun downloadFile(url: String, filename: String?)
    fun getActiveTabId(): String?
    /** Returns the canonical tab WebView when the browser host exposes one. */
    fun getWebView(tabId: String): WebView? = null
    fun executeScriptOnTab(tabId: String, code: String, callback: (String?) -> Unit)
    /** Provider-native frame/world-aware execution. Implementations should use a real isolated
     * execution world where available and return one result per selected frame. */
    fun executeExtensionScript(
        extensionId: String,
        target: ScriptExecutionTarget,
        code: String,
        isFunction: Boolean,
        argsJson: String,
        callback: (JSONArray?, String?) -> Unit
    ) {
        callback(null, "SCRIPTING_TARGETED_EXECUTION_UNSUPPORTED")
    }
    fun checkExtensionPermission(extensionId: String, permission: String, callback: (Boolean) -> Unit)
}

class RuntimeBridge(
    val context: Context,
    val webView: WebView?,
    val storageManager: StorageManager,
    val storageBackend: ExtensionStorageBackend,
    val messageBus: MessageBus,
    var delegate: BrowserDelegate?,
    val backgroundScriptManager: BackgroundScriptManager? = null,
    val eventManager: EventManager,
    val tabId: String? = null,
    val frameId: Int? = null,
    /** Browser-owned document identity captured at bridge creation. */
    val documentId: String? = null,
    val portManager: PortManager? = null,
    val tabBridge: TabBridge? = null,
    val registry: ExtensionRegistry,
    val permissionManager: PermissionManager,
    val isPrivate: Boolean = false,
    val privateSessionId: String? = null,
    val permissionsAdapter: ExtensionPermissionAdapter,
    val dnrAdapter: ExtensionDnrAdapter,
    val webRequestAdapter: ExtensionWebRequestAdapter,
    val scriptingAdapter: ExtensionScriptingAdapter,
    val actionAdapter: ExtensionActionAdapter,
    val contextMenusAdapter: ExtensionContextMenusAdapter,
    val commandsAdapter: ExtensionCommandsAdapter,
    val omniboxAdapter: ExtensionOmniboxAdapter,
    val sidePanelAdapter: ExtensionSidePanelAdapter,
    val managementAdapter: ExtensionManagementAdapter,
    val topSitesAdapter: ExtensionTopSitesAdapter,
    val idleAdapter: ExtensionIdleAdapter,
    val ttsAdapter: ExtensionTtsAdapter,
    val searchAdapter: ExtensionSearchAdapter,
    val alarmsAdapter: ExtensionAlarmsAdapter,
    val systemAdapter: ExtensionSystemAdapter,
    val notificationsAdapter: ExtensionNotificationsAdapter,
    /** Canonical browser-core services shared with the browser UI. */
    val coreServices: BrowserCoreServices,
    val webNavigationAdapter: ExtensionWebNavigationAdapter,
    val tabsAdapter: ExtensionTabsAdapter,
    val windowsAdapter: ExtensionWindowsAdapter,
    val tabGroupsAdapter: ExtensionTabGroupsAdapter,
    val sessionsAdapter: ExtensionSessionsAdapter,
    val cookieAdapter: ExtensionCookieAdapter,
    val bookmarksAdapter: ExtensionBookmarksAdapter,
    val historyAdapter: ExtensionHistoryAdapter,
    val downloadsAdapter: ExtensionDownloadsAdapter,
    val browsingDataAdapter: ExtensionBrowsingDataAdapter,
    val privacyAdapter: ExtensionPrivacyAdapter,
    val contentSettingsAdapter: ExtensionContentSettingsAdapter,
    val offscreenAdapter: ExtensionOffscreenAdapter,
    val userScriptsAdapter: ExtensionUserScriptsAdapter,
    val powerAdapter: ExtensionPowerAdapter,
    val debuggerAdapter: com.swift.browser.extensionengine.chromedebugger.ChromeDebuggerAdapter? = null,
    val serviceWorkerEventDispatcher: ServiceWorkerEventDispatcher? = null,
    val messageRouter: ExtensionMessageRouter? = null,
    val contextTypeOverride: ExtensionContextType? = null,
    val forcedOwnExtensionId: String? = null,
    val serviceWorkerRegistry: ServiceWorkerRegistry? = null,
    val serviceWorkerWakeController: ServiceWorkerWakeController? = null,
    val onReloadRequested: ((String) -> Unit)? = null,
    val proxyAdapter: ExtensionProxyAdapter? = null,
    val fontSettingsAdapter: ExtensionFontSettingsAdapter? = null,
    val registerOnMessageBus: Boolean = true
) : MessageListener, PortConnectionListener {

    internal sealed interface PrivilegedFetchDecision {
        data object Allow : PrivilegedFetchDecision
        data object FallbackToNativeFetch : PrivilegedFetchDecision
        data class Deny(val reason: String) : PrivilegedFetchDecision
    }

    companion object {
        private const val MAX_FETCH_RESPONSE_BYTES = 32 * 1024 * 1024 // 32 MB safety cap
        private const val API_BRIDGE_TIMEOUT_MS = 35_000L
        private val activeExtensionContexts = ConcurrentHashMap<String, WeakReference<RuntimeBridge>>()

        internal const val CORS_FALLBACK_KEY = "__orionFallbackToNativeFetch"

        internal fun evaluatePrivilegedFetchAccess(
            isPrivilegedContext: Boolean,
            extensionExists: Boolean,
            explicitlyBlocked: Boolean,
            hasHostAccess: Boolean
        ): PrivilegedFetchDecision {
            if (!isPrivilegedContext) return PrivilegedFetchDecision.Deny("CORS_HOST_PERMISSION_DENIED")
            if (!extensionExists) return PrivilegedFetchDecision.Deny("EXTENSION_NOT_FOUND")
            if (explicitlyBlocked) return PrivilegedFetchDecision.Deny("CORS_HOST_PERMISSION_DENIED")
            if (!hasHostAccess) return PrivilegedFetchDecision.FallbackToNativeFetch
            return PrivilegedFetchDecision.Allow
        }

        /** Snapshot live extension-page contexts for MV3 ServiceWorkerClients/runtime.getContexts. */
        fun activeContextSnapshots(extensionId: String): List<JSONObject> {
            val cleanId = extensionId.lowercase().trim()
            if (cleanId.isBlank()) return emptyList()
            val snapshots = mutableListOf<JSONObject>()
            activeExtensionContexts.entries.toList().forEach { (key, ref) ->
                val bridge = ref.get()
                if (bridge == null) {
                    activeExtensionContexts.remove(key, ref)
                } else if (bridge.registeredContextExtensionId == cleanId) {
                    bridge.buildActiveContextSnapshot()?.let(snapshots::add)
                }
            }
            return snapshots
        }

        private val sharedFetchClient: OkHttpClient by lazy {
            ExtensionProxyAdapter.registerManagedOkHttpClient(
                ExtensionProxyAdapter.applyToOkHttpBuilder(
                    OkHttpClient.Builder()
                        .connectTimeout(20, TimeUnit.SECONDS)
                        .readTimeout(30, TimeUnit.SECONDS)
                        .writeTimeout(20, TimeUnit.SECONDS)
                        .pingInterval(15, TimeUnit.SECONDS)
                        .followRedirects(true)
                        .followSslRedirects(true)
                ).build()
            )
        }
    }

    private val bridgeScope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() + kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
            android.util.Log.e("RuntimeBridge", "Uncaught coroutine exception in RuntimeBridge", t)
        }
    )
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile
    private var cachedWebViewUrl: String? = null
    @Volatile
    private var cachedOwnExtensionId: String? = forcedOwnExtensionId?.trim()?.takeIf { it.isNotBlank() }
    /** Optional per-extension isolated-world reply proxies for dispatching events/messages into isolated worlds. */
    private val extensionWorldProxies = ConcurrentHashMap<String, JavaScriptReplyProxy>()
    /** Main-frame proxies are tracked separately so ephemeral iframes never clobber the top-frame proxy. */
    private val extensionMainWorldProxies = ConcurrentHashMap<String, JavaScriptReplyProxy>()
    private val openedPortChannels = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var registeredContextKey: String? = null
    @Volatile private var registeredContextExtensionId: String? = null
    @Volatile private var isDisposed: Boolean = false

    private fun runtimeContextTypeLabel(sender: ExtensionSender): String? {
        return when (sender.contextType) {
            ExtensionContextType.POPUP -> "POPUP"
            ExtensionContextType.OPTIONS -> "OPTIONS"
            ExtensionContextType.SIDE_PANEL -> "SIDE_PANEL"
            ExtensionContextType.DEVTOOLS -> "DEVELOPER_TOOLS"
            ExtensionContextType.OFFSCREEN_DOCUMENT -> "OFFSCREEN_DOCUMENT"
            ExtensionContextType.EXTENSION_PAGE -> {
                val u = (sender.url ?: "").lowercase()
                when {
                    u.contains("popup") -> "POPUP"
                    u.contains("options") -> "OPTIONS"
                    u.contains("sidepanel") || u.contains("side_panel") -> "SIDE_PANEL"
                    u.contains("devtools") -> "DEVELOPER_TOOLS"
                    else -> "TAB"
                }
            }
            else -> null
        }
    }

    private fun refreshActiveContextRegistration() {
        val cleanId = (cachedOwnExtensionId
            ?: cachedWebViewUrl?.let { com.swift.browser.extensionengine.origin.ExtensionUrl.parseExtensionUrl(it)?.extensionId })
            ?.lowercase()?.trim().orEmpty()
        if (cleanId.isBlank()) return
        val sender = buildSender(cleanId, cachedWebViewUrl)
        val type = runtimeContextTypeLabel(sender)
        val contextId = type?.let { sender.documentId ?: "${it.lowercase()}_$cleanId" }
        val newKey = if (type != null && contextId != null) "$cleanId|$contextId" else null
        val oldKey = registeredContextKey
        if (oldKey != newKey) {
            if (oldKey != null) activeExtensionContexts.remove(oldKey)
            registeredContextKey = newKey
        }
        registeredContextExtensionId = newKey?.let { cleanId }
        if (newKey != null) activeExtensionContexts[newKey] = WeakReference(this)
    }

    private fun buildActiveContextSnapshot(): JSONObject? {
        val extId = registeredContextExtensionId ?: return null
        val sender = buildSender(extId, cachedWebViewUrl)
        val type = runtimeContextTypeLabel(sender) ?: return null
        val contextId = sender.documentId ?: "${type.lowercase()}_$extId"
        val parsedUrl = sender.url?.let { com.swift.browser.extensionengine.origin.ExtensionUrl.parseExtensionUrl(it) }
        val tabId = sender.tabId?.let { TabIdMapper.getIntId(it) } ?: -1
        val windowId = sender.windowId?.toIntOrNull() ?: if (tabId >= 0) (if (sender.isPrivate) 2 else 1) else -1
        return JSONObject().apply {
            put("contextType", type)
            put("contextId", contextId)
            if (!sender.documentId.isNullOrBlank()) put("documentId", sender.documentId)
            put("documentUrl", if (parsedUrl != null) "chrome-extension://${parsedUrl.extensionId}/${parsedUrl.resourcePath}" else sender.url ?: "chrome-extension://$extId/")
            put("documentOrigin", "chrome-extension://$extId")
            put("frameId", sender.frameId ?: 0)
            put("tabId", tabId)
            put("windowId", windowId)
            put("incognito", sender.isPrivate)
        }
    }

    fun updateCurrentUrl(url: String?) {
        if (!url.isNullOrBlank()) {
            cachedWebViewUrl = url
            if (cachedOwnExtensionId == null) {
                cachedOwnExtensionId = com.swift.browser.extensionengine.origin.ExtensionUrl
                    .parseExtensionUrl(url)?.extensionId
            }
            refreshActiveContextRegistration()
        }
    }

    fun registerWorldReplyProxy(
        extensionId: String,
        proxy: JavaScriptReplyProxy,
        isMainFrame: Boolean = true
    ) {
        val cleanId = extensionId.lowercase().trim()
        if (cleanId.isNotBlank()) {
            if (isMainFrame) {
                extensionMainWorldProxies[cleanId] = proxy
                extensionWorldProxies[cleanId] = proxy
            } else {
                extensionWorldProxies.putIfAbsent(cleanId, proxy)
            }
        }
    }

    internal fun selectWorldReplyProxy(extensionId: String): JavaScriptReplyProxy? {
        val cleanId = extensionId.lowercase().trim()
        if (cleanId.isBlank()) return null
        return extensionMainWorldProxies[cleanId] ?: extensionWorldProxies[cleanId]
    }

    fun clearWorldReplyProxies() {
        extensionMainWorldProxies.clear()
        extensionWorldProxies.clear()
    }

    private fun disconnectPortChannel(
        channelId: String,
        senderExtensionId: String?,
        senderContextType: ExtensionContextType?,
        senderTabId: String?,
        senderFrameId: Int?,
        isPrivateSession: Boolean
    ) {
        val pm = portManager ?: return
        val connection = pm.registry.get(channelId) ?: return
        val targetIsServiceWorker = connection.targetContextType == ExtensionContextType.SERVICE_WORKER &&
            senderContextType != ExtensionContextType.SERVICE_WORKER
        val targetWorker = if (targetIsServiceWorker) {
            serviceWorkerRegistry?.getWorker(connection.targetId)
        } else null
        val shouldQueueDisconnect = targetIsServiceWorker &&
            serviceWorkerEventDispatcher != null &&
            targetWorker != null &&
            (targetWorker.state != ServiceWorkerState.RUNNING || targetWorker.pendingEvents.isNotEmpty())
        pm.disconnect(
            channelId = channelId,
            senderExtensionId = senderExtensionId,
            senderContextType = senderContextType,
            senderTabId = senderTabId,
            senderFrameId = senderFrameId,
            notifyTarget = !shouldQueueDisconnect
        )
        if (shouldQueueDisconnect) {
            serviceWorkerEventDispatcher?.dispatchPortDisconnectEvent(
                extensionId = connection.targetId,
                channelId = channelId,
                isPrivate = isPrivateSession
            )
        }
    }

    fun dispose() {
        isDisposed = true
        val remainingChannels = openedPortChannels.toList()
        openedPortChannels.clear()
        val pm = portManager
        if (pm != null && remainingChannels.isNotEmpty()) {
            remainingChannels.forEach { channelId ->
                runCatching {
                    val conn = pm.registry.get(channelId)
                    disconnectPortChannel(
                        channelId = channelId,
                        senderExtensionId = conn?.sender?.extensionId ?: conn?.senderId,
                        senderContextType = conn?.sender?.contextType,
                        senderTabId = conn?.sender?.tabId ?: tabId,
                        senderFrameId = conn?.sender?.frameId ?: frameId,
                        isPrivateSession = conn?.sender?.isPrivate ?: isPrivate
                    )
                }
            }
        }
        bridgeScope.cancel()
        pendingBridgeRequests.values.forEach { pending -> pending.timeoutRunnable?.let { mainHandler.removeCallbacks(it) } }
        pendingBridgeRequests.clear()
        registeredContextKey?.let { activeExtensionContexts.remove(it) }
        registeredContextKey = null
        registeredContextExtensionId = null
        messageBus.unregisterListener(this)
        messageBus.unregisterPortListener(this)
        clearWorldReplyProxies()
    }

    private fun safeWebViewUrl(): String? {
        val view = webView ?: return cachedWebViewUrl
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            val live = runCatching { view.url }.getOrNull()
            if (!live.isNullOrBlank()) {
                cachedWebViewUrl = live
            }
            return live ?: cachedWebViewUrl
        }
        return cachedWebViewUrl
    }

    private suspend fun resolveWebViewUrl(explicitUrl: String? = null): String? {
        explicitUrl?.takeIf { it.isNotBlank() && it != "about:blank" }?.let { return it }
        val view = webView ?: return cachedWebViewUrl
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return safeWebViewUrl()
        }
        val live = withContext(Dispatchers.Main.immediate) {
            runCatching { view.url }.getOrNull()
        }
        if (!live.isNullOrBlank() && live != "about:blank") {
            updateCurrentUrl(live)
            return live
        }
        return cachedWebViewUrl
    }

    private data class PendingBridgeRequest(
        val tabId: String?,
        val frameId: Int,
        val documentId: String?,
        val replyProxy: JavaScriptReplyProxy? = null,
        val extensionId: String,
        val apiName: String,
        val context: String,
        val createdAt: Long,
        var timeoutRunnable: Runnable? = null
    )
    private val pendingBridgeRequests = ConcurrentHashMap<String, PendingBridgeRequest>()

    val jsEventRegistry = ExtensionJsEventRegistry(eventManager, webRequestAdapter, registry)

    val jsRouter = ExtensionJsBridgeRouter(
        registry = registry,
        permissionAdapter = permissionsAdapter,
        storageBackend = storageBackend,
        messageBus = messageBus,
        eventManager = eventManager,
        tabsAdapter = tabsAdapter,
        windowsAdapter = windowsAdapter,
        tabGroupsAdapter = tabGroupsAdapter,
        sessionsAdapter = sessionsAdapter,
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
        browsingDataAdapter = browsingDataAdapter,
        context = context,
        delegate = delegate,
        webNavigationAdapter = webNavigationAdapter,
        privacyAdapter = privacyAdapter,
        contentSettingsAdapter = contentSettingsAdapter,
        offscreenAdapter = offscreenAdapter,
        userScriptsAdapter = userScriptsAdapter,
        powerAdapter = powerAdapter,
        debuggerAdapter = debuggerAdapter,
        serviceWorkerRegistry = serviceWorkerRegistry,
        onReloadRequested = onReloadRequested,
        proxyAdapter = proxyAdapter,
        fontSettingsAdapter = fontSettingsAdapter
    )

    var onWorkerCrash: ((String, String) -> Unit)? = null

    init {
        permissionsAdapter.setRegistry(registry)
        permissionsAdapter.setEventManager(eventManager)
        alarmsAdapter.serviceWorkerEventDispatcher = serviceWorkerEventDispatcher
        if (registerOnMessageBus) {
            messageBus.registerListener(this)
            messageBus.registerPortListener(this)
        }
        scriptingAdapter.setFrameTargetRegistry(webNavigationAdapter.stateMachine)
    }

    fun buildSender(extensionId: String, resolvedUrl: String? = null): ExtensionSender {
        val rawUrl = resolvedUrl ?: safeWebViewUrl()
        val parsedExtUrl = com.swift.browser.extensionengine.origin.ExtensionUrl.parseExtensionUrl(rawUrl)
        val isExtUrl = parsedExtUrl != null
        val url = if (parsedExtUrl != null && parsedExtUrl.isWebViewUrl && rawUrl != null) {
            val suffixIdx = rawUrl.indexOfAny(charArrayOf('?', '#'))
            if (suffixIdx >= 0) parsedExtUrl.canonicalUrl + rawUrl.substring(suffixIdx) else parsedExtUrl.canonicalUrl
        } else {
            rawUrl
        }
        val contextType = contextTypeOverride ?: when {
            isExtUrl -> {
                val lower = (url ?: "").lowercase()
                when {
                    lower.contains("popup") -> ExtensionContextType.POPUP
                    lower.contains("options") -> ExtensionContextType.OPTIONS
                    lower.contains("sidepanel") || lower.contains("side_panel") -> ExtensionContextType.SIDE_PANEL
                    lower.contains("devtools") -> ExtensionContextType.DEVTOOLS
                    lower.contains("background") -> ExtensionContextType.BACKGROUND
                    else -> ExtensionContextType.EXTENSION_PAGE
                }
            }
            tabId != null -> ExtensionContextType.CONTENT_SCRIPT
            else -> ExtensionContextType.WEB_PAGE
        }
        val origin = when {
            parsedExtUrl != null -> "chrome-extension://${parsedExtUrl.extensionId}"
            url != null && url.startsWith("http") -> {
                val uri = android.net.Uri.parse(url)
                "${uri.scheme}://${uri.host}${if (uri.port > 0 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""}"
            }
            else -> url
        }

        val effectiveTabId = when (contextType) {
            ExtensionContextType.SERVICE_WORKER,
            ExtensionContextType.BACKGROUND,
            ExtensionContextType.OFFSCREEN_DOCUMENT -> null
            ExtensionContextType.POPUP,
            ExtensionContextType.OPTIONS,
            ExtensionContextType.SIDE_PANEL,
            ExtensionContextType.DEVTOOLS,
            ExtensionContextType.EXTENSION_PAGE -> tabId
            else -> tabId ?: delegate?.getActiveTabId()
        }

        val effectiveUrl = when {
            !url.isNullOrBlank() && url != "about:blank" -> url
            contextType == ExtensionContextType.SERVICE_WORKER -> {
                val swPath = registry.getExtension(extensionId)?.backgroundSpec?.serviceWorker
                    ?.trim()?.removePrefix("/")?.ifBlank { "background.js" } ?: "background.js"
                "chrome-extension://$extensionId/$swPath"
            }
            contextType == ExtensionContextType.BACKGROUND ||
                contextType == ExtensionContextType.POPUP ||
                contextType == ExtensionContextType.OPTIONS ||
                contextType == ExtensionContextType.SIDE_PANEL ||
                contextType == ExtensionContextType.DEVTOOLS ||
                contextType == ExtensionContextType.OFFSCREEN_DOCUMENT ||
                contextType == ExtensionContextType.EXTENSION_PAGE ||
                ownExtensionId != null -> "chrome-extension://$extensionId/"
            effectiveTabId != null -> findTabUrl(effectiveTabId) ?: url
            else -> url
        }
        val effectiveOrigin = when {
            parsedExtUrl != null -> "chrome-extension://${parsedExtUrl.extensionId}"
            !origin.isNullOrBlank() && origin != "about:blank" -> origin
            !effectiveUrl.isNullOrBlank() -> com.swift.browser.extensionengine.origin.ExtensionUrl.extractOrigin(effectiveUrl) ?: origin
            else -> origin
        }

        val effectiveFrameId = frameId ?: 0
        val effectiveDocumentId = documentId ?: effectiveTabId?.let { id ->
            webNavigationAdapter.stateMachine.getFrameIdentity(id, effectiveFrameId)?.documentId
        }
        return ExtensionSender(
            extensionId = extensionId,
            tabId = effectiveTabId,
            windowId = null,
            frameId = effectiveFrameId,
            documentId = effectiveDocumentId,
            url = effectiveUrl,
            origin = effectiveOrigin,
            contextType = contextType,
            isPrivate = isPrivate,
            privateSessionId = privateSessionId
        )
    }

    private fun findTabUrl(targetTabId: String): String? {
        val targetIntId = TabIdMapper.getIntId(targetTabId)
        val allTabs = runCatching { delegate?.queryTabs(JSONObject()) }.getOrNull() ?: return null
        for (i in 0 until allTabs.length()) {
            val t = allTabs.optJSONObject(i) ?: continue
            val tabInt = t.optInt("id", Int.MIN_VALUE)
            val tabUuid = t.optString("uuid", "")
            val idStr = t.opt("id")?.toString().orEmpty()
            if (tabInt == targetIntId || tabUuid == targetTabId || idStr == targetTabId) {
                val tabUrl = t.optString("url", "")
                if (tabUrl.isNotBlank() && tabUrl != "about:blank") return tabUrl
            }
        }
        return null
    }

    private fun validateCaller(extensionId: String, resolvedUrl: String? = null): Boolean {
        val cleanId = extensionId.lowercase().trim()
        if (cleanId.isBlank()) return false

        val ext = registry.getExtension(cleanId) ?: return false
        if (!registry.isExtensionEnabled(cleanId)) return false

        if (isPrivate && !permissionsAdapter.isAllowedInPrivate(cleanId)) {
            return false
        }

        // If this bridge is bound directly to an extension UI surface (Popup, Options, SidePanel, Background)
        if (ownExtensionId != null && ownExtensionId.equals(cleanId, ignoreCase = true)) {
            return true
        }

        // Native service workers intentionally have no WebView. Their caller
        // identity is established by the execution backend, so require extension
        // registration/enablement above but do not demand a page URL or host permission.
        if (webView == null && (contextTypeOverride == ExtensionContextType.SERVICE_WORKER ||
                    contextTypeOverride == ExtensionContextType.BACKGROUND)) {
            return true
        }

        val url = resolvedUrl ?: safeWebViewUrl()
        if (url.isNullOrBlank() || url == "about:blank") {
            // When document is starting or within an extension context
            if (contextTypeOverride != null && contextTypeOverride != ExtensionContextType.WEB_PAGE) {
                return true
            }
            return false
        }

        val lowerUrl = url.lowercase().trim()
        if (lowerUrl.startsWith("file://") || lowerUrl.startsWith("content://")) {
            return false
        }

        val urlResult = com.swift.browser.extensionengine.origin.ExtensionUrl.parseExtensionUrl(url)
        if (urlResult != null && urlResult.extensionId.equals(cleanId, ignoreCase = true)) {
            if (urlResult.isSandbox || com.swift.browser.extensionengine.origin.ExtensionOriginValidator.validate(
                    extensionId = cleanId,
                    urlStr = url,
                    expectedContext = com.swift.browser.extensionengine.security.ExtensionPageType.EXTENSION_PAGE,
                    isPrivate = isPrivate,
                    registry = registry,
                    permissionManager = permissionManager
                ) == com.swift.browser.extensionengine.origin.ExtensionOriginValidator.ValidationResult.SANDBOX_PAGE_ISOLATED
            ) {
                return false
            }
            return true
        }

        if (permissionManager.hasHostPermission(cleanId, ext.hostPermissions, ext.permissions, url)) {
            return true
        }
        // In MV2/MV3, content scripts matched by manifest content_scripts[].matches automatically
        // have access to runtime/storage/i18n APIs on that page without duplicating host_permissions.
        if (ext.contentScripts.any { it.matchesUrl(url) }) {
            return true
        }
        return false
    }


    /** Entry point used by the origin-scoped WebMessage transport. */
    fun postWebMessage(
        payloadJsonStr: String,
        callbackId: String = "",
        replyProxy: JavaScriptReplyProxy? = null,
        resolvedSourceUrl: String? = null,
        isMainFrame: Boolean = true
    ) {
        postMessageInternal(payloadJsonStr, callbackId, replyProxy, resolvedSourceUrl, isMainFrame)
    }

    @JavascriptInterface
    fun postMessage(payloadJsonStr: String, callbackId: String) {
        postMessageInternal(payloadJsonStr, callbackId, null)
    }

    @JavascriptInterface
    fun postMessage(
        payloadJsonStr: String,
        callbackId: String,
        replyProxy: JavaScriptReplyProxy?
    ) {
        postMessageInternal(payloadJsonStr, callbackId, replyProxy)
    }

    private fun postMessageInternal(
        payloadJsonStr: String,
        callbackId: String,
        replyProxy: JavaScriptReplyProxy? = null,
        resolvedSourceUrl: String? = null,
        isMainFrame: Boolean = true
    ) {
        val root = try {
            JSONObject(payloadJsonStr)
        } catch (e: Exception) {
            if (callbackId.isNotBlank()) {
                val errMsg = "INVALID_JSON: ${e.message ?: "Malformed bridge payload"}"
                mainHandler.post {
                    try {
                        if (replyProxy != null) {
                            replyProxy.postMessage(
                                JSONObject().put("type", "api-response")
                                    .put("callbackId", callbackId)
                                    .put("error", errMsg)
                                    .toString()
                            )
                        } else {
                            webView?.evaluateJavascript(
                                "window._extResponse(${JSONObject.quote(callbackId)}, ${JSONObject.quote(errMsg)}, null)",
                                null
                            )
                        }
                    } catch (postErr: Exception) {
                        postErr.printStackTrace()
                    }
                }
            }
            return
        }

        val api = root.optString("api", "")
        val extensionId = root.optString("extensionId", "")
        val args = root.optJSONArray("args") ?: JSONArray()
        val runtimeGenerationId = root.optString("runtimeGenerationId", "gen1")
        val explicitUrl = resolvedSourceUrl?.takeIf { it.isNotBlank() && it != "about:blank" }
            ?: root.optString("pageUrl", "").takeIf { it.isNotBlank() && it != "about:blank" }

        val startTime = System.currentTimeMillis()
        val extName = registry.getExtension(extensionId)?.name ?: extensionId

        bridgeScope.launch {
            val resolvedUrl = resolveWebViewUrl(explicitUrl)
            if (callbackId.isNotBlank()) {
                val requestSender = buildSender(extensionId, resolvedUrl)
                val pending = PendingBridgeRequest(
                    tabId = requestSender.tabId,
                    frameId = requestSender.frameId ?: 0,
                    documentId = requestSender.documentId,
                    replyProxy = replyProxy,
                    extensionId = extensionId,
                    apiName = api,
                    context = requestSender.contextType.name,
                    createdAt = startTime
                )
                pendingBridgeRequests[callbackId] = pending
                val timeout = Runnable {
                    if (pendingBridgeRequests[callbackId] === pending) {
                        val timeoutError = "API_REQUEST_TIMEOUT: $api (requestId=$callbackId)"
                        sendErrorResponse(callbackId, timeoutError)
                    }
                }
                pending.timeoutRunnable = timeout
                mainHandler.postDelayed(timeout, API_BRIDGE_TIMEOUT_MS)
            }
            try {
                if (!validateCaller(extensionId, resolvedUrl)) {
                    val errMsg = "SecurityError: Invalid execution context or missing host permission for extension '$extensionId'."
                    sendErrorResponse(callbackId, errMsg)
                    return@launch
                }
                if (replyProxy != null && extensionId.isNotBlank()) {
                    registerWorldReplyProxy(extensionId, replyProxy, isMainFrame)
                }
                handleApiCall(api, extensionId, args, callbackId, runtimeGenerationId, resolvedUrl)
                
            } catch (e: Exception) {
                e.printStackTrace()
                val errStr = "${e.javaClass.simpleName}: ${e.localizedMessage ?: e.toString()}"
                sendErrorResponse(callbackId, errStr, e.stackTraceToString())
            }
        }
    }

    private suspend fun handleApiCall(
        api: String,
        extensionId: String,
        args: JSONArray,
        callbackId: String,
        runtimeGenerationId: String,
        resolvedUrl: String? = null
    ) {
        val sender = buildSender(extensionId, resolvedUrl)
        if (sender.contextType == ExtensionContextType.SERVICE_WORKER ||
            contextTypeOverride == ExtensionContextType.SERVICE_WORKER
        ) {
            serviceWorkerRegistry?.getWorker(extensionId)?.let { worker ->
                worker.lastActiveTimestamp = System.currentTimeMillis()
            }
        }

        when (api) {
            "event.addListener" -> {
                val eventName = args.optString(0, "")
                val listenerId = args.optString(1, "")
                val filter = args.optJSONObject(2)
                val extraSpec = args.optJSONArray(3)
                jsEventRegistry.addListener(
                    extensionId = extensionId,
                    runtimeGenerationId = runtimeGenerationId,
                    eventName = eventName,
                    listenerId = listenerId,
                    filter = filter,
                    extraInfoSpec = extraSpec,
                    isBackgroundContext = isBackgroundExecutionContext(extensionId)
                )
                sendSuccessResponse(callbackId, JSONObject().put("status", "added"))
            }
            "event.removeListener" -> {
                val eventName = args.optString(0, "")
                val listenerId = args.optString(1, "")
                jsEventRegistry.removeListener(extensionId, eventName, listenerId)
                sendSuccessResponse(callbackId, JSONObject().put("status", "removed"))
            }
            "runtime.sendMessage" -> {
                val targetExtId = if (args.length() > 1 && args.opt(0) is String) args.optString(0) else extensionId
                val rawMsg = if (args.length() > 1 && args.opt(0) is String) args.opt(1) else args.opt(0)
                val message = if (rawMsg is JSONObject) rawMsg else JSONObject().put("__is_wrapped__", true).put("value", rawMsg)

                val router = messageRouter
                if (router != null) {
                    router.handleSendMessage(
                        sender = sender,
                        targetExtensionId = targetExtId,
                        payload = message,
                        callbackId = callbackId,
                        expectsResponse = callbackId.isNotBlank()
                    ) { response, error ->
                        if (error != null) {
                            sendErrorResponse(callbackId, error)
                        } else {
                            sendSuccessResponse(callbackId, response ?: JSONObject())
                        }
                    }
                } else {
                    messageBus.broadcastMessage(sender, message, callbackId)
                }
            }
            "runtime.response", "runtime.sendResponse" -> {
                val targetCallbackId = if (args.length() > 2) args.optString(1, "") else args.optString(0, "")
                val responseData = if (args.length() > 2) (args.opt(2) ?: JSONObject()) else (args.opt(1) ?: JSONObject())
                val router = messageRouter
                if (router != null) {
                    router.handleSendResponse(extensionId, targetCallbackId, responseData)
                }
                messageBus.broadcastResponse(extensionId, targetCallbackId, responseData)
                sendSuccessResponse(callbackId, JSONObject().put("status", "ok"))
            }
            "runtime.noReceiver" -> {
                val targetCallbackId = args.optString(0, "")
                if (targetCallbackId.isNotBlank()) {
                    messageRouter?.scheduleNoReceiver(extensionId, targetCallbackId)
                    messageBus.broadcastResponse(
                        extensionId,
                        targetCallbackId,
                        JSONObject().put("__orionNoReceiver", true)
                    )
                }
                sendSuccessResponse(callbackId, JSONObject().put("status", "ok"))
            }
            "tabs.sendMessage" -> {
                val targetTabIdRaw = args.opt(0)
                val rawMsg = args.opt(1)
                val message = if (rawMsg is JSONObject) rawMsg else JSONObject().put("__is_wrapped__", true).put("value", rawMsg)
                val targetTabId = TabIdMapper.getUuidFromString(targetTabIdRaw?.toString() ?: "")

                val router = messageRouter
                if (router != null) {
                    val options = (args.opt(2) as? JSONObject)
                    val targetFrameId = try {
                        options?.optInt("frameId", -1)?.takeIf { it >= 0 }
                    } catch (_: Exception) { null }
                    val targetDocumentId = options?.optString("documentId", null)?.trim()?.takeIf { !it.isNullOrBlank() }
                    if (targetFrameId != null && targetDocumentId != null) {
                        sendErrorResponse(callbackId, "TAB_MESSAGE_TARGET_CONFLICT")
                        return
                    }
                    router.handleSendMessage(
                        sender = sender,
                        targetExtensionId = extensionId,
                        payload = message,
                        callbackId = callbackId,
                        expectsResponse = callbackId.isNotBlank(),
                        targetTabId = targetTabId,
                        targetFrameId = targetFrameId,
                        targetDocumentId = targetDocumentId
                    ) { response, error ->
                        if (error != null) {
                            sendErrorResponse(callbackId, error)
                        } else {
                            sendSuccessResponse(callbackId, response ?: JSONObject())
                        }
                    }
                } else {
                    messageBus.broadcastMessage(sender, message, callbackId, targetTabId)
                }
            }
            "runtime.portConnect", "tabs.connect" -> {
                val targetExtId = if (api == "tabs.connect") extensionId else args.optString(0, extensionId)
                val channelId = args.optString(1, "")
                val portName = args.optString(2, "")
                val targetTabId = if (api == "tabs.connect") TabIdMapper.getUuidFromString(args.optString(0, "")) else null
                val targetFrameId = if (api == "tabs.connect") args.optInt(3, -1).takeIf { it >= 0 } else null
                val targetDocumentId = if (api == "tabs.connect") args.optString(4, "").trim().ifBlank { null } else null
                if (api == "tabs.connect" && targetFrameId != null && !targetDocumentId.isNullOrBlank()) {
                    sendErrorResponse(callbackId, "INVALID_TARGET: frameId and documentId are mutually exclusive.")
                    return
                }
                val targetContext = if (api == "tabs.connect") {
                    ExtensionContextType.CONTENT_SCRIPT
                } else {
                    val target = registry.getExtension(targetExtId)
                    if (target?.isServiceWorker == true) ExtensionContextType.SERVICE_WORKER else ExtensionContextType.BACKGROUND
                }

                if (portManager != null) {
                    if (targetExtId.isBlank() || registry.getExtension(targetExtId) == null || !registry.isExtensionEnabled(targetExtId)) {
                        sendErrorResponse(callbackId, MessagingError.EXTENSION_NOT_FOUND)
                        return
                    }
                    if (!sender.extensionId.equals(targetExtId, ignoreCase = true)) {
                        val allowed = messageRouter?.checkExternallyConnectable(sender, targetExtId) == true
                        if (!allowed) {
                            sendErrorResponse(callbackId, MessagingError.EXTERNAL_CONNECTION_DENIED)
                            return
                        }
                    }
                    val isServiceWorkerTarget = targetContext == ExtensionContextType.SERVICE_WORKER
                    val isMv2BackgroundTarget = targetContext == ExtensionContextType.BACKGROUND &&
                        registry.getExtension(targetExtId)?.manifestVersion == 2

                    val connectNow = {
                        if (channelId.isNotBlank()) {
                            openedPortChannels.add(channelId)
                        }
                        val targetWorker = if (isServiceWorkerTarget) serviceWorkerRegistry?.getWorker(targetExtId) else null
                        val workerAlreadyRunning = targetWorker?.state == ServiceWorkerState.RUNNING
                        portManager.connect(
                            extensionId = targetExtId,
                            channelId = channelId,
                            portName = portName,
                            senderId = sender.extensionId,
                            sender = sender,
                            tabId = sender.tabId,
                            frameId = sender.frameId,
                            targetContextType = targetContext,
                            targetTabId = targetTabId,
                            targetFrameId = targetFrameId,
                            targetDocumentId = targetDocumentId,
                            emitConnect = !isServiceWorkerTarget
                        )
                        if (isServiceWorkerTarget && !workerAlreadyRunning) {
                            // Clear pre-wake generation so waking a dormant MV3 worker (N -> N+1)
                            // never disconnects the newly opened port before onConnect is delivered.
                            portManager.registry.get(channelId)?.runtimeGenerationId = null
                        }
                        if (isServiceWorkerTarget) {
                            val dispatcher = serviceWorkerEventDispatcher
                            if (dispatcher != null) {
                                dispatcher.dispatchPortConnectEvent(
                                    extensionId = targetExtId,
                                    channelId = channelId,
                                    portName = portName,
                                    senderId = sender.extensionId,
                                    sender = sender,
                                    isPrivate = sender.isPrivate
                                ) { delivered ->
                                    if (delivered) {
                                        val activeGen = serviceWorkerRegistry?.getWorkerGeneration(targetExtId) ?: 0
                                        if (activeGen > 0) {
                                            portManager.updateRuntimeGeneration(channelId, activeGen)
                                        }
                                    } else {
                                        portManager.disconnect(channelId)
                                    }
                                }
                            }
                        }
                        backgroundScriptManager?.notifyPortActivityChanged(
                            targetExtId, sender.isPrivate, sender.privateSessionId
                        )
                        sendSuccessResponse(callbackId, JSONObject().put("status", "connected"))
                    }

                    if (isMv2BackgroundTarget && backgroundScriptManager != null) {
                        backgroundScriptManager.wakeForMessage(
                            extensionId = targetExtId,
                            bootstrapScript = "",
                            isPrivate = sender.isPrivate,
                            privateSessionId = sender.privateSessionId,
                            permissionManager = permissionManager
                        ) { success ->
                            if (success) connectNow()
                            else sendErrorResponse(callbackId, MessagingError.MESSAGE_TARGET_UNAVAILABLE)
                        }
                    } else {
                        connectNow()
                    }
                }
            }
            "runtime.portPostMessage" -> {
                val channelId = args.optString(0, "")
                val rawMsg = args.opt(1)
                val message = if (rawMsg is JSONObject) rawMsg else JSONObject().put("__is_wrapped__", true).put("value", rawMsg)

                if (portManager != null) {
                    val conn = portManager.registry.get(channelId)
                    val targetIsServiceWorker = conn != null &&
                        conn.targetContextType == ExtensionContextType.SERVICE_WORKER &&
                        sender.contextType != ExtensionContextType.SERVICE_WORKER
                    val targetWorker = if (conn != null && targetIsServiceWorker) {
                        serviceWorkerRegistry?.getWorker(conn.targetId)
                    } else null
                    val shouldQueueForWorker = conn != null &&
                        targetIsServiceWorker &&
                        serviceWorkerEventDispatcher != null &&
                        targetWorker != null &&
                        (targetWorker.state != ServiceWorkerState.RUNNING || targetWorker.pendingEvents.isNotEmpty())

                    if (conn != null && shouldQueueForWorker) {
                        serviceWorkerEventDispatcher.dispatchPortMessageEvent(
                            extensionId = conn.targetId,
                            channelId = channelId,
                            message = message,
                            isPrivate = sender.isPrivate
                        )
                    } else {
                        portManager.postMessage(
                            channelId = channelId,
                            message = message,
                            senderExtensionId = sender.extensionId,
                            senderContextType = sender.contextType,
                            senderTabId = sender.tabId,
                            senderFrameId = sender.frameId
                        )
                    }
                }
                sendSuccessResponse(callbackId, JSONObject().put("status", "sent"))
            }
            "runtime.portDisconnect" -> {
                val channelId = args.optString(0, "")
                openedPortChannels.remove(channelId)
                val connection = portManager?.registry?.get(channelId)
                disconnectPortChannel(
                    channelId = channelId,
                    senderExtensionId = sender.extensionId,
                    senderContextType = sender.contextType,
                    senderTabId = sender.tabId,
                    senderFrameId = sender.frameId,
                    isPrivateSession = sender.isPrivate
                )
                connection?.targetId?.let { targetId ->
                    if (registry.getExtension(targetId)?.manifestVersion == 2) {
                        backgroundScriptManager?.notifyPortActivityChanged(
                            targetId, sender.isPrivate, sender.privateSessionId
                        )
                    }
                }
                sendSuccessResponse(callbackId, JSONObject().put("status", "disconnected"))
            }
            "runtime.getBackgroundPage" -> {
                val ext = registry.getExtension(extensionId)
                if (ext == null || ext.manifestVersion != 2 || ext.backgroundScripts.isEmpty() && ext.backgroundSpec.page.isBlank()) {
                    sendErrorResponse(callbackId, "BACKGROUND_PAGE_UNAVAILABLE")
                    return
                }
                val manager = backgroundScriptManager
                if (manager == null) {
                    sendErrorResponse(callbackId, "BACKGROUND_PAGE_UNAVAILABLE")
                    return
                }
                manager.wakeForMessage(
                    extensionId = extensionId,
                    bootstrapScript = "",
                    isPrivate = isPrivate,
                    privateSessionId = privateSessionId,
                    permissionManager = permissionManager
                ) { ready ->
                    if (ready) {
                        sendSuccessResponse(
                            callbackId,
                            JSONObject().apply {
                                put("available", true)
                                put("extensionId", extensionId)
                                put("url", "chrome-extension://$extensionId/")
                            }
                        )
                    } else {
                        sendErrorResponse(callbackId, "BACKGROUND_PAGE_UNAVAILABLE")
                    }
                }
            }
            "runtime.backgroundPageCall" -> {
                val manager = backgroundScriptManager
                val functionName = args.optString(0, "")
                val callArgs = args.optJSONArray(1) ?: JSONArray()
                if (manager == null) {
                    sendErrorResponse(callbackId, "BACKGROUND_PAGE_UNAVAILABLE")
                    return
                }
                manager.invokeBackgroundFunction(
                    extensionId = extensionId,
                    functionName = functionName,
                    args = callArgs,
                    isPrivate = isPrivate,
                    privateSessionId = privateSessionId
                ) { ok, value, error ->
                    if (ok) sendSuccessResponse(callbackId, value ?: JSONObject.NULL)
                    else sendErrorResponse(callbackId, error ?: "BACKGROUND_PAGE_UNAVAILABLE")
                }
            }
            "runtime.swReady" -> {
                sendSuccessResponse(callbackId, JSONObject().put("status", "ready"))
            }
            "runtime.swFailed" -> {
                val reason = args.optString(0, "Service worker startup failed")
                onWorkerCrash?.invoke(extensionId, reason)
                sendSuccessResponse(callbackId, JSONObject().put("status", "failed"))
            }
            "runtime.reportCrash" -> {
                val reason = args.optString(0, "unknown")
                onWorkerCrash?.invoke(extensionId, reason)
                sendSuccessResponse(callbackId, JSONObject().put("status", "reported"))
            }
            "runtime.keepalive" -> {
                val action = args.optString(0, "").trim()
                val handle = args.optString(1, "").ifBlank { "ka_${System.currentTimeMillis()}" }
                val timeoutMs = args.optLong(2, 30_000L).coerceIn(1_000L, 120_000L)
                val worker = serviceWorkerRegistry?.getWorker(extensionId)
                when (action) {
                    "startWaitUntil", "startKeepalive", "startMessageResponse", "start" -> {
                        serviceWorkerRegistry?.addTimedKeepalive(
                            id = extensionId,
                            reasonType = action.uppercase(),
                            handle = handle,
                            timeoutMs = timeoutMs,
                            owner = "sw-js"
                        )
                    }
                    "endWaitUntil", "endKeepalive", "endMessageResponse", "end" -> {
                        worker?.removeKeepalive(handle)
                    }
                    "ping" -> {
                        worker?.lastActiveTimestamp = System.currentTimeMillis()
                    }
                }
                sendSuccessResponse(callbackId, JSONObject().put("status", "ok"))
            }
            "runtime.fetch" -> {
                val spec = args.optJSONObject(0)
                if (spec == null) {
                    sendErrorResponse(callbackId, "INVALID_FETCH_REQUEST")
                    return
                }
                val result = executePrivilegedExtensionFetch(extensionId, sender, spec)
                if (result.first != null) {
                    sendSuccessResponse(callbackId, result.first!!)
                } else {
                    sendErrorResponse(callbackId, result.second ?: "FETCH_FAILED")
                }
            }
            else -> {
                try {
                    val result = jsRouter.handleCall(sender, api, args, isPrivate, privateSessionId)
                    if (result != null) {
                        sendSuccessResponse(callbackId, result)
                    } else {
                        sendSuccessResponse(callbackId, JSONObject.NULL)
                    }
                } catch (e: Throwable) {
                    sendErrorResponse(callbackId, ApiErrorFormatter.toChromeError(api, e))
                }
            }
        }
    }

    private fun isBackgroundExecutionContext(extensionId: String): Boolean {
        val override = contextTypeOverride
            ?: (webView?.tag as? ExtensionContextType)
        if (override == ExtensionContextType.BACKGROUND || override == ExtensionContextType.SERVICE_WORKER) return true
        val own = ownExtensionId
        return own != null && own.equals(extensionId, ignoreCase = true) &&
            buildSender(own).contextType == ExtensionContextType.BACKGROUND
    }

    val ownExtensionId: String?
        get() {
            cachedOwnExtensionId?.let { return it }
            val forced = forcedOwnExtensionId?.trim()?.takeIf { it.isNotBlank() }
            if (forced != null) {
                cachedOwnExtensionId = forced
                return forced
            }
            val url = safeWebViewUrl() ?: return null
            val res = com.swift.browser.extensionengine.origin.ExtensionUrl.parseExtensionUrl(url)
            if (res?.extensionId != null) {
                cachedOwnExtensionId = res.extensionId
            }
            return res?.extensionId
        }

    override fun canReceiveTabMessage(targetTabId: String): Boolean {
        return !isDisposed && ownExtensionId == null && tabId != null && tabId == targetTabId && webView != null
    }

    override fun canReceiveRuntimeMessage(targetExtensionId: String, sender: ExtensionSender): Boolean {
        if (isDisposed || contextTypeOverride == ExtensionContextType.USER_SCRIPT) return false
        val own = ownExtensionId?.lowercase()?.trim() ?: return false
        val cleanTarget = targetExtensionId.lowercase().trim()
        if (own != cleanTarget || webView == null) return false
        val ownSender = buildSender(own)
        if (sender.contextType == ExtensionContextType.SERVICE_WORKER &&
            ownSender.contextType == ExtensionContextType.SERVICE_WORKER &&
            sender.extensionId.lowercase().trim() == own
        ) {
            return false
        }
        return true
    }

    private fun notifyNoReceiver(resolvedTargetExtId: String, callbackId: String?) {
        if (callbackId.isNullOrBlank()) return
        messageBus.broadcastResponse(
            resolvedTargetExtId,
            callbackId,
            JSONObject().put("__orionNoReceiver", true)
        )
        messageRouter?.scheduleNoReceiver(resolvedTargetExtId, callbackId)
    }

    override fun onStructuredMessageReceived(
        sender: ExtensionSender,
        message: JSONObject,
        callbackId: String?,
        targetTabId: String?
    ) {
        if (isDisposed) return
        val view = webView ?: return
        val tab = tabId

        val targetExtensionId = if (message.has("__targetExtensionId__")) message.optString("__targetExtensionId__") else null
        val explicitTargetTabId = message.optString("__targetTabId__", null)
        val explicitTargetFrameId = if (message.has("__targetFrameId__")) message.optInt("__targetFrameId__", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } else null
        val explicitTargetDocumentId = message.optString("__targetDocumentId__", null)?.trim()?.takeIf { !it.isNullOrBlank() }
        val explicitTargetContextId = message.optString("__targetContextId__", null)?.trim()?.takeIf { !it.isNullOrBlank() }
        val targetContextType = message.optString("__targetContextType__", null)
        val realPayload = message.optJSONObject("__payload__") ?: message

        val ownExtId = ownExtensionId
        if (ownExtId != null) {
            if (targetExtensionId != null && !ownExtId.equals(targetExtensionId, ignoreCase = true)) return
            val ownSender = buildSender(ownExtId)
            if (targetContextType != null && ownSender.contextType.name != targetContextType) return
            if (explicitTargetContextId != null) {
                val ownContextType = runtimeContextTypeLabel(ownSender) ?: ownSender.contextType.name
                val ownContextId = ownSender.documentId ?: "${ownContextType.lowercase()}_$ownExtId"
                if (ownContextId != explicitTargetContextId) return
            }
            // Chrome runtime.sendMessage never echoes back to the same extension context that sent it.
            if (targetContextType == null &&
                sender.extensionId.equals(ownExtId, ignoreCase = true) &&
                sender.contextType == ownSender.contextType &&
                (sender.url == null || ownSender.url == null || sender.url == ownSender.url)
            ) {
                return
            }
        } else {
            val resolvedTargetTab = explicitTargetTabId ?: targetTabId
            if (resolvedTargetTab != null) {
                if (tab != resolvedTargetTab) return
            } else if (tab != null) {
                return
            }
            if (explicitTargetFrameId != null && frameId != explicitTargetFrameId) return
            if (explicitTargetDocumentId != null) {
                val currentDocumentId = documentId
                if (currentDocumentId == null || currentDocumentId != explicitTargetDocumentId) return
            }
        }

        val resolvedTargetExtId = (targetExtensionId ?: ownExtId ?: sender.extensionId).lowercase().trim()

        val posted = view.post {
            if (isDisposed) {
                notifyNoReceiver(resolvedTargetExtId, callbackId)
                return@post
            }
            try {
                val isWrapped = realPayload.optBoolean("__is_wrapped__", false)
                val messageValue: Any = if (isWrapped) {
                    realPayload.opt("value") ?: JSONObject.NULL
                } else {
                    realPayload
                }
                val msgStr = if (isWrapped) {
                    val wrappedVal = realPayload.opt("value")
                    if (wrappedVal is String) {
                        JSONObject.quote(wrappedVal)
                    } else {
                        wrappedVal?.toString() ?: "null"
                    }
                } else {
                    realPayload.toString()
                }
                val senderJsonObj = sender.toJSONObject()

                if (ownExtId == null && tab != null) {
                    dispatchTabContentMessage(
                        view = view,
                        tabId = tab,
                        targetExtId = resolvedTargetExtId,
                        messageValue = messageValue,
                        msgStr = msgStr,
                        senderJsonObj = senderJsonObj,
                        callbackId = callbackId,
                        targetFrameId = explicitTargetFrameId,
                        targetDocumentId = explicitTargetDocumentId
                    )
                    return@post
                }

                dispatchMainWorldOnMessage(
                    view = view,
                    targetExtId = resolvedTargetExtId,
                    msgStr = msgStr,
                    senderJsonObj = senderJsonObj,
                    callbackId = callbackId
                )
            } catch (e: Exception) {
                e.printStackTrace()
                notifyNoReceiver(resolvedTargetExtId, callbackId)
            }
        }
        if (!posted && callbackId != null) {
            notifyNoReceiver(resolvedTargetExtId, callbackId)
        }
    }

    private fun dispatchTabContentMessage(
        view: WebView,
        tabId: String,
        targetExtId: String,
        messageValue: Any,
        msgStr: String,
        senderJsonObj: JSONObject,
        callbackId: String?,
        targetFrameId: Int?,
        targetDocumentId: String?
    ) {
        fun dispatchLegacyProxyOrMainWorld() {
            val worldProxy = if (targetFrameId == null && targetDocumentId == null) {
                selectWorldReplyProxy(targetExtId)
            } else null
            if (worldProxy != null) {
                val envelope = JSONObject().apply {
                    put("type", "ext-on-message")
                    put("extensionId", targetExtId)
                    put("messageJson", msgStr)
                    put("sender", senderJsonObj)
                    if (callbackId != null) put("callbackId", callbackId)
                }
                if (runCatching { worldProxy.postMessage(envelope.toString()) }.isSuccess) {
                    return
                }
            }
            dispatchMainWorldOnMessage(view, targetExtId, msgStr, senderJsonObj, callbackId)
        }

        val target = ScriptExecutionTarget(
            tabId = tabId,
            allFrames = targetFrameId == null && targetDocumentId == null,
            frameIds = if (targetFrameId != null) listOf(targetFrameId) else emptyList(),
            documentIds = targetDocumentId?.let { listOf(it) },
            world = ContentScriptWorld.ISOLATED,
            extensionId = targetExtId
        )
        val dispatchFn = """
            function(extIdArg, msgArg, senderArg, cbIdArg) {
                if (typeof window._extOnMessage !== 'function') return 'NO_HANDLER';
                return window._extOnMessage(extIdArg, msgArg, senderArg, cbIdArg);
            }
        """.trimIndent()
        val execArgs = JSONArray().apply {
            put(targetExtId)
            put(messageValue)
            put(senderJsonObj)
            put(callbackId ?: JSONObject.NULL)
        }
        WebViewExtensionWorldBridge.executeIfReady(
            webView = view,
            tabId = tabId,
            extensionId = targetExtId,
            target = target,
            code = dispatchFn,
            isFunction = true,
            args = execArgs
        ) { results, err ->
            if (isDisposed) {
                notifyNoReceiver(targetExtId, callbackId)
                return@executeIfReady
            }
            if (err == null && results != null) {
                var anyHandled = false
                for (i in 0 until results.length()) {
                    val frameResult = results.optJSONObject(i)?.optString("result", "")
                    if (frameResult == "HANDLED" || frameResult == "ASYNC") {
                        anyHandled = true
                        break
                    }
                }
                if (anyHandled) return@executeIfReady
                // No ready isolated-world frame had an active listener; probe MAIN world before noReceiver.
                dispatchMainWorldOnMessage(view, targetExtId, msgStr, senderJsonObj, callbackId)
                return@executeIfReady
            }
            dispatchLegacyProxyOrMainWorld()
        }
    }

    private fun dispatchMainWorldOnMessage(
        view: WebView,
        targetExtId: String,
        msgStr: String,
        senderJsonObj: JSONObject,
        callbackId: String?
    ) {
        if (isDisposed) {
            notifyNoReceiver(targetExtId, callbackId)
            return
        }
        try {
            val senderJson = senderJsonObj.toString()
            val cbParam = callbackId?.let { JSONObject.quote(it) } ?: "null"
            val targetExtToPass = JSONObject.quote(targetExtId)

            val evalCompleted = java.util.concurrent.atomic.AtomicBoolean(false)
            val evalWatchdog = if (callbackId != null) {
                Runnable {
                    if (evalCompleted.compareAndSet(false, true)) {
                        notifyNoReceiver(targetExtId, callbackId)
                    }
                }
            } else null
            if (evalWatchdog != null) {
                mainHandler.postDelayed(evalWatchdog, 1_500L)
            }

            view.evaluateJavascript(
                "(function(){ if(typeof window._extOnMessage !== 'function'){ return 'NO_HANDLER'; } return window._extOnMessage($targetExtToPass, $msgStr, $senderJson, $cbParam); })()"
            ) { evalRes ->
                if (evalWatchdog != null) mainHandler.removeCallbacks(evalWatchdog)
                if (!evalCompleted.compareAndSet(false, true) && callbackId != null) {
                    return@evaluateJavascript
                }
                if (callbackId != null && (evalRes == null || evalRes == "\"NO_HANDLER\"" || evalRes == "\"NO_LISTENER\"" || evalRes == "null")) {
                    notifyNoReceiver(targetExtId, callbackId)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            notifyNoReceiver(targetExtId, callbackId)
        }
    }

    override fun onMessageReceived(extensionId: String, senderTabId: String?, message: JSONObject, callbackId: String?, targetTabId: String?) {
        val rawSenderJson = message.optJSONObject("__sender__")
        val sender = ExtensionSender(
            extensionId = rawSenderJson?.optString("id", extensionId)?.ifBlank { extensionId } ?: extensionId,
            tabId = senderTabId ?: message.optString("__senderTabId__", "").takeIf { it.isNotBlank() },
            frameId = rawSenderJson?.optInt("frameId", 0) ?: 0,
            documentId = rawSenderJson?.optString("documentId", "")?.takeIf { it.isNotBlank() },
            url = rawSenderJson?.optString("url", "")?.takeIf { it.isNotBlank() },
            origin = rawSenderJson?.optString("origin", "")?.takeIf { it.isNotBlank() }
        )
        onStructuredMessageReceived(sender, message, callbackId, targetTabId)
    }

    override fun onResponseReceived(extensionId: String, callbackId: String, response: Any) {
        // MessageBus reports the responder's extension ID. The callback belongs to
        // the original sender, so route by the pending request rather than requiring
        // the responder to have the same extension ID as this popup/content context.
        val pending = pendingBridgeRequests[callbackId] ?: return
        val ownExtId = ownExtensionId
        if (ownExtId != null && !ownExtId.equals(pending.extensionId, ignoreCase = true)) return
        sendSuccessResponse(callbackId, response)
    }

    private fun matchesTargetContext(targetContextType: ExtensionContextType?): Boolean {
        if (targetContextType == null) return true
        val own = ownExtensionId
        val currentContext = own?.let { buildSender(it).contextType }
            ?: if (tabId != null) ExtensionContextType.CONTENT_SCRIPT else ExtensionContextType.WEB_PAGE
        if (currentContext == targetContextType) return true
        return targetContextType == ExtensionContextType.EXTENSION_PAGE && own != null
    }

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
        val view = webView ?: return
        val own = ownExtensionId
        if (own != null && !own.equals(extensionId, ignoreCase = true)) return
        if (!matchesTargetContext(targetContextType)) return
        if (targetTabId != null && (own == null || tabId != null) && tabId != targetTabId) return
        if (targetFrameId != null && (own == null || frameId != null) && frameId != targetFrameId) return
        if (!targetDocumentId.isNullOrBlank()) {
            val currentDocumentId = own?.let { buildSender(it).documentId } ?: documentId
            if (currentDocumentId != null && currentDocumentId != targetDocumentId) return
        }
        val cleanTargetExtId = extensionId.lowercase().trim()
        view.post {
            try {
                val senderInfoObj = JSONObject().apply {
                    put("id", senderId)
                    put("extensionId", senderId)
                }
                val worldProxy = selectWorldReplyProxy(cleanTargetExtId)
                if (worldProxy != null && own == null) {
                    val envelope = JSONObject().apply {
                        put("type", "ext-port-connect")
                        put("channelId", channelId)
                        put("portName", portName)
                        put("sender", senderInfoObj)
                    }
                    runCatching { worldProxy.postMessage(envelope.toString()) }
                        .onSuccess { return@post }
                }
                val channelJs = JSONObject.quote(channelId)
                val portNameJs = JSONObject.quote(portName)
                val senderInfo = senderInfoObj.toString()
                view.evaluateJavascript(
                    "if(window._extPortConnect) { window._extPortConnect($channelJs, $portNameJs, $senderInfo); }",
                    null
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    override fun onPortMessage(
        channelId: String,
        message: JSONObject,
        targetExtensionId: String?,
        targetContextType: ExtensionContextType?,
        targetTabId: String?,
        targetFrameId: Int?,
        targetDocumentId: String?
    ) {
        val view = webView ?: return
        if (targetExtensionId != null && ownExtensionId != null && !ownExtensionId.equals(targetExtensionId, ignoreCase = true)) return
        if (!matchesTargetContext(targetContextType)) return
        if (targetTabId != null && (ownExtensionId == null || tabId != null) && tabId != targetTabId) return
        if (targetFrameId != null && (ownExtensionId == null || frameId != null) && frameId != targetFrameId) return
        if (!targetDocumentId.isNullOrBlank()) {
            val currentDocumentId = ownExtensionId?.let { buildSender(it).documentId } ?: documentId
            if (currentDocumentId != null && currentDocumentId != targetDocumentId) return
        }
        val cleanTargetExtId = targetExtensionId?.lowercase()?.trim()
        view.post {
            try {
                val isWrapped = message.optBoolean("__is_wrapped__", false)
                val msgStr = if (isWrapped) {
                    val wrappedVal = message.opt("value")
                    if (wrappedVal is String) {
                        JSONObject.quote(wrappedVal)
                    } else {
                        wrappedVal?.toString() ?: "null"
                    }
                } else {
                    message.toString()
                }
                val worldProxy = cleanTargetExtId?.let { selectWorldReplyProxy(it) }
                if (worldProxy != null && ownExtensionId == null) {
                    val envelope = JSONObject().apply {
                        put("type", "ext-port-message")
                        put("channelId", channelId)
                        put("messageJson", msgStr)
                    }
                    runCatching { worldProxy.postMessage(envelope.toString()) }
                        .onSuccess { return@post }
                }
                val channelJs = JSONObject.quote(channelId)
                view.evaluateJavascript(
                    "if(window._extPortMessage) { window._extPortMessage($channelJs, $msgStr); }",
                    null
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    override fun onPortDisconnect(
        channelId: String,
        targetExtensionId: String?,
        targetContextType: ExtensionContextType?,
        targetTabId: String?,
        targetFrameId: Int?,
        targetDocumentId: String?
    ) {
        val view = webView ?: return
        if (targetExtensionId != null && ownExtensionId != null && !ownExtensionId.equals(targetExtensionId, ignoreCase = true)) return
        if (!matchesTargetContext(targetContextType)) return
        if (targetTabId != null && (ownExtensionId == null || tabId != null) && tabId != targetTabId) return
        if (targetFrameId != null && (ownExtensionId == null || frameId != null) && frameId != targetFrameId) return
        if (!targetDocumentId.isNullOrBlank()) {
            val currentDocumentId = ownExtensionId?.let { buildSender(it).documentId } ?: documentId
            if (currentDocumentId != null && currentDocumentId != targetDocumentId) return
        }
        val cleanTargetExtId = targetExtensionId?.lowercase()?.trim()
        view.post {
            try {
                val worldProxy = cleanTargetExtId?.let { selectWorldReplyProxy(it) }
                if (worldProxy != null && ownExtensionId == null) {
                    val envelope = JSONObject().apply {
                        put("type", "ext-port-disconnect")
                        put("channelId", channelId)
                    }
                    runCatching { worldProxy.postMessage(envelope.toString()) }
                        .onSuccess { return@post }
                }
                val channelJs = JSONObject.quote(channelId)
                view.evaluateJavascript(
                    "if(window._extPortDisconnect) { window._extPortDisconnect($channelJs); }",
                    null
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private suspend fun executePrivilegedExtensionFetch(
        extensionId: String,
        sender: ExtensionSender,
        spec: JSONObject
    ): Pair<JSONObject?, String?> {
        val rawUrl = spec.optString("url", "").trim()
        val parsedUri = runCatching { android.net.Uri.parse(rawUrl) }.getOrNull()
        val scheme = parsedUri?.scheme?.lowercase()
        if (rawUrl.isBlank() || (scheme != "http" && scheme != "https")) {
            return null to "INVALID_FETCH_URL"
        }

        // Only extension-owned contexts may invoke privileged CORS-bypass fetch.
        val isPrivilegedContext = ownExtensionId != null || sender.contextType in setOf(
            ExtensionContextType.SERVICE_WORKER,
            ExtensionContextType.BACKGROUND,
            ExtensionContextType.POPUP,
            ExtensionContextType.OPTIONS,
            ExtensionContextType.SIDE_PANEL,
            ExtensionContextType.DEVTOOLS,
            ExtensionContextType.EXTENSION_PAGE,
            ExtensionContextType.OFFSCREEN_DOCUMENT
        )

        val ext = registry.getExtension(extensionId)
        val effectiveTabId = sender.tabId ?: tabId ?: delegate?.getActiveTabId()
        val explicitlyBlocked = ext != null && permissionsAdapter.isHostExplicitlyBlocked(extensionId, rawUrl, isPrivate)
        val hasHostAccess = ext != null && (
            permissionsAdapter.hasHostPermission(
                extensionId = extensionId,
                url = rawUrl,
                isPrivate = isPrivate,
                tabId = effectiveTabId
            ) || (!isPrivate && permissionManager.hasHostPermission(extensionId, ext.hostPermissions, ext.permissions, rawUrl))
        )
        when (
            val decision = evaluatePrivilegedFetchAccess(
                isPrivilegedContext = isPrivilegedContext,
                extensionExists = ext != null,
                explicitlyBlocked = explicitlyBlocked,
                hasHostAccess = hasHostAccess
            )
        ) {
            PrivilegedFetchDecision.Allow -> Unit
            PrivilegedFetchDecision.FallbackToNativeFetch -> {
                return JSONObject().put(CORS_FALLBACK_KEY, true) to null
            }
            is PrivilegedFetchDecision.Deny -> {
                return null to decision.reason
            }
        }

        val method = spec.optString("method", "GET").trim().uppercase().ifBlank { "GET" }
        val allowedMethods = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
        if (method !in allowedMethods) {
            return null to "UNSUPPORTED_HTTP_METHOD"
        }

        val headersObj = spec.optJSONObject("headers")
        val bodyBase64 = if (spec.has("bodyBase64") && !spec.isNull("bodyBase64")) spec.optString("bodyBase64", "") else null
        val bodyText = if (spec.has("body") && !spec.isNull("body")) spec.optString("body", "") else null
        val credentials = spec.optString("credentials", "same-origin").lowercase()
        val redirectMode = spec.optString("redirect", "follow").lowercase()
        val timeoutMs = spec.optLong("timeoutMs", 25_000L).coerceIn(1_000L, 45_000L)

        return withContext(Dispatchers.IO) {
            try {
                val requestBuilder = Request.Builder().url(rawUrl)
                var contentTypeHeader: String? = null
                var hasCookieHeader = false
                if (headersObj != null) {
                    val keys = headersObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = headersObj.optString(key, "")
                        if (key.equals("content-type", ignoreCase = true)) {
                            contentTypeHeader = value
                        }
                        if (key.equals("cookie", ignoreCase = true)) {
                            hasCookieHeader = true
                        }
                        if (!key.equals("host", ignoreCase = true) && !key.equals("content-length", ignoreCase = true)) {
                            runCatching { requestBuilder.header(key, value) }
                        }
                    }
                }
                if (!hasCookieHeader && !isPrivate && credentials != "omit") {
                    val cookie = runCatching { CookieManager.getInstance().getCookie(rawUrl) }.getOrNull()
                    if (!cookie.isNullOrBlank()) {
                        requestBuilder.header("Cookie", cookie)
                    }
                }

                val mediaType = (contentTypeHeader ?: "text/plain; charset=utf-8").toMediaTypeOrNull()
                val reqBody = when {
                    method == "GET" || method == "HEAD" -> null
                    bodyBase64 != null -> {
                        val decoded = Base64.decode(bodyBase64, Base64.DEFAULT)
                        decoded.toRequestBody(mediaType)
                    }
                    bodyText != null -> bodyText.toRequestBody(mediaType)
                    else -> ByteArray(0).toRequestBody(mediaType)
                }
                requestBuilder.method(method, reqBody)

                val client = sharedFetchClient.newBuilder()
                    .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .followRedirects(redirectMode == "follow")
                    .followSslRedirects(redirectMode == "follow")
                    .build()

                client.newCall(requestBuilder.build()).execute().use { response ->
                    if (redirectMode == "error" && response.isRedirect) {
                        return@withContext null to "FETCH_REDIRECT_ERROR"
                    }
                    val respBytes = response.body?.let { body ->
                        val source = body.source()
                        source.request(MAX_FETCH_RESPONSE_BYTES.toLong() + 1L)
                        val buf = source.buffer
                        val count = minOf(buf.size, MAX_FETCH_RESPONSE_BYTES.toLong()).toInt()
                        val out = ByteArray(count)
                        buf.read(out, 0, count)
                        out
                    } ?: ByteArray(0)

                    // Persist Set-Cookie headers back into WebView CookieManager for non-private sessions
                    if (!isPrivate && credentials != "omit") {
                        runCatching {
                            val cm = CookieManager.getInstance()
                            response.headers("Set-Cookie").forEach { setCookie ->
                                cm.setCookie(response.request.url.toString(), setCookie)
                            }
                        }
                    }

                    val respHeaders = JSONObject()
                    for (i in 0 until response.headers.size) {
                        val name = response.headers.name(i)
                        val value = response.headers.value(i)
                        val existing = respHeaders.optString(name.lowercase(), "")
                        if (existing.isEmpty()) {
                            respHeaders.put(name.lowercase(), value)
                        } else {
                            respHeaders.put(name.lowercase(), "$existing, $value")
                        }
                    }

                    val payload = JSONObject().apply {
                        put("ok", response.isSuccessful)
                        put("status", response.code)
                        put("statusText", response.message)
                        put("url", response.request.url.toString())
                        put("redirected", response.priorResponse != null)
                        put("headers", respHeaders)
                        put("bodyBase64", Base64.encodeToString(respBytes, Base64.NO_WRAP))
                    }
                    payload to null
                }
            } catch (e: Throwable) {
                null to (e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun failPendingForDocument(tabId: String?, frameId: Int, documentId: String?, reason: String = DOCUMENT_DESTROYED) {
        val matching = pendingBridgeRequests.entries.filter { (_, pending) ->
            (tabId == null || pending.tabId == tabId) && pending.frameId == frameId &&
                (documentId.isNullOrBlank() || pending.documentId == documentId)
        }
        matching.forEach { (callbackId, _) ->
            if (pendingBridgeRequests.containsKey(callbackId)) sendErrorResponse(callbackId, reason)
        }
        portManager?.cleanupForFrame(tabId ?: this.tabId ?: return, frameId)
    }

    private fun toJsonLiteral(value: Any?): String = when (value) {
        null, is Unit, JSONObject.NULL -> "null"
        is JSONObject, is JSONArray, is Boolean, is Number -> value.toString()
        is String -> JSONObject.quote(value)
        is Map<*, *> -> JSONObject(value.entries.associate { it.key.toString() to wrapJsonValue(it.value) }).toString()
        is Collection<*> -> JSONArray(value.map { wrapJsonValue(it) }).toString()
        else -> JSONObject.quote(value.toString())
    }

    private fun wrapJsonValue(v: Any?): Any? = when (v) {
        null, JSONObject.NULL, is Boolean, is Number, is String, is JSONObject, is JSONArray -> v
        is Map<*, *> -> JSONObject(v.entries.associate { it.key.toString() to wrapJsonValue(it.value) })
        is Collection<*> -> JSONArray(v.map { wrapJsonValue(it) })
        else -> v.toString()
    }

    private fun sendSuccessResponse(callbackId: String, result: Any) {
        // A request may already have timed out or been cancelled. Never deliver a late
        // response to a callback that no longer exists in the originating document.
        val pending = pendingBridgeRequests.remove(callbackId) ?: return
        pending.timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val isCorsFallback = (result as? JSONObject)?.optBoolean(CORS_FALLBACK_KEY, false) == true
        if (!isCorsFallback) {
            val apiCategory = when {
                pending.apiName.startsWith("storage.") || pending.apiName.startsWith("cookies.") -> "STORAGE"
                pending.apiName.startsWith("declarativeNetRequest.") || pending.apiName.startsWith("webRequest.") -> "NETWORK"
                pending.apiName.startsWith("scripting.") -> "CONTENT_SCRIPT"
                else -> "API"
            }
            ExtensionDebuggerEngine.instance.recordEvent(
                ExtensionDiagnosticEvent(
                    extensionId = pending.extensionId,
                    extensionName = registry.getExtension(pending.extensionId)?.name ?: pending.extensionId,
                    context = pending.context,
                    tabId = pending.tabId?.toIntOrNull(),
                    frameId = pending.frameId,
                    documentId = pending.documentId,
                    apiOrEventName = pending.apiName,
                    category = apiCategory,
                    level = "INFO",
                    latencyMs = System.currentTimeMillis() - pending.createdAt,
                    success = true,
                    details = "requestId=$callbackId",
                    requestId = callbackId
                )
            )
        }
        val resStr = toJsonLiteral(result)
        mainHandler.post {
            try {
                val proxy = pending.replyProxy
                if (proxy != null) {
                    proxy.postMessage(
                        JSONObject().put("type", "api-response")
                            .put("callbackId", callbackId)
                            .put("resultJson", resStr)
                            .toString()
                    )
                    return@post
                }
                webView?.evaluateJavascript("window._extResponse(${JSONObject.quote(callbackId)}, null, $resStr)", null)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun sendErrorResponse(callbackId: String, errorMsg: String, stackDetails: String? = null) {
        // Ignore duplicate/late failures after timeout or document teardown.
        val pending = pendingBridgeRequests.remove(callbackId) ?: return
        pending.timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val isExpectedNoReceiver =
            ExtensionErrorCatalog.isExpectedMissingReceiverProbe(pending.apiName, errorMsg)
        val apiCategory = when {
            isExpectedNoReceiver -> "API"
            pending.apiName.startsWith("permissions.") || errorMsg.contains("PERMISSION", ignoreCase = true) ||
                errorMsg.contains("SecurityError", ignoreCase = true) -> "PERMISSION"
            pending.apiName.startsWith("storage.") || pending.apiName.startsWith("cookies.") -> "STORAGE"
            pending.apiName.startsWith("declarativeNetRequest.") || pending.apiName.startsWith("webRequest.") -> "NETWORK"
            pending.apiName.startsWith("scripting.") -> "CONTENT_SCRIPT"
            else -> "API"
        }
        val fullDiagnosticText = listOfNotNull(errorMsg, stackDetails).joinToString("\n")
        val enriched = if (!isExpectedNoReceiver) {
            ExtensionErrorCatalog.enrich(
                message = fullDiagnosticText,
                apiName = pending.apiName,
                fallbackSourceFile = "RuntimeBridge.kt",
                fallbackLineNumber = 1493
            )
        } else null
        val sourceFile = enriched?.sourceFile
        val lineNumber = enriched?.lineNumber
        val columnNumber = enriched?.columnNumber
        ExtensionDebuggerEngine.instance.recordEvent(
            ExtensionDiagnosticEvent(
                extensionId = pending.extensionId,
                extensionName = registry.getExtension(pending.extensionId)?.name ?: pending.extensionId,
                context = pending.context,
                tabId = pending.tabId?.toIntOrNull(),
                frameId = pending.frameId,
                documentId = pending.documentId,
                apiOrEventName = pending.apiName,
                category = apiCategory,
                level = if (isExpectedNoReceiver) "INFO" else "ERROR",
                latencyMs = System.currentTimeMillis() - pending.createdAt,
                success = isExpectedNoReceiver,
                details = buildString {
                    append("requestId=").append(callbackId)
                    if (isExpectedNoReceiver) {
                        append(" stage=HOST_API_DISPATCH status=NO_RECEIVER")
                    } else {
                        append(" stage=").append(enriched?.stage)
                        if (sourceFile != null && lineNumber != null) {
                            append(" source=").append(sourceFile).append(':').append(lineNumber)
                            if (columnNumber != null) append(':').append(columnNumber)
                        }
                        append(" error=").append(errorMsg)
                        if (!stackDetails.isNullOrBlank()) append("\n").append(stackDetails)
                    }
                },
                errorMessage = if (isExpectedNoReceiver) null else errorMsg,
                sourceFile = sourceFile,
                lineNumber = lineNumber,
                columnNumber = columnNumber,
                requestId = callbackId,
                stage = if (isExpectedNoReceiver) "HOST_API_DISPATCH" else enriched?.stage,
                suggestedFix = if (isExpectedNoReceiver) null else enriched?.suggestedFix
            )
        )
        mainHandler.post {
            try {
                val proxy = pending.replyProxy
                if (proxy != null) {
                    proxy.postMessage(
                        JSONObject().put("type", "api-response")
                            .put("callbackId", callbackId)
                            .put("error", errorMsg)
                            .toString()
                    )
                    return@post
                }
                val errObj = JSONObject().put("error", errorMsg).toString()
                val cbJs = JSONObject.quote(callbackId)
                webView?.evaluateJavascript("window._extResponse($cbJs, $errObj, null)", null)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

}

