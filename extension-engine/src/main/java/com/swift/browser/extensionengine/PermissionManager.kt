package com.swift.browser.extensionengine

import android.content.Context
import com.swift.browser.permissionengine.ExtensionHostPatternMatcher
import java.util.regex.Pattern

/**
 * Compatibility facade for extension permission queries, backed by ExtensionHostPatternMatcher
 * and ExtensionPermissionAdapter.
 */
class PermissionManager(
    val context: Context,
    val adapter: ExtensionPermissionAdapter
) {

    private var registry: ExtensionRegistry? = null

    fun setRegistry(extensionRegistry: ExtensionRegistry) {
        this.registry = extensionRegistry
        adapter.setRegistry(extensionRegistry)
    }

    fun isAllowedInPrivate(extensionId: String): Boolean {
        return adapter.isAllowedInPrivate(extensionId)
    }

    @Deprecated("Use isAllowedInPrivate instead", ReplaceWith("isAllowedInPrivate(extensionId)"))
    fun isAllowedInIncognito(extensionId: String): Boolean = isAllowedInPrivate(extensionId)

    fun setAllowedInPrivate(extensionId: String, allowed: Boolean) {
        adapter.setAllowedInPrivate(extensionId, allowed)
    }

    fun isAllowedFileSchemeAccess(extensionId: String): Boolean {
        return adapter.isAllowedFileSchemeAccess(extensionId)
    }

    fun setAllowedFileSchemeAccess(extensionId: String, allowed: Boolean) {
        adapter.setAllowedFileSchemeAccess(extensionId, allowed)
    }

    fun grantActiveTabAccess(extensionId: String, tabId: String, url: String?): Boolean {
        return adapter.grantActiveTabAccess(extensionId, tabId, url)
    }

    fun hasActiveTabAccess(extensionId: String, tabId: String?, url: String? = null): Boolean {
        return adapter.hasActiveTabAccess(extensionId, tabId, url)
    }

    fun revokeActiveTabForTab(tabId: String, newUrl: String? = null) {
        adapter.revokeActiveTabForTab(tabId, newUrl)
    }

    // Inspects whether the given active extension has authority over the specific site URL.
    fun hasHostPermission(extensionId: String, hostPermissions: List<String>, permissions: List<String>, url: String?): Boolean {
        if (url == null || url.isBlank() || url.startsWith("about:") || url.startsWith("swift:")) {
            return false
        }
        if (url.trim().startsWith("file://", ignoreCase = true) && !adapter.isAllowedFileSchemeAccess(extensionId)) {
            return false
        }

        // 0. Explicit user BLOCK on any matching host pattern always wins over manifest fallback
        if (adapter.isHostExplicitlyBlocked(extensionId, url)) {
            return false
        }

        // 1. Check direct adapter
        if (adapter.hasHostPermission(extensionId, url)) {
            return true
        }

        // 2. Fallback check against provided manifest host lists (excluding explicitly BLOCKED patterns)
        val combinedHosts = (hostPermissions + permissions.filter { isUrlPattern(it) }).filter {
            adapter.getHostDecision(extensionId, it) != "BLOCK"
        }
        return ExtensionHostPatternMatcher.matchesAny(combinedHosts, url)
    }

    fun hasHostPermission(extensionId: String, url: String?, tabId: String? = null): Boolean {
        return adapter.hasHostPermission(extensionId, url, tabId = tabId)
    }

    // Checks if the extension was granted standard API permission string (e.g., "storage", "tabs").
    fun hasApiPermission(extensionId: String, requiredPermission: String): Boolean {
        return adapter.hasApiPermission(extensionId, requiredPermission)
    }

    fun hasExplicitApiPermission(extensionId: String, requiredPermission: String, isPrivate: Boolean = false): Boolean {
        return adapter.hasExplicitApiPermission(extensionId, requiredPermission, isPrivate)
    }

    // Checks if the extension was granted standard API permission string (e.g., "storage", "tabs").
    fun hasApiPermission(extensionId: String, permissions: List<String>, requiredPermission: String): Boolean {
        if (adapter.getPermissionDecision(extensionId, requiredPermission) == "BLOCK") {
            return false
        }
        if (adapter.hasApiPermission(extensionId, requiredPermission)) {
            return true
        }
        // When the extension is registered, ExtensionPermissionAdapter is the single
        // source of truth so stale manifest lists cannot bypass revoked/disabled state.
        if (registry?.getExtension(extensionId) != null || adapter.hasRegisteredExtension(extensionId)) {
            return false
        }
        return permissions.any { it.trim().equals(requiredPermission.trim(), ignoreCase = true) }
    }

    private fun isUrlPattern(pattern: String): Boolean {
        return pattern.contains("://") || pattern == "<all_urls>" || pattern.startsWith("*:")
    }

    companion object {
        fun matchHostPattern(urlStr: String, pattern: String): Boolean {
            return ExtensionHostPatternMatcher.matches(pattern, urlStr)
        }
    }
}
