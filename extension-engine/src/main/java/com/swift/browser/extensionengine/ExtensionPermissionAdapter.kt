package com.swift.browser.extensionengine

import android.content.Context
import android.util.Log
import com.swift.browser.permissionengine.ExtensionHostPatternMatcher
import com.swift.browser.permissionengine.ExtensionPermissionRepository
import com.swift.browser.permissionengine.PermissionDialogEngine
import com.swift.browser.permissionengine.PermissionEngineProvider
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Adapter implementing the Chrome Extension Permissions API (chrome.permissions.*),
 * bridging the extension runtime with the canonical permission engine architecture.
 */
class ExtensionPermissionAdapter(
    private val context: Context,
    private val repository: ExtensionPermissionRepository? = null
) {
    private val TAG = "ExtPermissionAdapter"

    private val permissionRepo: ExtensionPermissionRepository by lazy {
        repository ?: PermissionEngineProvider.get(context).getExtensionPermissionRepository()
    }

    private var registry: ExtensionRegistry? = null
    private var eventManager: EventManager? = null
    private val permissionChangeListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
    // (extId -> (tabId -> grantedOrigin)) for temporary Chrome `activeTab` grants
    private val activeTabGrants = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()
    // Tracks explicit BLOCK decisions set via adapter so live V8 sync includes arbitrary patterns
    // without needing changes outside :extension-engine.
    private val explicitBlockedHosts = ConcurrentHashMap<String, MutableSet<String>>()
    private val explicitBlockedApis = ConcurrentHashMap<String, MutableSet<String>>()

    fun hasRegisteredExtension(extensionId: String): Boolean {
        val cleanExtId = extensionId.lowercase().trim()
        if (cleanExtId.isBlank()) return false
        return registry?.getExtension(cleanExtId) != null
    }

    fun isHostExplicitlyBlocked(
        extensionId: String,
        url: String?,
        isPrivate: Boolean = false
    ): Boolean {
        if (url.isNullOrBlank()) return false
        val cleanExtId = extensionId.lowercase().trim()
        if (cleanExtId.isBlank()) return false
        return permissionRepo.isHostExplicitlyBlocked(cleanExtId, url, isPrivate)
    }

    fun getBlockedHostPatterns(extensionId: String, isPrivate: Boolean = false): List<String> {
        val cleanExtId = extensionId.lowercase().trim()
        if (cleanExtId.isBlank()) return emptyList()
        val blocked = linkedSetOf<String>()
        explicitBlockedHosts["$cleanExtId:false"]?.let { blocked.addAll(it) }
        if (isPrivate) {
            explicitBlockedHosts["$cleanExtId:true"]?.let { blocked.addAll(it) }
        }
        val ext = registry?.getExtension(cleanExtId)
        if (ext != null) {
            val candidates = buildSet {
                addAll(ext.hostPermissions)
                addAll(ext.optionalHostPermissions)
                ext.permissions.filterTo(this) { isHostPattern(it) }
                ext.optionalPermissions.filterTo(this) { isHostPattern(it) }
            }
            val privateDenied = isPrivate && !isAllowedInPrivate(cleanExtId)
            for (pattern in candidates) {
                val trimmed = pattern.trim()
                if (trimmed.isBlank()) continue
                val isBlocked = permissionRepo.getHostDecision(cleanExtId, trimmed, false) == "BLOCK" ||
                    (isPrivate && !privateDenied && permissionRepo.getHostDecision(cleanExtId, trimmed, true) == "BLOCK")
                if (isBlocked) blocked.add(trimmed)
            }
        }
        return blocked.toList().sorted()
    }

    fun getBlockedApiPermissions(extensionId: String, isPrivate: Boolean = false): List<String> {
        val cleanExtId = extensionId.lowercase().trim()
        if (cleanExtId.isBlank()) return emptyList()
        val blocked = linkedSetOf<String>()
        explicitBlockedApis["$cleanExtId:false"]?.let { blocked.addAll(it) }
        if (isPrivate) {
            explicitBlockedApis["$cleanExtId:true"]?.let { blocked.addAll(it) }
        }
        val ext = registry?.getExtension(cleanExtId)
        val candidates = buildSet {
            add("storage")
            add("runtime")
            add("tabs")
            add("activetab")
            add("sidepanel")
            add("action")
            if (ext != null) {
                ext.permissions.filterNot { isHostPattern(it) }.mapTo(this) { it.lowercase().trim() }
                ext.optionalPermissions.filterNot { isHostPattern(it) }.mapTo(this) { it.lowercase().trim() }
            }
        }
        val privateDenied = isPrivate && !isAllowedInPrivate(cleanExtId)
        for (perm in candidates) {
            if (perm.isBlank()) continue
            val isBlocked = permissionRepo.getApiDecision(cleanExtId, perm, false) == "BLOCK" ||
                (isPrivate && !privateDenied && permissionRepo.getApiDecision(cleanExtId, perm, true) == "BLOCK")
            if (isBlocked) blocked.add(perm)
        }
        return blocked.toList().sorted()
    }

    fun setRegistry(extensionRegistry: ExtensionRegistry) {
        this.registry = extensionRegistry
    }

    fun setEventManager(eventMgr: EventManager) {
        this.eventManager = eventMgr
    }

    fun addPermissionChangeListener(listener: (String) -> Unit) {
        permissionChangeListeners.addIfAbsent(listener)
    }

    fun removePermissionChangeListener(listener: (String) -> Unit) {
        permissionChangeListeners.remove(listener)
    }

    private fun notifyPermissionsChanged(extensionId: String) {
        val cleanExtId = extensionId.lowercase().trim()
        if (cleanExtId.isBlank()) return
        for (listener in permissionChangeListeners) {
            runCatching { listener(cleanExtId) }
        }
    }

    fun isAllowedInPrivate(extensionId: String): Boolean {
        val cleanExtId = extensionId.lowercase().trim()
        val ext = registry?.getExtension(cleanExtId)
        if (ext != null && !ext.allowedInPrivate) return false
        return permissionRepo.isAllowedInPrivate(cleanExtId)
    }

    fun setAllowedInPrivate(extensionId: String, allowed: Boolean) {
        val cleanExtId = extensionId.lowercase().trim()
        permissionRepo.setAllowedInPrivate(cleanExtId, allowed)
        registry?.getExtension(cleanExtId)?.let { current ->
            val updated = current.copy(allowedInPrivate = allowed)
            registry?.register(updated)
        }
        notifyPermissionsChanged(cleanExtId)
    }

    fun isAllowedFileSchemeAccess(extensionId: String): Boolean {
        val cleanExtId = extensionId.lowercase().trim()
        if (cleanExtId.isBlank()) return false
        return permissionRepo.isAllowedFileSchemeAccess(cleanExtId)
    }

    fun setAllowedFileSchemeAccess(extensionId: String, allowed: Boolean) {
        val cleanExtId = extensionId.lowercase().trim()
        if (cleanExtId.isBlank()) return
        permissionRepo.setAllowedFileSchemeAccess(cleanExtId, allowed)
        notifyPermissionsChanged(cleanExtId)
    }

    /**
     * Grants temporary Chrome `activeTab` host access for [extensionId] on [tabId] for [url]'s origin.
     * Revoked automatically when the tab navigates to a different origin or closes.
     */
    fun grantActiveTabAccess(extensionId: String, tabId: String, url: String?): Boolean {
        val cleanExtId = extensionId.lowercase().trim()
        val cleanTabId = tabId.trim()
        if (cleanExtId.isBlank() || cleanTabId.isBlank() || url.isNullOrBlank()) return false
        val origin = extractOriginKey(url) ?: return false
        if (origin.startsWith("file://") && !isAllowedFileSchemeAccess(cleanExtId)) return false
        val ext = registry?.getExtension(cleanExtId)
        if (ext != null && !ext.isEnabled) return false
        if (!hasExplicitApiPermission(cleanExtId, "activeTab")) return false
        activeTabGrants.computeIfAbsent(cleanExtId) { ConcurrentHashMap() }[cleanTabId] = origin
        return true
    }

    fun hasActiveTabAccess(extensionId: String, tabId: String?, url: String? = null): Boolean {
        val cleanExtId = extensionId.lowercase().trim()
        val cleanTabId = tabId?.trim().orEmpty()
        if (cleanExtId.isBlank() || cleanTabId.isBlank()) return false
        val grantedOrigin = activeTabGrants[cleanExtId]?.get(cleanTabId) ?: return false
        if (url.isNullOrBlank()) return true
        val currentOrigin = extractOriginKey(url) ?: return false
        return grantedOrigin == currentOrigin
    }

    fun revokeActiveTabForTab(tabId: String, newUrl: String? = null) {
        val cleanTabId = tabId.trim()
        if (cleanTabId.isBlank()) return
        val newOrigin = newUrl?.let { extractOriginKey(it) }
        for ((_, tabMap) in activeTabGrants) {
            if (newOrigin == null) {
                tabMap.remove(cleanTabId)
            } else {
                val existing = tabMap[cleanTabId]
                if (existing != null && existing != newOrigin) {
                    tabMap.remove(cleanTabId)
                }
            }
        }
    }

    fun revokeActiveTabForExtension(extensionId: String) {
        activeTabGrants.remove(extensionId.lowercase().trim())
    }

    private fun extractOriginKey(url: String): String? {
        val trimmed = url.trim()
        val sep = trimmed.indexOf("://")
        if (sep <= 0) return null
        val scheme = trimmed.substring(0, sep).lowercase()
        if (scheme == "about" || scheme == "swift" || scheme == "javascript" || scheme == "data") return null
        if (scheme == "file") return "file://"
        val rest = trimmed.substring(sep + 3)
        val endIdx = rest.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = (if (endIdx >= 0) rest.substring(0, endIdx) else rest)
            .substringAfterLast('@')
            .lowercase()
        if (authority.isBlank()) return null
        return "$scheme://$authority"
    }

    /**
     * Initializes default manifest permissions into the repository when an extension is loaded or registered.
     */
    fun onExtensionRegistered(extension: ParsedExtension) {
        val extId = extension.id.lowercase().trim()
        permissionRepo.initializeManifestGrants(
            extensionId = extId,
            requiredPermissions = extension.permissions,
            requiredHosts = extension.hostPermissions
        )
        if (extension.allowedInPrivate) {
            permissionRepo.setAllowedInPrivate(extId, true)
        }
        notifyPermissionsChanged(extId)
    }

    fun onExtensionUninstalled(extensionId: String) {
        val cleanExtId = extensionId.lowercase().trim()
        activeTabGrants.remove(cleanExtId)
        explicitBlockedHosts.remove("$cleanExtId:false")
        explicitBlockedHosts.remove("$cleanExtId:true")
        explicitBlockedApis.remove("$cleanExtId:false")
        explicitBlockedApis.remove("$cleanExtId:true")
        permissionRepo.removeAllForExtension(cleanExtId)
        notifyPermissionsChanged(cleanExtId)
    }

    /**
     * chrome.permissions.contains(permissions, callback)
     * Checks if the specified permissions and/or origins are currently granted.
     */
    fun contains(
        extensionId: String,
        permissions: List<String> = emptyList(),
        origins: List<String> = emptyList(),
        isPrivate: Boolean = false
    ): Boolean {
        val cleanExtId = extensionId.lowercase().trim()
        if (cleanExtId.isBlank()) return false
        if (isPrivate && !isAllowedInPrivate(cleanExtId)) return false

        val ext = registry?.getExtension(cleanExtId)
        if (ext != null && !ext.isEnabled) return false

        // Verify API permissions
        for (perm in permissions) {
            val cleanPerm = perm.lowercase().trim()
            if (cleanPerm.isBlank()) continue
            if (!hasApiPermission(cleanExtId, cleanPerm, isPrivate)) {
                return false
            }
        }

        // Verify Host origins
        val grantedHosts = permissionRepo.getGrantedHostPatterns(cleanExtId, isPrivate).toMutableSet()
        if (ext != null) {
            ext.hostPermissions.filter { permissionRepo.getHostDecision(cleanExtId, it, isPrivate) != "BLOCK" }
                .forEach { grantedHosts.add(it) }
            ext.permissions.filter { isHostPattern(it) && permissionRepo.getHostDecision(cleanExtId, it, isPrivate) != "BLOCK" }
                .forEach { grantedHosts.add(it) }
        }

        for (origin in origins) {
            val cleanOrigin = origin.trim()
            if (cleanOrigin.isBlank()) continue
            val lowerOrigin = cleanOrigin.lowercase()
            if (lowerOrigin.startsWith("chrome://") ||
                lowerOrigin.startsWith("swift://") ||
                lowerOrigin.startsWith("about:") ||
                (lowerOrigin.startsWith("file://") && !isAllowedFileSchemeAccess(cleanExtId))
            ) {
                return false
            }
            if (permissionRepo.isHostExplicitlyBlocked(cleanExtId, cleanOrigin, isPrivate)) {
                return false
            }
            val hasHost = grantedHosts.any { granted ->
                ExtensionHostPatternMatcher.isSubsetPattern(cleanOrigin, granted) ||
                    ExtensionHostPatternMatcher.matches(granted, cleanOrigin)
            }
            if (!hasHost) {
                return false
            }
        }

        return true
    }

    fun getPermissionDecision(extensionId: String, permission: String, isPrivate: Boolean = false): String =
        permissionRepo.getApiDecision(extensionId, permission, isPrivate)

    fun setPermissionDecision(
        extensionId: String,
        permission: String,
        decision: String,
        isPrivate: Boolean = false
    ): Boolean {
        val ok = permissionRepo.setApiDecision(extensionId, permission, decision, isPrivate)
        if (ok) {
            val cleanExtId = extensionId.lowercase().trim()
            val cleanPerm = permission.lowercase().trim()
            val key = "$cleanExtId:$isPrivate"
            if (decision.equals("BLOCK", ignoreCase = true)) {
                explicitBlockedApis.computeIfAbsent(key) { ConcurrentHashMap.newKeySet() }.add(cleanPerm)
            } else {
                explicitBlockedApis[key]?.remove(cleanPerm)
            }
            notifyPermissionsChanged(cleanExtId)
        }
        return ok
    }

    fun getHostDecision(extensionId: String, hostPattern: String, isPrivate: Boolean = false): String =
        permissionRepo.getHostDecision(extensionId, hostPattern, isPrivate)

    fun setHostDecision(
        extensionId: String,
        hostPattern: String,
        decision: String,
        isPrivate: Boolean = false
    ): Boolean {
        val ok = permissionRepo.setHostDecision(extensionId, hostPattern, decision, isPrivate)
        if (ok) {
            val cleanExtId = extensionId.lowercase().trim()
            val cleanPattern = hostPattern.trim()
            val key = "$cleanExtId:$isPrivate"
            if (decision.equals("BLOCK", ignoreCase = true)) {
                explicitBlockedHosts.computeIfAbsent(key) { ConcurrentHashMap.newKeySet() }.add(cleanPattern)
            } else {
                explicitBlockedHosts[key]?.remove(cleanPattern)
            }
            notifyPermissionsChanged(cleanExtId)
        }
        return ok
    }

    /**
     * chrome.permissions.getAll(callback)
     * Retrieves all currently granted permissions and origins for the extension.
     */
    fun getAll(
        extensionId: String,
        isPrivate: Boolean = false
    ): ExtensionPermissionsObject {
        val cleanExtId = extensionId.lowercase().trim()
        if (cleanExtId.isBlank()) return ExtensionPermissionsObject()
        if (isPrivate && !isAllowedInPrivate(cleanExtId)) return ExtensionPermissionsObject()

        val ext = registry?.getExtension(cleanExtId)
        val allPerms = mutableSetOf<String>()
        val allOrigins = mutableSetOf<String>()

        // 1. Static manifest declared required permissions (excluding user-blocked overrides)
        if (ext != null) {
            for (p in ext.permissions) {
                if (isHostPattern(p)) {
                    if (permissionRepo.getHostDecision(cleanExtId, p, isPrivate) != "BLOCK") {
                        allOrigins.add(ExtensionHostPatternMatcher.normalizePattern(p))
                    }
                } else {
                    val cleanP = p.lowercase().trim()
                    if (permissionRepo.getApiDecision(cleanExtId, cleanP, isPrivate) != "BLOCK") {
                        allPerms.add(cleanP)
                    }
                }
            }
            for (h in ext.hostPermissions) {
                if (permissionRepo.getHostDecision(cleanExtId, h, isPrivate) != "BLOCK") {
                    allOrigins.add(ExtensionHostPatternMatcher.normalizePattern(h))
                }
            }
        }

        // 2. Dynamic grants from repository
        val dynamicApi = permissionRepo.getGrantedApiPermissions(cleanExtId, isPrivate)
        allPerms.addAll(dynamicApi)

        val dynamicHosts = permissionRepo.getGrantedHostPatterns(cleanExtId, isPrivate)
        for (dh in dynamicHosts) {
            allOrigins.add(ExtensionHostPatternMatcher.normalizePattern(dh))
        }

        return ExtensionPermissionsObject(
            permissions = allPerms.toList().sorted(),
            origins = allOrigins.toList().sorted()
        )
    }

    /**
     * chrome.permissions.request(permissions, callback)
     * Requests optional permissions and/or origins specified in manifest.
     */
    fun request(
        request: ExtensionPermissionRequest,
        onResult: (ExtensionPermissionResult) -> Unit
    ) {
        val cleanExtId = request.extensionId.lowercase().trim()
        val ext = registry?.getExtension(cleanExtId)
        if (ext == null) {
            onResult(ExtensionPermissionResult.Error("EXTENSION_NOT_FOUND", ExtensionPermissionErrors.EXTENSION_NOT_FOUND))
            return
        }
        if (!ext.isEnabled) {
            onResult(ExtensionPermissionResult.Error("EXTENSION_DISABLED", ExtensionPermissionErrors.EXTENSION_DISABLED))
            return
        }

        if (request.isPrivate && !isAllowedInPrivate(cleanExtId)) {
            onResult(ExtensionPermissionResult.Denied("Extension is not permitted to run in private browsing mode."))
            return
        }

        val isInteractiveUiContext = request.sourceContext.equals("POPUP", ignoreCase = true) ||
            request.sourceContext.equals("OPTIONS", ignoreCase = true)
        if (!isInteractiveUiContext && !request.isUserGesture) {
            onResult(
                ExtensionPermissionResult.Error(
                    "USER_GESTURE_REQUIRED",
                    ExtensionPermissionErrors.USER_GESTURE_REQUIRED
                )
            )
            return
        }

        val requestedPerms = request.permissions.map { it.lowercase().trim() }.filter { it.isNotBlank() }
        val requestedOrigins = request.origins.map { it.trim() }.filter { it.isNotBlank() }

        if (requestedPerms.isEmpty() && requestedOrigins.isEmpty()) {
            onResult(ExtensionPermissionResult.Granted(emptyList(), emptyList()))
            return
        }

        // Validate that requested API permissions are declared in optional_permissions (or permissions)
        val declaredOptional = ext.optionalPermissions.map { it.lowercase().trim() }.toSet()
        val declaredPerms = ext.permissions.map { it.lowercase().trim() }.toSet()
        val declaredOptionalHosts = ext.optionalHostPermissions.map { it.trim() }.toSet()
        val declaredHosts = ext.hostPermissions.map { it.trim() }.toSet()

        for (p in requestedPerms) {
            if (!declaredOptional.contains(p) && !declaredPerms.contains(p)) {
                onResult(
                    ExtensionPermissionResult.Error(
                        "NOT_DECLARED_OPTIONAL",
                        "Permission '$p' is not declared in optional_permissions in manifest."
                    )
                )
                return
            }
        }

        // Validate that requested origins are valid match patterns and allowed by manifest
        for (origin in requestedOrigins) {
            if (!ExtensionHostPatternMatcher.isValidPattern(origin)) {
                onResult(
                    ExtensionPermissionResult.Error(
                        "INVALID_MATCH_PATTERN",
                        "Origin pattern '$origin' is not a valid match pattern."
                    )
                )
                return
            }

            val isDeclared = declaredOptionalHosts.any { ExtensionHostPatternMatcher.isSubsetPattern(origin, it) } ||
                    declaredHosts.any { ExtensionHostPatternMatcher.isSubsetPattern(origin, it) } ||
                    declaredOptional.any { it == "<all_urls>" || it == "*://*/*" || ExtensionHostPatternMatcher.isSubsetPattern(origin, it) } ||
                    declaredPerms.any { it == "<all_urls>" || it == "*://*/*" || ExtensionHostPatternMatcher.isSubsetPattern(origin, it) }

            if (!isDeclared) {
                onResult(
                    ExtensionPermissionResult.Error(
                        "NOT_DECLARED_OPTIONAL",
                        "Host pattern '$origin' is not declared in optional_host_permissions or optional_permissions in manifest."
                    )
                )
                return
            }
        }

        // If already granted, immediately return success
        if (contains(cleanExtId, requestedPerms, requestedOrigins, request.isPrivate)) {
            onResult(ExtensionPermissionResult.Granted(requestedPerms, requestedOrigins))
            return
        }

        // Dispatch UI permission prompt via PermissionDialogEngine
        PermissionDialogEngine.showExtensionPrompt(
            requestId = request.requestId,
            extensionId = cleanExtId,
            extensionName = ext.name,
            permissions = requestedPerms,
            origins = requestedOrigins,
            onResponse = { granted ->
                if (granted) {
                    for (p in requestedPerms) {
                        permissionRepo.grantPermission(
                            extensionId = cleanExtId,
                            permission = p,
                            scopeType = "API",
                            source = "OPTIONAL_RUNTIME",
                            isPrivate = request.isPrivate
                        )
                    }
                    for (o in requestedOrigins) {
                        permissionRepo.grantPermission(
                            extensionId = cleanExtId,
                            permission = o,
                            scopeType = "HOST",
                            source = "OPTIONAL_RUNTIME",
                            isPrivate = request.isPrivate
                        )
                    }

                    // Sync live permission changes into :v8worker C++ KiwiPermissionGate
                    notifyPermissionsChanged(cleanExtId)

                    // Broadcast chrome.permissions.onAdded event
                    broadcastPermissionsAdded(cleanExtId, requestedPerms, requestedOrigins)

                    onResult(ExtensionPermissionResult.Granted(requestedPerms, requestedOrigins))
                } else {
                    onResult(ExtensionPermissionResult.Denied("User rejected permission request."))
                }
            }
        )
    }

    /**
     * chrome.permissions.remove(permissions, callback)
     * Revokes optional permissions or origins previously requested at runtime.
     */
    fun remove(
        extensionId: String,
        permissions: List<String> = emptyList(),
        origins: List<String> = emptyList(),
        isPrivate: Boolean = false,
        onResult: (ExtensionPermissionResult) -> Unit
    ) {
        val cleanExtId = extensionId.lowercase().trim()
        val ext = registry?.getExtension(cleanExtId)
        if (ext == null) {
            onResult(ExtensionPermissionResult.Error("EXTENSION_NOT_FOUND", ExtensionPermissionErrors.EXTENSION_NOT_FOUND))
            return
        }

        val cleanPerms = permissions.map { it.lowercase().trim() }.filter { it.isNotBlank() }
        val cleanOrigins = origins.map { it.trim() }.filter { it.isNotBlank() }

        // Security check: cannot remove required manifest permissions (including MV2 host patterns in permissions[])
        val requiredPerms = ext.permissions.filterNot { isHostPattern(it) }.map { it.lowercase().trim() }.toSet()
        val requiredHosts = (ext.hostPermissions + ext.permissions.filter { isHostPattern(it) })
            .map { ExtensionHostPatternMatcher.normalizePattern(it) }
            .toSet()

        for (p in cleanPerms) {
            if (requiredPerms.contains(p)) {
                onResult(
                    ExtensionPermissionResult.Error(
                        "CANNOT_REMOVE_REQUIRED",
                        "Cannot remove required manifest permission: $p"
                    )
                )
                return
            }
        }

        for (o in cleanOrigins) {
            val normalizedOrigin = ExtensionHostPatternMatcher.normalizePattern(o)
            if (requiredHosts.contains(normalizedOrigin)) {
                onResult(
                    ExtensionPermissionResult.Error(
                        "CANNOT_REMOVE_REQUIRED",
                        "Cannot remove required manifest host permission: $o"
                    )
                )
                return
            }
        }

        val removedPerms = mutableListOf<String>()
        val removedOrigins = mutableListOf<String>()

        for (p in cleanPerms) {
            permissionRepo.revokePermission(cleanExtId, p, isPrivate)
            removedPerms.add(p)
        }

        for (o in cleanOrigins) {
            permissionRepo.revokePermission(cleanExtId, o, isPrivate)
            removedOrigins.add(o)
        }

        if (removedPerms.isNotEmpty() || removedOrigins.isNotEmpty()) {
            notifyPermissionsChanged(cleanExtId)
            broadcastPermissionsRemoved(cleanExtId, removedPerms, removedOrigins)
        }

        onResult(ExtensionPermissionResult.Granted(removedPerms, removedOrigins))
    }

    /**
     * Checks if the extension has permission to use a specific chrome.* API.
     */
    fun hasApiPermission(
        extensionId: String,
        requiredPermission: String,
        isPrivate: Boolean = false
    ): Boolean {
        val cleanExtId = extensionId.lowercase().trim()
        val cleanPerm = requiredPermission.lowercase().trim()
        if (cleanExtId.isBlank() || cleanPerm.isBlank()) return false
        if (isPrivate && !isAllowedInPrivate(cleanExtId)) return false

        val ext = registry?.getExtension(cleanExtId)
        if (ext != null && !ext.isEnabled) return false

        // 1. Check explicit user decision in canonical PermissionEngine repository first
        val explicitDecision = permissionRepo.getApiDecision(cleanExtId, cleanPerm, isPrivate)
        if (explicitDecision == "BLOCK") {
            return false
        }
        if (explicitDecision == "ALLOW_ONCE" || explicitDecision == "ALLOW_ALWAYS") {
            return true
        }

        // 2. Check manifest and implicit API capabilities if not explicitly blocked
        if (ext != null) {
            if (cleanPerm == "storage" || cleanPerm == "runtime" || cleanPerm == "tabs" || cleanPerm == "activetab") {
                return true
            }
            if (cleanPerm == "sidepanel" && ext.sidePanelPath.isNotBlank()) {
                return true
            }
            if (cleanPerm == "action" && (ext.actionSpec.hasAction || ext.popupPath.isNotBlank() || ext.actionPopup.isNotBlank())) {
                return true
            }
            if (ext.permissions.any { p ->
                val cp = p.trim().lowercase()
                cp == cleanPerm || (cleanPerm == "sidepanel" && cp == "side_panel")
            }) {
                return true
            }
        }

        return permissionRepo.hasApiPermission(cleanExtId, cleanPerm, isPrivate)
    }

    /**
     * Checks if [requiredPermission] is explicitly granted via manifest or runtime approval
     * (without implicit `tabs`/`storage`/`activeTab` convenience grants). Used for Chromium-accurate
     * sensitive field redaction (`tabs`), `activeTab` activation, and `unlimitedStorage` quota bypass.
     */
    fun hasExplicitApiPermission(
        extensionId: String,
        requiredPermission: String,
        isPrivate: Boolean = false
    ): Boolean {
        val cleanExtId = extensionId.lowercase().trim()
        val cleanPerm = requiredPermission.lowercase().trim()
        if (cleanExtId.isBlank() || cleanPerm.isBlank()) return false
        if (isPrivate && !isAllowedInPrivate(cleanExtId)) return false

        val ext = registry?.getExtension(cleanExtId)
        if (ext != null && !ext.isEnabled) return false

        val explicitDecision = permissionRepo.getApiDecision(cleanExtId, cleanPerm, isPrivate)
        if (explicitDecision == "BLOCK") return false
        if (explicitDecision == "ALLOW_ONCE" || explicitDecision == "ALLOW_ALWAYS") return true

        if (ext != null && ext.permissions.any { p ->
                val cp = p.trim().lowercase()
                cp == cleanPerm || (cleanPerm == "sidepanel" && cp == "side_panel")
            }
        ) {
            return true
        }
        return permissionRepo.hasApiPermission(cleanExtId, cleanPerm, isPrivate)
    }

    /**
     * Checks if the extension has host access to the specified web URL.
     */
    fun hasHostPermission(
        extensionId: String,
        url: String?,
        isPrivate: Boolean = false,
        tabId: String? = null
    ): Boolean {
        if (url == null || url.isBlank() || url.startsWith("about:") || url.startsWith("swift:")) {
            return false
        }
        val cleanExtId = extensionId.lowercase().trim()
        if (cleanExtId.isBlank()) return false
        if (isPrivate && !isAllowedInPrivate(cleanExtId)) return false
        if (url.trim().startsWith("file://", ignoreCase = true) && !isAllowedFileSchemeAccess(cleanExtId)) {
            return false
        }

        val ext = registry?.getExtension(cleanExtId)
        if (ext != null && !ext.isEnabled) return false

        // 0. ActiveTab temporary per-tab grant
        if (tabId != null && hasActiveTabAccess(cleanExtId, tabId, url)) {
            return true
        }

        // 1. Check if explicitly blocked by user override in PermissionEngine repository
        if (permissionRepo.isHostExplicitlyBlocked(cleanExtId, url, isPrivate)) {
            return false
        }

        // 2. Check repository grants (including session ALLOW_ONCE and dynamic runtime grants)
        if (permissionRepo.hasHostPermission(cleanExtId, url, isPrivate)) {
            return true
        }

        // 3. Check manifest host permissions (excluding any pattern explicitly blocked by user)
        if (ext != null) {
            val activeManifestHosts = ext.hostPermissions.filter {
                permissionRepo.getHostDecision(cleanExtId, it, isPrivate) != "BLOCK"
            }
            if (ExtensionHostPatternMatcher.matchesAny(activeManifestHosts, url)) {
                return true
            }
            val activePermHosts = ext.permissions.filter {
                isHostPattern(it) && permissionRepo.getHostDecision(cleanExtId, it, isPrivate) != "BLOCK"
            }
            if (ExtensionHostPatternMatcher.matchesAny(activePermHosts, url)) {
                return true
            }
        }

        return false
    }

    private fun isHostPattern(pattern: String): Boolean {
        val p = pattern.trim()
        return p == "<all_urls>" || p.contains("://") || p.startsWith("*:")
    }

    private fun broadcastPermissionsAdded(extensionId: String, perms: List<String>, origins: List<String>) {
        try {
            val payload = JSONObject().apply {
                put("permissions", JSONArray(perms))
                put("origins", JSONArray(origins))
            }
            eventManager?.triggerEventForExtension(extensionId, "permissions.onAdded", payload)
        } catch (e: Exception) {
            Log.e(TAG, "Error broadcasting permissions.onAdded event", e)
        }
    }

    private fun broadcastPermissionsRemoved(extensionId: String, perms: List<String>, origins: List<String>) {
        try {
            val payload = JSONObject().apply {
                put("permissions", JSONArray(perms))
                put("origins", JSONArray(origins))
            }
            eventManager?.triggerEventForExtension(extensionId, "permissions.onRemoved", payload)
        } catch (e: Exception) {
            Log.e(TAG, "Error broadcasting permissions.onRemoved event", e)
        }
    }
}
