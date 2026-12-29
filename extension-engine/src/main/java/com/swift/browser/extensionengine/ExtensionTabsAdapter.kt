package com.swift.browser.extensionengine

import com.swift.browser.tabengine.api.TabEngineApi
import com.swift.browser.tabengine.model.TabGroupModel
import com.swift.browser.tabengine.model.TabModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

class ExtensionTabsAdapter(
    val tabEngine: TabEngineApi,
    private val registry: ExtensionRegistry,
    private val permissionManager: PermissionManager,
    private val messageBus: MessageBus,
    private val portManager: PortManager,
    private val eventManager: EventManager? = null
) {
    private val tabZoomMap = java.util.concurrent.ConcurrentHashMap<String, Double>()
    private val tabZoomSettings = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
    private fun <T> runOnMainThreadSync(block: () -> T): T {
        val mainLooper = try {
            android.os.Looper.getMainLooper()
        } catch (_: Throwable) {
            null
        }
        val isRobolectric = try {
            android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
        if (mainLooper == null || isRobolectric || android.os.Looper.myLooper() == mainLooper) {
            return block()
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        var result: T? = null
        var failure: Throwable? = null
        android.os.Handler(mainLooper).post {
            try {
                result = block()
            } catch (t: Throwable) {
                failure = t
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
            throw IllegalStateException("Main-thread tab operation timed out")
        }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    fun createTab(sender: ExtensionSender, createProperties: JSONObject): JSONObject {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) {
            throw IllegalStateException(valResult.reason)
        }

        val url = createProperties.optString("url", "swift://newtab")
        val active = createProperties.optBoolean("active", true)
        val groupIdStr = if (createProperties.has("groupId")) {
            TabGroupIdMapper.resolve(createProperties.get("groupId"))
                ?: throw IllegalArgumentException("Unknown tab group id: ${createProperties.get("groupId")}")
        } else null

        val reqWindowId = if (createProperties.has("windowId")) createProperties.getInt("windowId") else null
        if (reqWindowId != null && reqWindowId !in setOf(1, 2)) {
            throw IllegalArgumentException("No browser window exists with id $reqWindowId")
        }
        val isPrivate = reqWindowId?.let { it == 2 } ?: sender.isPrivate
        val privateSessionId = if (isPrivate) {
            if (!permissionManager.isAllowedInPrivate(sender.extensionId)) {
                throw SecurityException("Access to private window denied")
            }
            sender.privateSessionId?.takeIf { it.isNotBlank() }
                ?: throw SecurityException("Creating a private tab requires the owning private-session id")
        } else null

        if (groupIdStr != null) {
            val group = tabEngine.groups.value.firstOrNull { it.id == groupIdStr }
                ?: throw IllegalArgumentException("Unknown tab group id: $groupIdStr")
            val groupIsPrivate = group.isPrivate || group.isIncognito
            if (groupIsPrivate != isPrivate) {
                throw IllegalArgumentException("Tab group $groupIdStr belongs to a different profile")
            }
            if (isPrivate && group.privateSessionId != null && group.privateSessionId != privateSessionId) {
                throw SecurityException("Tab group $groupIdStr belongs to another private session")
            }
        }

        val newTabModel = runOnMainThreadSync {
            val previousActiveTabId = if (!active) tabEngine.getActiveTab()?.id else null
            val created = if (isPrivate) {
                tabEngine.createPrivateTab(
                    sessionId = privateSessionId!!,
                    url = url,
                    title = "Private Tab",
                    groupId = groupIdStr
                )
            } else {
                tabEngine.createTab(
                    url = url,
                    title = "New Tab",
                    isIncognito = false,
                    groupId = groupIdStr
                )
            }

            if (active) {
                tabEngine.switchTab(created.id)
            } else if (previousActiveTabId != null && previousActiveTabId != created.id) {
                tabEngine.switchTab(previousActiveTabId)
            }

            val wv = tabEngine.getWebView(created.id)
            if (wv != null && url.isNotBlank() && url != "swift://newtab") {
                wv.post { wv.loadUrl(url) }
            }
            created
        }

        return formatTabObject(newTabModel, sender.extensionId, active)
    }

    fun getTab(sender: ExtensionSender, tabIdInput: Any?): JSONObject {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) {
            throw IllegalStateException(valResult.reason)
        }

        val uuid = resolveTabUuid(tabIdInput, sender)
        val tab = tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Tab not found: $tabIdInput")

        if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
            throw SecurityException("Access to private tab denied")
        }

        val isActive = tabEngine.getActiveTab()?.id == tab.id
        return formatTabObject(tab, sender.extensionId, isActive)
    }

    fun queryTabs(sender: ExtensionSender, queryInfo: JSONObject): JSONArray {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) {
            throw IllegalStateException(valResult.reason)
        }

        val hasPrivateAccess = permissionManager.isAllowedInPrivate(sender.extensionId)
        val acceptedFilters = setOf(
            "active", "currentWindow", "lastFocusedWindow", "windowId", "windowType",
            "index", "groupId", "highlighted", "status", "url", "title"
        )
        val unsupportedFilters = (0 until queryInfo.length()).map { queryInfo.names()?.optString(it).orEmpty() }
            .filter { it.isNotBlank() && it !in acceptedFilters }
        if (unsupportedFilters.isNotEmpty()) {
            throw UnsupportedOperationException(
                "tabs.query does not yet implement filter(s): ${unsupportedFilters.joinToString()}; no filter was silently ignored"
            )
        }
        if (queryInfo.has("windowType") && !queryInfo.optString("windowType").equals("normal", true)) {
            return JSONArray()
        }

        // Determine which windows to query
        val targetWindowId = when {
            queryInfo.has("windowId") -> queryInfo.getInt("windowId")
            queryInfo.optBoolean("currentWindow", false) || queryInfo.optBoolean("lastFocusedWindow", false) -> {
                val activeTab = tabEngine.getActiveTab()
                if (activeTab?.isPrivate == true) 2 else 1
            }
            else -> null
        }

        if (targetWindowId != null && targetWindowId != 1 && targetWindowId != 2) {
            throw IllegalArgumentException("No browser window exists with id $targetWindowId")
        }
        val tabsToQuery = mutableListOf<TabModel>()
        if (targetWindowId != null) {
            if (targetWindowId == 2) {
                if (hasPrivateAccess) {
                    val sessionId = sender.privateSessionId
                    if (!sessionId.isNullOrBlank()) tabsToQuery.addAll(tabEngine.getPrivateTabs(sessionId))
                }
            } else if (targetWindowId == 1) {
                tabsToQuery.addAll(tabEngine.getNormalTabs())
            }
        } else {
            // Include normal tabs
            tabsToQuery.addAll(tabEngine.getNormalTabs())
            // Include private tabs if allowed
            if (hasPrivateAccess) {
                val sessionId = sender.privateSessionId
                if (!sessionId.isNullOrBlank()) tabsToQuery.addAll(tabEngine.getPrivateTabs(sessionId))
            }
        }

        // Do not add fallback tabs here. Chrome tabs.query filters are conjunctive:
        // a requested window/profile with no matching tabs must return an empty array.
        val windowIndexByTabId = mutableMapOf<String, Int>()
        tabsToQuery.groupBy { if (it.isPrivate || it.isIncognito) 2 else 1 }.values.forEach { windowTabs ->
            windowTabs.forEachIndexed { index, tab -> windowIndexByTabId[tab.id] = index }
        }
        val activeTab = tabEngine.getActiveTab()
        val activeTabId = activeTab?.id

        // Apply filters
        val activeFilter = if (queryInfo.has("active")) queryInfo.getBoolean("active") else null
        val urlFilters: List<String>? = if (queryInfo.has("url") && !queryInfo.isNull("url")) {
            when (val rawUrl = queryInfo.opt("url")) {
                is JSONArray -> buildList {
                    for (i in 0 until rawUrl.length()) {
                        val pattern = rawUrl.optString(i, "")
                        if (pattern.isNotBlank()) add(pattern)
                    }
                }
                is String -> listOf(rawUrl)
                else -> null
            }
        } else null
        val titleFilter = if (queryInfo.has("title")) queryInfo.getString("title") else null
        val statusFilter = if (queryInfo.has("status")) queryInfo.getString("status") else null
        if (statusFilter != null && statusFilter !in setOf("loading", "complete")) {
            throw IllegalArgumentException("Invalid tabs.query status: $statusFilter")
        }
        urlFilters?.forEach { pattern ->
            if (pattern.isBlank()) throw IllegalArgumentException("tabs.query URL patterns cannot be blank")
            runCatching { ExtensionMatchPattern(pattern) }
                .getOrElse { throw IllegalArgumentException("Invalid tabs.query URL match pattern: $pattern", it) }
        }
        val groupIdFilter = if (queryInfo.has("groupId")) queryInfo.get("groupId") else null
        val highlightedFilter = if (queryInfo.has("highlighted")) queryInfo.getBoolean("highlighted") else null
        val indexFilter = if (queryInfo.has("index")) queryInfo.getInt("index") else null
        val tabsPermission = permissionManager.hasExplicitApiPermission(sender.extensionId, "tabs", sender.isPrivate)

        val filtered = tabsToQuery.filter { tab ->
            val tabIndex = windowIndexByTabId[tab.id] ?: -1
            val isActive = tab.id == activeTabId
            val isHighlighted = isActive || tab.isHighlighted
            if (activeFilter != null && isActive != activeFilter) return@filter false
            if (highlightedFilter != null && isHighlighted != highlightedFilter) return@filter false
            if (indexFilter != null && tabIndex != indexFilter) return@filter false
            val canReadUrlAndTitle = tabsPermission || permissionManager.hasHostPermission(sender.extensionId, tab.url, tab.id) || permissionManager.hasActiveTabAccess(sender.extensionId, tab.id, tab.url)
            if ((!urlFilters.isNullOrEmpty() || titleFilter != null) && !canReadUrlAndTitle) return@filter false
            if (!urlFilters.isNullOrEmpty() && urlFilters.none { matchesUrlPattern(tab.url, it) }) return@filter false
            if (titleFilter != null && !tab.title.contains(titleFilter, ignoreCase = true)) return@filter false
            if (statusFilter != null) {
                val currentStatus = if (tab.isLoading) "loading" else "complete"
                if (!currentStatus.equals(statusFilter, ignoreCase = true)) return@filter false
            }
            if (groupIdFilter != null) {
                val expectedGroupUuid = when (groupIdFilter) {
                    is Number -> TabGroupIdMapper.getUuid(groupIdFilter.toInt())
                    else -> TabGroupIdMapper.resolve(groupIdFilter)
                }
                if (groupIdFilter is Number && groupIdFilter.toInt() == -1) {
                    if (tab.groupId != null) return@filter false
                } else if (expectedGroupUuid == null || tab.groupId != expectedGroupUuid) {
                    return@filter false
                }
            }
            true
        }

        val jsonArray = JSONArray()
        filtered.forEach { tab ->
            val isActive = tab.id == activeTabId
            val actualWindowIndex = windowIndexByTabId[tab.id] ?: -1
            val tabObj = formatTabObject(tab, sender.extensionId, isActive, actualWindowIndex)
            jsonArray.put(tabObj)
        }
        return jsonArray
    }

    fun updateTab(sender: ExtensionSender, tabIdInput: Any?, updateProperties: JSONObject): JSONObject {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) throw IllegalStateException(valResult.reason)

        val supportedProperties = setOf("url", "active", "highlighted", "selected")
        val supplied = (0 until updateProperties.length()).map { updateProperties.names()?.optString(it).orEmpty() }.filter { it.isNotBlank() }
        val unsupported = supplied.filter { it !in supportedProperties }
        if (unsupported.isNotEmpty()) {
            throw UnsupportedOperationException("tabs.update does not implement: ${unsupported.joinToString()}")
        }
        val uuid = resolveTabUuid(tabIdInput, sender)
        val tab = tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Tab not found: $tabIdInput")
        if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
            throw SecurityException("Access to private tab denied")
        }

        runOnMainThreadSync {
            if (updateProperties.has("url")) {
                val newUrl = updateProperties.getString("url").trim()
                val parsed = android.net.Uri.parse(newUrl)
                val scheme = parsed.scheme?.lowercase()
                if (newUrl.isBlank() || scheme !in setOf("http", "https", "file", "chrome-extension", "swift")) {
                    throw IllegalArgumentException("tabs.update url must use a supported browser URL scheme")
                }
                val wv = tabEngine.getWebView(uuid) ?: throw IllegalStateException("WebView for tab $tabIdInput is not available")
                tabEngine.updateTab(uuid) { it.copy(url = newUrl, isLoading = true, isHighlighted = false) }
                wv.loadUrl(newUrl)
            }
            if (updateProperties.has("active") && updateProperties.getBoolean("active") ||
                updateProperties.has("selected") && updateProperties.getBoolean("selected") ||
                updateProperties.has("highlighted") && updateProperties.getBoolean("highlighted")) {
                tabEngine.switchTab(uuid)
                tabEngine.updateTab(uuid) { it.copy(isHighlighted = true) }
            } else if ((updateProperties.has("selected") && !updateProperties.getBoolean("selected")) ||
                (updateProperties.has("highlighted") && !updateProperties.getBoolean("highlighted"))) {
                tabEngine.updateTab(uuid) { it.copy(isHighlighted = false) }
            }
            tabEngine.saveSession()
        }

        val updatedTab = tabEngine.getTab(uuid) ?: throw IllegalStateException("Tab disappeared during tabs.update")
        val isActive = tabEngine.getActiveTab()?.id == updatedTab.id
        val formatted = formatTabObject(updatedTab, sender.extensionId, isActive)
        eventManager?.triggerEvent("tabs.onUpdated", JSONObject().apply {
            put("tabId", TabIdMapper.getIntId(uuid))
            put("changeInfo", JSONObject().apply {
                if (updateProperties.has("url")) put("url", updatedTab.url)
                if (updateProperties.has("active") || updateProperties.has("selected") || updateProperties.has("highlighted")) put("status", if (updatedTab.isLoading) "loading" else "complete")
            })
            put("tab", formatted)
        })
        return formatted
    }

    fun removeTabs(sender: ExtensionSender, tabIdInputs: List<Any>) {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) throw IllegalStateException(valResult.reason)
        if (tabIdInputs.isEmpty()) throw IllegalArgumentException("tabs.remove requires at least one tab id")
        val targets = tabIdInputs.map { input ->
            val uuid = resolveTabUuid(input, sender)
            val tab = tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Tab not found: $input")
            if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
                throw SecurityException("Access to private tab denied")
            }
            uuid
        }.distinct()
        runOnMainThreadSync {
            targets.forEach { uuid ->
                val intId = TabIdMapper.getIntId(uuid)
                tabEngine.closeTab(uuid)
                if (tabEngine.getTab(uuid) != null) throw IllegalStateException("TabEngine did not close tab $uuid")
                portManager.cleanupForTab(uuid)
                tabZoomMap.remove(uuid)
                tabZoomSettings.remove(uuid)
                eventManager?.triggerEvent(
                    "tabs.onRemoved",
                    JSONObject().apply {
                        put("tabId", intId)
                        put("removeInfo", JSONObject().put("isWindowClosing", false))
                    }
                )
            }
        }
    }

    fun reloadTab(sender: ExtensionSender, tabIdInput: Any?) {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) throw IllegalStateException(valResult.reason)
        val uuid = resolveTabUuid(tabIdInput, sender)
        val tab = tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Tab not found: $tabIdInput")
        if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
            throw SecurityException("Access to private tab denied")
        }
        val webView = tabEngine.getWebView(uuid) ?: throw IllegalStateException("WebView for tab $tabIdInput is not available")
        runOnMainThreadSync { webView.reload() }
    }

    fun goBack(sender: ExtensionSender, tabIdInput: Any?): Boolean {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) throw IllegalStateException(valResult.reason)
        val uuid = resolveTabUuid(tabIdInput, sender)
        val tab = tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Tab not found: $tabIdInput")
        if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
            throw SecurityException("Private tab access denied")
        }
        val webView = tabEngine.getWebView(uuid) ?: throw IllegalStateException("WebView for tab $tabIdInput is not available")
        return runOnMainThreadSync {
            if (!webView.canGoBack()) false else { webView.goBack(); true }
        }
    }

    fun goForward(sender: ExtensionSender, tabIdInput: Any?): Boolean {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) throw IllegalStateException(valResult.reason)
        val uuid = resolveTabUuid(tabIdInput, sender)
        val tab = tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Tab not found: $tabIdInput")
        if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
            throw SecurityException("Private tab access denied")
        }
        val webView = tabEngine.getWebView(uuid) ?: throw IllegalStateException("WebView for tab $tabIdInput is not available")
        return runOnMainThreadSync {
            if (!webView.canGoForward()) false else { webView.goForward(); true }
        }
    }

    fun sendMessageToTab(
        sender: ExtensionSender,
        targetTabIdInput: Any?,
        message: JSONObject,
        callbackId: String?
    ) {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) {
            throw IllegalStateException(valResult.reason)
        }

        val uuid = resolveTabUuid(targetTabIdInput, sender)
        val targetTab = tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Target tab not found: $targetTabIdInput")

        messageBus.broadcastMessage(
            sender = sender.copy(contextType = ExtensionContextType.BACKGROUND, tabId = targetTab.id),
            message = message,
            callbackId = callbackId,
            targetTabId = uuid
        )
    }

    fun connectToTab(
        sender: ExtensionSender,
        targetTabIdInput: Any?,
        connectInfo: JSONObject?
    ): PortConnection {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) {
            throw IllegalStateException(valResult.reason)
        }

        val uuid = resolveTabUuid(targetTabIdInput, sender)
        val channelId = connectInfo?.optString("channelId", "")?.takeIf { it.isNotBlank() }
            ?: "port_tab_${uuid}_${System.currentTimeMillis()}"
        val name = connectInfo?.optString("name", "") ?: ""
        val targetFrameId = connectInfo?.optInt("frameId", -1)?.takeIf { it >= 0 }
        val targetDocumentId = connectInfo?.optString("documentId", "")?.trim()?.ifBlank { null }

        portManager.connect(
            extensionId = sender.extensionId,
            channelId = channelId,
            portName = name,
            senderId = sender.extensionId,
            sender = sender,
            tabId = uuid,
            targetContextType = ExtensionContextType.CONTENT_SCRIPT,
            targetTabId = uuid,
            targetFrameId = targetFrameId,
            targetDocumentId = targetDocumentId
        )

        return portManager.registry.get(channelId)!!
    }

    private fun resolveTabUuid(input: Any?, sender: ExtensionSender): String {
        if (input == null || input == "" || input == "null") {
            val active = tabEngine.getActiveTab()
            if (active != null) {
                if (active.isPrivate && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
                    return tabEngine.getNormalTabs().firstOrNull()?.id ?: active.id
                }
                return active.id
            }
            return ""
        }
        return when (input) {
            is Int -> TabIdMapper.getUuid(input) ?: input.toString()
            is Number -> TabIdMapper.getUuid(input.toInt()) ?: input.toString()
            is String -> {
                val parsedInt = input.toIntOrNull()
                if (parsedInt != null) {
                    TabIdMapper.getUuid(parsedInt) ?: input
                } else {
                    TabIdMapper.getUuidFromString(input)
                }
            }
            else -> input.toString()
        }
    }

    private fun matchesUrlPattern(url: String, pattern: String): Boolean {
        if (pattern.isBlank()) throw IllegalArgumentException("tabs.query URL patterns cannot be blank")
        return runCatching { ExtensionMatchPattern(pattern).matches(url) }
            .getOrElse { throw IllegalArgumentException("Invalid tabs.query URL match pattern: $pattern", it) }
    }

    fun formatTabObject(tab: TabModel, extensionId: String, isActive: Boolean, index: Int = 0): JSONObject {
        val intId = TabIdMapper.getIntId(tab.id)
        val ext = registry.getExtension(extensionId)
        val hasTabsOrHostPermission = ext != null && (
                permissionManager.hasExplicitApiPermission(extensionId, "tabs", tab.isPrivate || tab.isIncognito) ||
                permissionManager.hasHostPermission(extensionId, tab.url, tab.id)
        )
        val hasActiveTabPermission = ext != null && (
                permissionManager.hasActiveTabAccess(extensionId, tab.id, tab.url) ||
                (isActive && permissionManager.hasExplicitApiPermission(extensionId, "activeTab", tab.isPrivate || tab.isIncognito) && tab.url.startsWith("chrome-extension://", ignoreCase = true))
        )
        val canAccessSensitiveProperties = hasTabsOrHostPermission || hasActiveTabPermission

        return JSONObject().apply {
            put("id", intId)
            put("index", index.coerceAtLeast(0))
            put("windowId", if (tab.isPrivate || tab.isIncognito) 2 else 1)
            put("active", isActive)
            put("selected", isActive || tab.isHighlighted)
            put("highlighted", isActive || tab.isHighlighted)
            put("pinned", false)
            put("status", if (tab.isLoading) "loading" else "complete")
            put("discarded", tab.freezeState != 0)
            put("autoDiscardable", true)
            put("incognito", tab.isIncognito || tab.isPrivate)
            if (tab.groupId != null) {
                put("groupId", TabGroupIdMapper.getIntId(tab.groupId))
            } else {
                put("groupId", -1)
            }
            if (canAccessSensitiveProperties) {
                val canShowSensitive = !tab.isPrivate || permissionManager.isAllowedInPrivate(extensionId)
                if (canShowSensitive) {
                    put("url", tab.url)
                    put("title", tab.title)
                    if (tab.faviconUrl != null) put("favIconUrl", tab.faviconUrl)
                }
            }
        }
    }

    fun captureVisibleTab(sender: ExtensionSender, windowId: Int, options: JSONObject): String {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) {
            throw IllegalStateException(valResult.reason)
        }
        val activeTab = tabEngine.getActiveTab() ?: throw IllegalStateException("No active tab")
        val ext = registry.getExtension(sender.extensionId)
        val hasActiveTab = ext != null && (
            permissionManager.hasActiveTabAccess(sender.extensionId, activeTab.id, activeTab.url) ||
            permissionManager.hasExplicitApiPermission(sender.extensionId, "activeTab", sender.isPrivate)
        )
        val hasTabs = ext != null && permissionManager.hasExplicitApiPermission(sender.extensionId, "tabs", sender.isPrivate)
        val hasHostForTab = ext != null && permissionManager.hasHostPermission(sender.extensionId, activeTab.url, activeTab.id)
        if (!hasActiveTab && !hasTabs && !hasHostForTab) {
            throw SecurityException("Extension does not have permission to capture visible tab")
        }

        if (activeTab.isPrivate && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
            throw SecurityException("Private tab access denied")
        }

        val webView = tabEngine.getWebView(activeTab.id) ?: throw IllegalStateException("WebView not available")

        val format = options.optString("format", "jpeg").lowercase()
        val quality = options.optInt("quality", 90).coerceIn(0, 100)

        val latch = java.util.concurrent.CountDownLatch(1)
        var resultBase64 = ""
        var errorMsg: String? = null

        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.post {
            val width = webView.width.coerceAtLeast(1)
            val height = webView.height.coerceAtLeast(1)
            val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)

            fun encodeBitmapAndFinish(bmp: android.graphics.Bitmap) {
                try {
                    val out = java.io.ByteArrayOutputStream()
                    val compressFormat = if (format == "png") {
                        android.graphics.Bitmap.CompressFormat.PNG
                    } else {
                        android.graphics.Bitmap.CompressFormat.JPEG
                    }
                    bmp.compress(compressFormat, quality, out)
                    val bytes = out.toByteArray()
                    val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                    val mime = if (format == "png") "image/png" else "image/jpeg"
                    resultBase64 = "data:$mime;base64,$b64"
                } catch (e: Throwable) {
                    errorMsg = e.message
                } finally {
                    runCatching { bmp.recycle() }
                    latch.countDown()
                }
            }

            fun drawSoftwareFallback() {
                try {
                    val canvas = android.graphics.Canvas(bitmap)
                    webView.draw(canvas)
                    encodeBitmapAndFinish(bitmap)
                } catch (e: Throwable) {
                    errorMsg = e.message
                    runCatching { bitmap.recycle() }
                    latch.countDown()
                }
            }

            val activityWindow = findActivityWindow(webView.context)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                activityWindow != null &&
                webView.isAttachedToWindow &&
                webView.width > 0 &&
                webView.height > 0
            ) {
                try {
                    val loc = IntArray(2)
                    webView.getLocationInWindow(loc)
                    val srcRect = android.graphics.Rect(loc[0], loc[1], loc[0] + width, loc[1] + height)
                    android.view.PixelCopy.request(
                        activityWindow,
                        srcRect,
                        bitmap,
                        { copyResult ->
                            if (copyResult == android.view.PixelCopy.SUCCESS) {
                                encodeBitmapAndFinish(bitmap)
                            } else {
                                drawSoftwareFallback()
                            }
                        },
                        handler
                    )
                } catch (_: Throwable) {
                    drawSoftwareFallback()
                }
            } else {
                drawSoftwareFallback()
            }
        }

        latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        if (errorMsg != null) throw IllegalStateException("Capture failed: $errorMsg")
        if (resultBase64.isEmpty()) throw IllegalStateException("Capture timed out or produced empty data")
        return resultBase64
    }

    private fun findActivityWindow(context: android.content.Context?): android.view.Window? {
        var ctx = context
        while (ctx is android.content.ContextWrapper) {
            if (ctx is android.app.Activity) return ctx.window
            ctx = ctx.baseContext
        }
        return null
    }

    fun detectLanguage(sender: ExtensionSender, tabId: Int? = null): String {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) {
            throw IllegalStateException(valResult.reason)
        }
        val targetTab = if (tabId != null) {
            val uuid = TabIdMapper.getUuid(tabId) ?: return "und"
            tabEngine.getTab(uuid) ?: return "und"
        } else {
            tabEngine.getActiveTab() ?: return "und"
        }
        if (targetTab.isPrivate && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
            return "und"
        }

        val webView = tabEngine.getWebView(targetTab.id)
        if (webView != null) {
            val latch = java.util.concurrent.CountDownLatch(1)
            var detectedLang: String? = null
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val js = """
                    (function() {
                        var docLang = (document.documentElement && document.documentElement.lang) || (document.body && document.body.getAttribute('lang'));
                        if (docLang && docLang.trim().length > 0) return docLang.trim().split('-')[0].toLowerCase();
                        var meta = document.querySelector('meta[http-equiv="content-language"], meta[name="language"], meta[property="og:locale"]');
                        if (meta && meta.content) return meta.content.trim().split('_')[0].split('-')[0].toLowerCase();
                        var text = (document.body ? document.body.innerText || '' : '').substring(0, 1000);
                        if (/[\u0900-\u097F]/.test(text)) return 'hi';
                        if (/[\u4E00-\u9FFF]/.test(text)) return 'zh';
                        if (/[\u3040-\u30FF]/.test(text)) return 'ja';
                        if (/[\u0600-\u06FF]/.test(text)) return 'ar';
                        if (/[\u0400-\u04FF]/.test(text)) return 'ru';
                        if (/[\u0370-\u03FF]/.test(text)) return 'el';
                        if (/[\u0590-\u05FF]/.test(text)) return 'he';
                        return '';
                    })();
                """.trimIndent()
                try {
                    webView.evaluateJavascript(js) { res ->
                        val clean = res?.trim()?.removeSurrounding("\"")
                        if (!clean.isNullOrBlank() && clean != "null") {
                            detectedLang = clean
                        }
                        latch.countDown()
                    }
                } catch (e: Throwable) {
                    latch.countDown()
                }
            }
            try {
                latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {}
            if (!detectedLang.isNullOrBlank()) {
                return detectedLang!!
            }
        }

        // A ccTLD does not identify a page language (for example, .in pages
        // may be English, Hindi, or another language). Without a reliable
        // detector, return Chrome's unknown-language token instead of guessing.
        return "und"
    }

    fun discard(sender: ExtensionSender, tabId: Int? = null): JSONObject? {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) throw IllegalStateException(valResult.reason)
        val target = if (tabId != null) {
            val uuid = TabIdMapper.getUuid(tabId) ?: throw IllegalArgumentException("Tab not found: $tabId")
            tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Tab not found: $tabId")
        } else tabEngine.getActiveTab() ?: throw IllegalStateException("No active tab")
        if ((target.isPrivate || target.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
            throw SecurityException("Private tab access denied")
        }
        throw UnsupportedOperationException(
            "tabs.discard is unavailable: TabEngine does not yet implement WebView destruction and safe restoration; tab was not marked discarded"
        )
    }


    private fun zoomKey(tab: TabModel): String {
        val setting = tabZoomSettings[tab.id]
        val scope = setting?.optString("scope", "per-origin") ?: "per-origin"
        if (scope == "per-tab") return "tab:${tab.id}"
        val uri = android.net.Uri.parse(tab.url)
        val origin = if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
            "${uri.scheme!!.lowercase()}://${uri.host!!.lowercase()}${if (uri.port > 0) ":${uri.port}" else ""}"
        } else "tab:${tab.id}"
        return "origin:$origin"
    }

    fun getZoom(sender: ExtensionSender, tabId: Any? = null): Double {
        val uuid = resolveTabUuid(tabId, sender)
        val tab = tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Tab not found: $tabId")
        if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) throw SecurityException("Private tab access denied")
        val webView = tabEngine.getWebView(uuid) ?: throw IllegalStateException("WebView for tab $tabId is not available")
        return runOnMainThreadSync {
            webView.scale.toDouble().takeIf { it.isFinite() && it > 0.0 } ?: (tabZoomMap[zoomKey(tab)] ?: 1.0)
        }
    }

    fun setZoom(sender: ExtensionSender, tabId: Any? = null, zoomFactor: Double): Double {
        val uuid = resolveTabUuid(tabId, sender)
        val tab = tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Tab not found: $tabId")
        if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) throw SecurityException("Private tab access denied")
        if (!zoomFactor.isFinite() || zoomFactor < 0.25 || zoomFactor > 5.0) {
            throw IllegalArgumentException("Zoom factor must be finite and between 0.25 and 5.0")
        }
        val settings = tabZoomSettings[tab.id] ?: JSONObject().put("mode", "automatic").put("scope", "per-origin").put("defaultZoomFactor", 1.0)
        if (settings.optString("mode", "automatic") == "disabled") throw IllegalStateException("Zoom is disabled for this tab")
        val key = zoomKey(tab)
        val webView = tabEngine.getWebView(uuid) ?: throw IllegalStateException("WebView for tab $tabId is not available")
        val oldZoom = runOnMainThreadSync {
            webView.scale.toDouble().takeIf { it.isFinite() && it > 0.0 }
                ?: (tabZoomMap[key] ?: settings.optDouble("defaultZoomFactor", 1.0))
        }
        val appliedZoom = runOnMainThreadSync {
            webView.zoomBy((zoomFactor / oldZoom).toFloat())
            webView.scale.toDouble().takeIf { it.isFinite() && it > 0.0 } ?: zoomFactor
        }
        tabZoomMap[key] = appliedZoom
        eventManager?.triggerEvent("tabs.onZoomChange", JSONObject().apply {
            put("tabId", TabIdMapper.getIntId(uuid))
            put("oldZoomFactor", oldZoom)
            put("newZoomFactor", appliedZoom)
            put("zoomSettings", getZoomSettings(sender, TabIdMapper.getIntId(uuid)))
        })
        return appliedZoom
    }

    fun getZoomSettings(sender: ExtensionSender, tabId: Int? = null): JSONObject {
        val uuid = if (tabId != null) TabIdMapper.getUuid(tabId) ?: throw IllegalArgumentException("Tab not found: $tabId") else tabEngine.getActiveTab()?.id ?: throw IllegalStateException("No active tab")
        val tab = tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Tab not found: $tabId")
        if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) throw SecurityException("Private tab access denied")
        return JSONObject(tabZoomSettings[uuid]?.toString() ?: "{\"mode\":\"automatic\",\"scope\":\"per-origin\",\"defaultZoomFactor\":1.0}")
    }

    fun setZoomSettings(sender: ExtensionSender, tabId: Int? = null, zoomSettings: JSONObject): JSONObject {
        val uuid = if (tabId != null) TabIdMapper.getUuid(tabId) ?: throw IllegalArgumentException("Tab not found: $tabId") else tabEngine.getActiveTab()?.id ?: throw IllegalStateException("No active tab")
        val tab = tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Tab not found: $tabId")
        if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) throw SecurityException("Private tab access denied")
        val mode = zoomSettings.optString("mode", "automatic")
        val scope = zoomSettings.optString("scope", "per-origin")
        if (mode !in setOf("automatic", "manual", "disabled")) throw IllegalArgumentException("Invalid zoom mode: $mode")
        if (scope !in setOf("per-origin", "per-tab")) throw IllegalArgumentException("Invalid zoom scope: $scope")
        val defaultZoom = zoomSettings.optDouble("defaultZoomFactor", 1.0)
        if (!defaultZoom.isFinite() || defaultZoom < 0.25 || defaultZoom > 5.0) throw IllegalArgumentException("defaultZoomFactor must be between 0.25 and 5.0")
        val normalized = JSONObject().put("mode", mode).put("scope", scope).put("defaultZoomFactor", defaultZoom)
        tabZoomSettings[uuid] = normalized
        val webView = tabEngine.getWebView(uuid) ?: throw IllegalStateException("WebView for tab $tabId is not available")
        runOnMainThreadSync {
            webView.settings.setSupportZoom(mode != "disabled")
        }
        val key = zoomKey(tab.copy(id = uuid))
        if (!tabZoomMap.containsKey(key)) tabZoomMap[key] = defaultZoom
        return JSONObject(normalized.toString())
    }

    fun duplicateTab(sender: ExtensionSender, tabIdInput: Any?): JSONObject {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) {
            throw IllegalStateException(valResult.reason)
        }
        val uuid = resolveTabUuid(tabIdInput, sender)
        val tab = tabEngine.getTab(uuid) ?: throw IllegalArgumentException("Tab not found: $tabIdInput")
        if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
            throw SecurityException("Access to private tab denied")
        }
        val newTab = runOnMainThreadSync {
            val duplicated = tabEngine.createTab(
                url = tab.url,
                title = tab.title,
                isIncognito = tab.isPrivate || tab.isIncognito,
                groupId = tab.groupId
            )
            tabEngine.switchTab(duplicated.id)
            duplicated
        }
        val isActive = tabEngine.getActiveTab()?.id == newTab.id
        return formatTabObject(newTab, sender.extensionId, isActive)
    }

    private data class MovePlan(
        val windowId: Int,
        val groupId: String,
        val movedIds: List<String>,
        val fromIndices: Map<String, Int>,
        val windowGroupStart: Int,
        val groupLocalTarget: Int
    )

    private fun prepareMovePlan(sender: ExtensionSender, inputs: List<Any>, moveProperties: JSONObject): MovePlan {
        if (inputs.isEmpty()) throw IllegalArgumentException("tabs.move requires at least one tab id")
        if (!moveProperties.has("index")) throw IllegalArgumentException("tabs.move requires moveProperties.index")
        val globalTarget = moveProperties.getInt("index")
        val ids = inputs.map { resolveTabUuid(it, sender) }
        if (ids.any { it.isBlank() }) throw IllegalArgumentException("tabs.move received an invalid tab id")
        if (ids.distinct().size != ids.size) throw IllegalArgumentException("tabs.move does not accept duplicate tab ids")
        val tabs = ids.map { id -> tabEngine.getTab(id) ?: throw IllegalArgumentException("Tab not found: $id") }
        val privateFlags = tabs.map { it.isPrivate || it.isIncognito }.distinct()
        if (privateFlags.size != 1) throw IllegalArgumentException("tabs.move cannot mix normal and private tabs")
        val isPrivate = privateFlags.single()
        if (isPrivate && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
            throw SecurityException("Access to private tab denied")
        }
        if (isPrivate && sender.privateSessionId.isNullOrBlank()) {
            throw SecurityException("Private tab operation requires the owning private session")
        }
        val windowId = if (isPrivate) 2 else 1
        if (moveProperties.has("windowId") && moveProperties.optInt("windowId", windowId) != windowId) {
            throw UnsupportedOperationException("tabs.move across logical windows/profiles is not supported by this single-Activity host")
        }
        val windowTabs = if (isPrivate) tabEngine.getPrivateTabs(sender.privateSessionId!!) else tabEngine.getNormalTabs()
        if (tabs.any { tab -> windowTabs.none { it.id == tab.id } }) {
            throw SecurityException("One or more tabs are outside the caller's window/profile")
        }
        val groupIds = tabs.map { it.groupId }.distinct()
        if (groupIds.size != 1 || groupIds.single().isNullOrBlank()) {
            throw UnsupportedOperationException("tabs.move across TabEngine groups is not implemented; no tab was moved")
        }
        val groupId = groupIds.single()!!
        val groupTabs = tabEngine.groups.value.firstOrNull { it.id == groupId }?.tabs
            ?: throw IllegalStateException("Owning tab group disappeared before tabs.move")
        val windowGroupIds = groupTabs.map { it.id }.filter { id -> windowTabs.any { it.id == id } }
        if (windowGroupIds.size != groupTabs.size) {
            throw IllegalStateException("Tab group contains tabs outside the expected browser window")
        }
        val windowGroupStart = windowTabs.indexOfFirst { it.id in windowGroupIds }
        if (windowGroupStart < 0) throw IllegalStateException("Tab group is not present in the expected browser window")
        val fromIndices = ids.associateWith { id -> windowTabs.indexOfFirst { it.id == id }.takeIf { it >= 0 }
            ?: throw IllegalStateException("Tab $id is missing from its owning browser window") }
        val remainingWindow = windowTabs.filterNot { it.id in ids }
        val remainingGroupCount = windowGroupIds.count { it !in ids }
        if (remainingGroupCount == 0) {
            throw UnsupportedOperationException("tabs.move cannot empty a TabEngine group; no tab was moved")
        }
        // Chrome's index addresses the destination window after the moved tabs are removed.
        val maxInsertionIndex = remainingWindow.size
        if (globalTarget !in 0..maxInsertionIndex) {
            throw IllegalArgumentException("tabs.move index $globalTarget is outside [0, $maxInsertionIndex]")
        }
        val groupInsertionEnd = windowGroupStart + remainingGroupCount
        if (globalTarget !in windowGroupStart..groupInsertionEnd) {
            throw UnsupportedOperationException("tabs.move across TabEngine groups is not implemented; no tab was moved")
        }
        return MovePlan(windowId, groupId, ids, fromIndices, windowGroupStart, globalTarget - windowGroupStart)
    }

    fun moveTab(sender: ExtensionSender, tabIdInput: Any?, moveProperties: JSONObject): JSONObject {
        val validation = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (validation is ExtensionMessagingValidator.ValidationResult.Denied) throw IllegalStateException(validation.reason)
        val input = tabIdInput ?: throw IllegalArgumentException("tabId is required")
        val plan = prepareMovePlan(sender, listOf(input), moveProperties)
        val uuid = resolveTabUuid(input, sender)
        runOnMainThreadSync { tabEngine.reorderTab(uuid, plan.groupLocalTarget) }
        val windowTabs = if (plan.windowId == 2) tabEngine.getPrivateTabs(sender.privateSessionId!!) else tabEngine.getNormalTabs()
        val toIndex = windowTabs.indexOfFirst { it.id == uuid }
        if (toIndex != moveProperties.getInt("index")) {
            throw IllegalStateException("TabEngine move verification failed: expected index ${moveProperties.getInt("index")}, actual $toIndex")
        }
        val updatedTab = tabEngine.getTab(uuid) ?: throw IllegalStateException("Moved tab disappeared")
        if (updatedTab.groupId != plan.groupId) throw IllegalStateException("TabEngine moved tab into an unexpected group")
        eventManager?.triggerEvent("tabs.onMoved", JSONObject().apply {
            put("tabId", TabIdMapper.getIntId(uuid))
            put("moveInfo", JSONObject().apply {
                put("fromIndex", plan.fromIndices.getValue(uuid)); put("toIndex", toIndex); put("windowId", plan.windowId)
            })
        })
        return formatTabObject(updatedTab, sender.extensionId, tabEngine.getActiveTab()?.id == uuid, index = toIndex)
    }

    fun moveTabs(sender: ExtensionSender, tabIdInputs: List<Any>, moveProperties: JSONObject): JSONArray {
        val validation = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (validation is ExtensionMessagingValidator.ValidationResult.Denied) throw IllegalStateException(validation.reason)
        val plan = prepareMovePlan(sender, tabIdInputs, moveProperties) // All validation happens before the first mutation.
        runOnMainThreadSync {
            tabEngine.reorderTabs(plan.movedIds, plan.groupLocalTarget)
        }
        val windowTabs = if (plan.windowId == 2) tabEngine.getPrivateTabs(sender.privateSessionId!!) else tabEngine.getNormalTabs()
        val requestedStart = moveProperties.getInt("index")
        val actualMovedIndices = plan.movedIds.map { id -> windowTabs.indexOfFirst { it.id == id } }
        val expectedIndices = plan.movedIds.indices.map { requestedStart + it }
        if (actualMovedIndices != expectedIndices) {
            throw IllegalStateException("TabEngine move verification failed: expected $expectedIndices, actual $actualMovedIndices")
        }
        val result = JSONArray()
        plan.movedIds.forEachIndexed { offset, id ->
            val tab = tabEngine.getTab(id) ?: throw IllegalStateException("Moved tab disappeared: $id")
            if (tab.groupId != plan.groupId) throw IllegalStateException("TabEngine moved tab into an unexpected group")
            val toIndex = actualMovedIndices[offset]
            result.put(formatTabObject(tab, sender.extensionId, tabEngine.getActiveTab()?.id == id, index = toIndex))
            eventManager?.triggerEvent("tabs.onMoved", JSONObject().apply {
                put("tabId", TabIdMapper.getIntId(id))
                put("moveInfo", JSONObject().apply {
                    put("fromIndex", plan.fromIndices.getValue(id)); put("toIndex", toIndex); put("windowId", plan.windowId)
                })
            })
        }
        return result
    }

    fun highlight(sender: ExtensionSender, highlightInfo: JSONObject): JSONObject {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) throw IllegalStateException(valResult.reason)
        val windowId = highlightInfo.optInt("windowId", 1)
        val windowTabs = when (windowId) {
            1 -> tabEngine.getNormalTabs()
            2 -> {
                if (!permissionManager.isAllowedInPrivate(sender.extensionId)) throw SecurityException("Private window access denied")
                val sessionId = sender.privateSessionId?.takeIf { it.isNotBlank() }
                    ?: throw SecurityException("Private window access requires an owning private session")
                tabEngine.getPrivateTabs(sessionId)
            }
            else -> throw IllegalArgumentException("No browser window exists with id $windowId")
        }
        val requestedIndices = when (val value = highlightInfo.opt("tabs")) {
            is JSONArray -> buildList { for (i in 0 until value.length()) add(value.getInt(i)) }
            is Number -> listOf(value.toInt())
            else -> throw IllegalArgumentException("tabs.highlight requires an array of tab indices")
        }
        if (requestedIndices.isEmpty()) throw IllegalArgumentException("tabs.highlight requires at least one tab index")
        if (requestedIndices.distinct().size != requestedIndices.size) throw IllegalArgumentException("tabs.highlight indices must be unique")
        if (requestedIndices.any { it !in windowTabs.indices }) throw IllegalArgumentException("tabs.highlight contains an out-of-range tab index")
        val selectedTabs = requestedIndices.map { windowTabs[it] }
        runOnMainThreadSync {
            windowTabs.forEach { tab -> tabEngine.updateTab(tab.id) { it.copy(isHighlighted = tab.id in selectedTabs.map { selected -> selected.id }) } }
            // Chrome keeps one active tab within the highlighted selection.
            tabEngine.switchTab(selectedTabs.first().id)
            tabEngine.saveSession()
        }
        val activeTab = tabEngine.getActiveTab() ?: throw IllegalStateException("TabEngine has no active tab after tabs.highlight")
        val refreshedTabs = if (windowId == 2) tabEngine.getPrivateTabs(sender.privateSessionId!!) else tabEngine.getNormalTabs()
        val actualSelected = refreshedTabs.filter { it.isHighlighted || it.id == activeTab.id }
        if (actualSelected.map { it.id }.toSet() != selectedTabs.map { it.id }.toSet()) {
            throw IllegalStateException("TabEngine did not apply the requested highlighted-tab selection")
        }
        eventManager?.triggerEvent("tabs.onHighlighted", JSONObject().apply {
            put("windowId", windowId)
            put("tabIds", JSONArray(actualSelected.map { TabIdMapper.getIntId(it.id) }))
        })
        return JSONObject().apply {
            put("id", windowId)
            put("focused", true)
            put("tabs", JSONArray().apply {
                refreshedTabs.forEachIndexed { index, tab ->
                    put(formatTabObject(tab, sender.extensionId, tab.id == activeTab.id, index))
                }
            })
        }
    }

    fun group(sender: ExtensionSender, options: JSONObject): Int {
        val validation = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (validation is ExtensionMessagingValidator.ValidationResult.Denied) {
            throw IllegalStateException(validation.reason)
        }
        val tabIds = options.optJSONArray("tabIds")
            ?: throw IllegalArgumentException("tabs.group requires tabIds")
        if (tabIds.length() == 0) throw IllegalArgumentException("tabs.group requires at least one tab id")

        val requestedPublicGroupId = options.opt("groupId")
        val existingGroup = requestedPublicGroupId?.let { value ->
            val internalId = TabGroupIdMapper.resolve(value)
                ?: throw IllegalArgumentException("Unknown tab group id: $value")
            tabEngine.groups.value.firstOrNull { it.id == internalId }
                ?: throw IllegalArgumentException("Tab group not found: $value")
        }

        val tabsToMove = mutableListOf<TabModel>()
        for (index in 0 until tabIds.length()) {
            val numericId = tabIds.getInt(index)
            val uuid = TabIdMapper.getUuid(numericId)
                ?: throw IllegalArgumentException("Tab not found: $numericId")
            val tab = tabEngine.getTab(uuid)
                ?: throw IllegalArgumentException("Tab not found: $numericId")
            if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
                throw SecurityException("Access to private tab denied")
            }
            tabsToMove += tab
        }

        val privateFlags = tabsToMove.map { it.isPrivate || it.isIncognito }.distinct()
        if (privateFlags.size > 1) {
            throw IllegalArgumentException("A tab group cannot mix normal and private tabs")
        }
        val privateGroup = privateFlags.singleOrNull() == true
        val targetGroup = existingGroup ?: if (privateGroup) {
            val sessionId = tabsToMove.first().privateSessionId
                ?: sender.privateSessionId
                ?: throw IllegalStateException("Private tab has no owning session")
            tabEngine.createPrivateGroup(sessionId, options.optString("title", "Group"))
        } else {
            tabEngine.createGroup(options.optString("title", "Group"), isIncognito = false)
        }

        if ((targetGroup.isPrivate || targetGroup.isIncognito) != privateGroup) {
            throw IllegalArgumentException("Cannot move normal and private tabs into the same group")
        }
        val targetSession = targetGroup.privateSessionId
        if (privateGroup && tabsToMove.any { it.privateSessionId != null && targetSession != null && it.privateSessionId != targetSession }) {
            throw SecurityException("Private tabs belong to different private sessions")
        }

        tabsToMove.forEach { tab ->
            tabEngine.moveTabToGroup(tab.id, targetGroup.id)
            val moved = tabEngine.getTab(tab.id)
            if (moved?.groupId != targetGroup.id) {
                throw IllegalStateException("Tab ${tab.id} could not be moved into group ${targetGroup.id}")
            }
        }
        return TabGroupIdMapper.getIntId(targetGroup.id)
    }

    fun ungroup(sender: ExtensionSender, tabIds: List<Int>): JSONObject {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) {
            throw IllegalStateException(valResult.reason)
        }
        for (numericId in tabIds) {
            val uuid = TabIdMapper.getUuid(numericId)
                ?: throw IllegalArgumentException("Tab not found: $numericId")
            val tab = tabEngine.getTab(uuid)
                ?: throw IllegalArgumentException("Tab not found: $numericId")
            if ((tab.isPrivate || tab.isIncognito) && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
                throw SecurityException("Access to private tab denied")
            }
            tabEngine.updateTab(uuid) { it.copy(groupId = null) }
            if (tabEngine.getTab(uuid)?.groupId != null) {
                throw IllegalStateException("Tab ${tab.id} could not be ungrouped")
            }
        }
        return JSONObject().put("status", "success")
    }

    fun executeScript(
        sender: ExtensionSender,
        tabId: Int?,
        details: JSONObject,
        callback: (JSONArray?, String?) -> Unit
    ) {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) {
            callback(null, valResult.reason)
            return
        }
        val targetUuid = if (tabId != null) TabIdMapper.getUuid(tabId) else tabEngine.getActiveTab()?.id
        if (targetUuid == null) {
            callback(null, "TABS_NOT_FOUND")
            return
        }
        val targetTab = tabEngine.getTab(targetUuid)
        if (targetTab == null) {
            callback(null, "TABS_NOT_FOUND")
            return
        }
        if (targetTab.isPrivate && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
            callback(null, "TABS_PRIVATE_DENIED")
            return
        }

        val code = details.optString("code", "")
        val file = details.optString("file", "")
        val webView = tabEngine.getWebView(targetUuid)
        if (webView == null) {
            callback(null, "TABS_WEBVIEW_NOT_FOUND")
            return
        }

        val scriptToRun = when {
            code.isNotBlank() -> code
            file.isNotBlank() -> {
                val ext = registry.getExtension(sender.extensionId)
                if (ext == null) {
                    callback(null, "EXTENSION_NOT_FOUND")
                    return
                }
                val cleanPath = file.removePrefix("/").removePrefix("./")
                val extDir = ExtensionDirectoryResolver.getExtensionDir(webView.context, ext.id)
                val scriptFile = ExtensionDirectoryResolver.findFileCaseInsensitive(extDir, cleanPath)
                if (scriptFile == null || !scriptFile.exists()) {
                    callback(null, "SCRIPT_FILE_NOT_FOUND")
                    return
                }
                scriptFile.readText()
            }
            else -> {
                callback(null, "SCRIPT_EMPTY")
                return
            }
        }

        android.os.Handler(android.os.Looper.getMainLooper()).post {
            webView.evaluateJavascript(scriptToRun) { rawRes ->
                val array = JSONArray()
                if (rawRes != null && rawRes != "null") {
                    array.put(rawRes.removeSurrounding("\""))
                } else {
                    array.put(JSONObject.NULL)
                }
                callback(array, null)
            }
        }
    }

    fun insertCSS(
        sender: ExtensionSender,
        tabId: Int?,
        details: JSONObject,
        callback: (Boolean, String?) -> Unit
    ) {
        val valResult = ExtensionMessagingValidator.validateSender(sender, registry, permissionManager)
        if (valResult is ExtensionMessagingValidator.ValidationResult.Denied) {
            callback(false, valResult.reason)
            return
        }
        val targetUuid = if (tabId != null) TabIdMapper.getUuid(tabId) else tabEngine.getActiveTab()?.id
        if (targetUuid == null) {
            callback(false, "TABS_NOT_FOUND")
            return
        }
        val targetTab = tabEngine.getTab(targetUuid)
        if (targetTab == null) {
            callback(false, "TABS_NOT_FOUND")
            return
        }
        if (targetTab.isPrivate && !permissionManager.isAllowedInPrivate(sender.extensionId)) {
            callback(false, "TABS_PRIVATE_DENIED")
            return
        }

        val code = details.optString("code", "")
        val file = details.optString("file", "")
        val webView = tabEngine.getWebView(targetUuid)
        if (webView == null) {
            callback(false, "TABS_WEBVIEW_NOT_FOUND")
            return
        }

        val cssContent = when {
            code.isNotBlank() -> code
            file.isNotBlank() -> {
                val ext = registry.getExtension(sender.extensionId)
                if (ext == null) {
                    callback(false, "EXTENSION_NOT_FOUND")
                    return
                }
                val cleanPath = file.removePrefix("/").removePrefix("./")
                val extDir = ExtensionDirectoryResolver.getExtensionDir(webView.context, ext.id)
                val cssFile = ExtensionDirectoryResolver.findFileCaseInsensitive(extDir, cleanPath)
                if (cssFile == null || !cssFile.exists()) {
                    callback(false, "CSS_FILE_NOT_FOUND")
                    return
                }
                cssFile.readText()
            }
            else -> ""
        }

        val escaped = JSONObject.quote(cssContent)
        val js = """
            (function() {
                var s = document.createElement('style');
                s.setAttribute('data-orion-extension', '${sender.extensionId}');
                s.textContent = $escaped;
                (document.head || document.documentElement).appendChild(s);
            })();
        """.trimIndent()

        android.os.Handler(android.os.Looper.getMainLooper()).post {
            webView.evaluateJavascript(js) {
                callback(true, null)
            }
        }
    }

    fun removeCSS(
        sender: ExtensionSender,
        tabId: Int?,
        details: JSONObject,
        callback: (Boolean, String?) -> Unit
    ) {
        val targetUuid = if (tabId != null) TabIdMapper.getUuid(tabId) else tabEngine.getActiveTab()?.id
        if (targetUuid == null) {
            callback(false, "TABS_NOT_FOUND")
            return
        }
        val webView = tabEngine.getWebView(targetUuid)
        if (webView == null) {
            callback(false, "TABS_WEBVIEW_NOT_FOUND")
            return
        }
        val js = """
            (function() {
                var styles = document.querySelectorAll('style[data-orion-extension="${sender.extensionId}"]');
                for (var i = 0; i < styles.length; i++) {
                    styles[i].parentNode && styles[i].parentNode.removeChild(styles[i]);
                }
            })();
        """.trimIndent()
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            webView.evaluateJavascript(js) {
                callback(true, null)
            }
        }
    }
}
