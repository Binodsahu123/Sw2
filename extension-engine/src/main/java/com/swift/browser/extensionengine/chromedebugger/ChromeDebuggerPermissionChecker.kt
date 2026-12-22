package com.swift.browser.extensionengine.chromedebugger

import com.swift.browser.extensionengine.ExtensionPermissionAdapter
import com.swift.browser.extensionengine.ExtensionRegistry
import com.swift.browser.extensionengine.PermissionManager

/**
 * Validates 'debugger' permission and security boundaries for chrome.debugger API.
 * Delegates to canonical Permission Engine and ExtensionRegistry.
 */
class ChromeDebuggerPermissionChecker(
    private val permissionManager: PermissionManager,
    private val permissionAdapter: ExtensionPermissionAdapter,
    private val registry: ExtensionRegistry
) {

    /**
     * Verifies that the extension has explicit 'debugger' permission via the canonical PermissionAdapter.
     */
    fun verifyDebuggerPermission(extensionId: String) {
        registry.getExtension(extensionId)
            ?: throw SecurityException(ChromeDebuggerErrors.ERROR_NO_DEBUGGER_PERMISSION)

        if (!registry.isExtensionEnabled(extensionId)) {
            throw SecurityException("SecurityError: Extension $extensionId is disabled")
        }

        // Trust canonical PermissionAdapter as single source of truth (respects explicit user BLOCK)
        if (!permissionAdapter.hasApiPermission(extensionId, "debugger")) {
            throw SecurityException(ChromeDebuggerErrors.ERROR_NO_DEBUGGER_PERMISSION)
        }
    }

    /**
     * Verifies target URL restriction rules (e.g. Chrome Web Store, internal settings, sensitive schemes).
     */
    fun isTargetAttachable(extensionId: String, targetUrl: String, isPrivateTab: Boolean): Boolean {
        if (isPrivateTab && !permissionManager.isAllowedInPrivate(extensionId)) {
            return false
        }

        val urlClean = targetUrl.trim().lowercase()

        // Sensitive browser internal schemes that extensions cannot attach to
        if (urlClean.startsWith("about:") ||
            urlClean.startsWith("swift://settings") ||
            urlClean.startsWith("swift://flags") ||
            urlClean.startsWith("swift://extensions") ||
            urlClean.startsWith("chrome://settings") ||
            urlClean.startsWith("chrome://flags") ||
            urlClean.startsWith("chrome://extensions") ||
            urlClean.startsWith("chrome://bookmarks") ||
            urlClean.startsWith("devtools://") ||
            (urlClean.startsWith("file://") && !permissionManager.isAllowedFileSchemeAccess(extensionId))
        ) {
            return false
        }

        // Extension pages of other extensions: only allow if extension has host permissions or debugger
        if (urlClean.startsWith("chrome-extension://")) {
            val targetExtId = urlClean.removePrefix("chrome-extension://").substringBefore("/")
            if (targetExtId != extensionId.lowercase()) {
                // Cannot attach to another extension unless specifically allowed
                if (!permissionAdapter.hasHostPermission(extensionId, "chrome-extension://$targetExtId/*")) {
                    return false
                }
            }
        }

        return true
    }
}
