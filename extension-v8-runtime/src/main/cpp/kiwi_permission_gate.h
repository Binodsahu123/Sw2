#ifndef KIWI_PERMISSION_GATE_H
#define KIWI_PERMISSION_GATE_H

#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace orion::v8runtime {

/**
 * Kiwi-style native C++ permission gate & local metadata cache running inside
 * the isolated `:v8worker` process.
 *
 * Responsibilities:
 * 1. Cache each MV3 extension's granted API permissions and host match patterns
 *    in C++ before the Service Worker starts so unauthorized `chrome.*` calls
 *    are rejected locally in C++ without crossing JNI or Android Binder IPC.
 * 2. Cache the extension's raw `manifest.json` and `_locales/.../messages.json`
 *    table for zero-IPC `chrome.runtime.getManifest()` and `chrome.i18n.getMessage()`
 *    fast-paths inside `KiwiExtensionApiDispatcher`.
 */
class KiwiPermissionGate {
public:
    static KiwiPermissionGate& GetInstance();

    void ConfigureExtension(const std::string& extensionId,
                            const std::string& permissionsJson,
                            const std::string& hostPatternsJson,
                            const std::string& manifestJson,
                            const std::string& messagesJson,
                            bool allowedInPrivate = false,
                            bool allowedFileSchemeAccess = false,
                            const std::string& blockedHostPatternsJson = "[]",
                            const std::string& blockedPermissionsJson = "[]");

    /**
     * Live incremental permission sync (Kiwi/Chromium `UpdateExtensionPermissions`).
     * Atomically replaces the extension's granted API set, host patterns, Incognito
     * flag, `file://` flag, and explicit user-blocked overrides while preserving
     * cached manifest.json & i18n tables.
     */
    void UpdatePermissions(const std::string& extensionId,
                           const std::string& permissionsJson,
                           const std::string& hostPatternsJson,
                           bool allowedInPrivate,
                           bool allowedFileSchemeAccess,
                           const std::string& blockedHostPatternsJson = "[]",
                           const std::string& blockedPermissionsJson = "[]");

    void RemoveExtension(const std::string& extensionId);
    void ClearAll();

    bool IsConfigured(const std::string& extensionId) const;
    bool IsAllowedInPrivate(const std::string& extensionId) const;
    bool IsAllowedFileSchemeAccess(const std::string& extensionId) const;

    /**
     * Validates a `chrome.*` API invocation against the cached permissions for
     * `extensionId`. If no policy has been registered for `extensionId`, returns
     * true so host-side enforcement remains the fallback.
     */
    bool CheckApiCall(const std::string& extensionId,
                      const std::string& apiName,
                      const std::string& argsJson,
                      std::string& outDenialReason) const;

    bool HasHostPermission(const std::string& extensionId,
                           const std::string& url) const;

    bool GetManifestJson(const std::string& extensionId,
                         std::string& outManifestJson) const;

    /**
     * Resolves a localized message from the cached `messages.json` table.
     * Returns true if the extension has a configured i18n table (even if the
     * message key is absent, in which case outMessage is ""), false if no
     * i18n cache is present and the call should fall through to host.
     */
    bool TryGetI18nMessage(const std::string& extensionId,
                           const std::string& messageName,
                           const std::vector<std::string>& substitutions,
                           std::string& outMessage) const;

private:
    struct ExtensionPolicy {
        bool configured = false;
        bool hasMessagesTable = false;
        bool allowedInPrivate = false;
        bool allowedFileSchemeAccess = false;
        std::unordered_set<std::string> permissions;
        std::vector<std::string> hostPatterns;
        std::vector<std::string> blockedHostPatterns;
        std::unordered_set<std::string> blockedPermissions;
        std::string manifestJson;
        std::unordered_map<std::string, std::string> exactMessages;
        std::unordered_map<std::string, std::string> lowerMessages;
    };

    KiwiPermissionGate() = default;
    ~KiwiPermissionGate() = default;

    static std::string ToLowerAscii(const std::string& s);
    static std::vector<std::string> ParseJsonStringArray(const std::string& json);
    static void ParseMessagesJson(const std::string& json,
                                  std::unordered_map<std::string, std::string>& exactOut,
                                  std::unordered_map<std::string, std::string>& lowerOut);
    static bool MatchesHostPattern(const std::string& pattern, const std::string& url);

    mutable std::mutex m_mutex;
    std::unordered_map<std::string, ExtensionPolicy> m_policies;
};

} // namespace orion::v8runtime

#endif // KIWI_PERMISSION_GATE_H
