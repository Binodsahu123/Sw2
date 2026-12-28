#include "kiwi_permission_gate.h"

#include <algorithm>
#include <cctype>
#include <cstddef>

namespace orion::v8runtime {

namespace {

constexpr size_t kMaxPermissionsPerExtension = 256;
constexpr size_t kMaxHostPatternsPerExtension = 512;
constexpr size_t kMaxManifestJsonBytes = 2 * 1024 * 1024;   // 2 MiB
constexpr size_t kMaxMessagesJsonBytes = 4 * 1024 * 1024;   // 4 MiB
constexpr size_t kMaxI18nEntries = 16384;

std::string NormalizeId(const std::string& id) {
    std::string out;
    out.reserve(id.size());
    for (unsigned char c : id) {
        if (!std::isspace(c)) {
            out.push_back(static_cast<char>(std::tolower(c)));
        }
    }
    return out;
}

bool SkipWs(const std::string& s, size_t& pos) {
    while (pos < s.size() && std::isspace(static_cast<unsigned char>(s[pos]))) {
        ++pos;
    }
    return pos < s.size();
}

// Minimal, zero-throw JSON string reader starting at `pos` pointing to '"'.
bool ReadJsonString(const std::string& s, size_t& pos, std::string& out) {
    out.clear();
    if (pos >= s.size() || s[pos] != '"') return false;
    ++pos;
    while (pos < s.size()) {
        char c = s[pos++];
        if (c == '"') {
            return true;
        }
        if (c == '\\') {
            if (pos >= s.size()) return false;
            char esc = s[pos++];
            switch (esc) {
                case '"': out.push_back('"'); break;
                case '\\': out.push_back('\\'); break;
                case '/': out.push_back('/'); break;
                case 'b': out.push_back('\b'); break;
                case 'f': out.push_back('\f'); break;
                case 'n': out.push_back('\n'); break;
                case 'r': out.push_back('\r'); break;
                case 't': out.push_back('\t'); break;
                case 'u': {
                    if (pos + 4 > s.size()) return false;
                    uint32_t cp = 0;
                    for (int i = 0; i < 4; ++i) {
                        char h = s[pos++];
                        cp <<= 4;
                        if (h >= '0' && h <= '9') cp |= static_cast<uint32_t>(h - '0');
                        else if (h >= 'a' && h <= 'f') cp |= static_cast<uint32_t>(h - 'a' + 10);
                        else if (h >= 'A' && h <= 'F') cp |= static_cast<uint32_t>(h - 'A' + 10);
                        else return false;
                    }
                    if (cp < 0x80) {
                        out.push_back(static_cast<char>(cp));
                    } else if (cp < 0x800) {
                        out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
                        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
                    } else {
                        out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
                        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
                        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
                    }
                    break;
                }
                default:
                    out.push_back(esc);
                    break;
            }
        } else {
            out.push_back(c);
        }
    }
    return false;
}

// Skips any JSON value (object, array, string, number, bool, null) with depth cap.
bool SkipJsonValue(const std::string& s, size_t& pos, int depth = 0) {
    if (depth > 32 || !SkipWs(s, pos)) return false;
    char c = s[pos];
    if (c == '"') {
        std::string ignored;
        return ReadJsonString(s, pos, ignored);
    }
    if (c == '{') {
        ++pos;
        if (!SkipWs(s, pos)) return false;
        if (s[pos] == '}') {
            ++pos;
            return true;
        }
        while (pos < s.size()) {
            std::string key;
            if (!SkipWs(s, pos) || !ReadJsonString(s, pos, key)) return false;
            if (!SkipWs(s, pos) || s[pos] != ':') return false;
            ++pos;
            if (!SkipJsonValue(s, pos, depth + 1)) return false;
            if (!SkipWs(s, pos)) return false;
            if (s[pos] == ',') {
                ++pos;
                continue;
            }
            if (s[pos] == '}') {
                ++pos;
                return true;
            }
            return false;
        }
        return false;
    }
    if (c == '[') {
        ++pos;
        if (!SkipWs(s, pos)) return false;
        if (s[pos] == ']') {
            ++pos;
            return true;
        }
        while (pos < s.size()) {
            if (!SkipJsonValue(s, pos, depth + 1)) return false;
            if (!SkipWs(s, pos)) return false;
            if (s[pos] == ',') {
                ++pos;
                continue;
            }
            if (s[pos] == ']') {
                ++pos;
                return true;
            }
            return false;
        }
        return false;
    }
    // Primitive token: true, false, null, or number
    while (pos < s.size()) {
        char ch = s[pos];
        if (ch == ',' || ch == '}' || ch == ']' || std::isspace(static_cast<unsigned char>(ch))) {
            break;
        }
        ++pos;
    }
    return true;
}

// Bounded iterative wildcard match (`*` matches 0+ chars) to prevent ReDoS.
bool WildcardMatchBounded(const std::string& pat, const std::string& str) {
    if (pat.size() > 4096 || str.size() > 16384) return false;
    size_t p = 0;
    size_t s = 0;
    size_t starIdx = std::string::npos;
    size_t matchIdx = 0;
    while (s < str.size()) {
        if (p < pat.size() && pat[p] == str[s]) {
            ++p;
            ++s;
        } else if (p < pat.size() && pat[p] == '*') {
            starIdx = p++;
            matchIdx = s;
        } else if (starIdx != std::string::npos) {
            p = starIdx + 1;
            s = ++matchIdx;
        } else {
            return false;
        }
    }
    while (p < pat.size() && pat[p] == '*') ++p;
    return p == pat.size();
}

// Returns the required permission key(s) for sensitive chrome.* APIs.
// Empty vector means the API is always available to any extension without a
// dedicated manifest permission (e.g. runtime, action, i18n, permissions, windows, tabs.query basic).
std::vector<std::string> RequiredPermissionsForApi(const std::string& apiLower) {
    auto dot = apiLower.find('.');
    if (dot == std::string::npos) return {};
    const std::string ns = apiLower.substr(0, dot);

    if (ns == "proxy") return {"proxy"};
    if (ns == "privacy") return {"privacy"};
    if (ns == "cookies") return {"cookies"};
    if (ns == "browsingdata") return {"browsingdata"};
    if (ns == "alarms") return {"alarms"};
    if (ns == "storage") return {"storage"};
    if (ns == "notifications") return {"notifications"};
    if (ns == "downloads") {
        if (apiLower == "downloads.open") return {"downloads.open"};
        return {"downloads"};
    }
    if (ns == "bookmarks") return {"bookmarks"};
    if (ns == "history") return {"history"};
    if (ns == "scripting") return {"scripting"};
    if (ns == "userscripts") return {"userscripts"};
    if (ns == "offscreen") return {"offscreen"};
    if (ns == "contentsettings") return {"contentsettings"};
    if (ns == "contextmenus") return {"contextmenus"};
    // commands and omnibox are top-level manifest keys in Chrome/Kiwi, not permissions[] entries.
    if (ns == "debugger") return {"debugger"};
    if (ns == "desktopcapture") return {"desktopcapture"};
    if (ns == "dns") return {"dns"};
    if (ns == "vpnprovider") return {"vpnprovider"};
    if (ns == "tabcapture") return {"tabcapture"};
    if (ns == "pagecapture") return {"pagecapture"};
    if (ns == "declarativecontent") return {"declarativecontent"};
    if (ns == "audio") return {"audio"};
    if (ns == "bluetooth" || ns == "bluetoothlowenergy" || ns == "bluetoothsocket") return {"bluetooth"};
    if (ns == "usb") return {"usb"};
    if (ns == "hid") return {"hid"};
    if (ns == "serial") return {"serial"};
    if (ns == "sockets") return {"sockets"};
    if (ns == "socket") return {"socket"};
    if (ns == "filesystem") return {"filesystem"};
    if (ns == "identity") return {"identity"};
    if (ns == "idle") return {"idle"};
    if (ns == "management") {
        if (apiLower == "management.getself" || apiLower == "management.uninstallself") {
            return {};
        }
        return {"management"};
    }
    if (ns == "power") return {"power"};
    if (ns == "search") return {"search"};
    if (ns == "sessions") return {"sessions"};
    if (ns == "sidepanel") return {"sidepanel", "side_panel"};
    if (ns == "tabgroups") return {"tabgroups"};
    if (ns == "topsites") return {"topsites"};
    if (ns == "tts") return {"tts"};
    if (ns == "webnavigation") return {"webnavigation"};
    if (ns == "system") {
        if (apiLower.rfind("system.cpu.", 0) == 0) return {"system.cpu"};
        if (apiLower.rfind("system.memory.", 0) == 0) return {"system.memory"};
        if (apiLower.rfind("system.storage.", 0) == 0) return {"system.storage"};
        if (apiLower.rfind("system.display.", 0) == 0) return {"system.display"};
        return {};
    }
    if (ns == "fontsettings") return {"fontsettings"};
    if (ns == "declarativenetrequest") {
        if (apiLower == "declarativenetrequest.getmatchedrules") {
            return {"declarativenetrequestfeedback"};
        }
        return {"declarativenetrequest", "declarativenetrequestwithhostaccess"};
    }
    if (ns == "webrequest") {
        // Any of webRequest, webRequestBlocking, or webRequestAuthProvider satisfies webRequest.
        return {"webrequest", "webrequestblocking", "webrequestauthprovider"};
    }
    return {};
}

} // namespace

KiwiPermissionGate& KiwiPermissionGate::GetInstance() {
    static KiwiPermissionGate instance;
    return instance;
}

std::string KiwiPermissionGate::ToLowerAscii(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    for (unsigned char c : s) {
        out.push_back(static_cast<char>(std::tolower(c)));
    }
    return out;
}

std::vector<std::string> KiwiPermissionGate::ParseJsonStringArray(const std::string& json) {
    std::vector<std::string> out;
    size_t pos = 0;
    if (!SkipWs(json, pos) || json[pos] != '[') return out;
    ++pos;
    if (!SkipWs(json, pos) || json[pos] == ']') return out;
    while (pos < json.size()) {
        std::string item;
        if (!SkipWs(json, pos)) break;
        if (json[pos] == '"') {
            if (!ReadJsonString(json, pos, item)) break;
            if (!item.empty()) out.push_back(std::move(item));
        } else {
            if (!SkipJsonValue(json, pos)) break;
        }
        if (!SkipWs(json, pos)) break;
        if (json[pos] == ',') {
            ++pos;
            continue;
        }
        break;
    }
    return out;
}

void KiwiPermissionGate::ParseMessagesJson(
    const std::string& json,
    std::unordered_map<std::string, std::string>& exactOut,
    std::unordered_map<std::string, std::string>& lowerOut) {
    exactOut.clear();
    lowerOut.clear();
    if (json.empty() || json.size() > kMaxMessagesJsonBytes) return;

    size_t pos = 0;
    if (!SkipWs(json, pos) || json[pos] != '{') return;
    ++pos;
    if (!SkipWs(json, pos) || json[pos] == '}') return;

    size_t count = 0;
    while (pos < json.size() && count < kMaxI18nEntries) {
        std::string msgKey;
        if (!SkipWs(json, pos) || !ReadJsonString(json, pos, msgKey)) break;
        if (!SkipWs(json, pos) || json[pos] != ':') break;
        ++pos;
        if (!SkipWs(json, pos)) break;

        if (json[pos] == '{') {
            ++pos;
            std::string msgValue;
            bool foundMessage = false;
            if (SkipWs(json, pos) && json[pos] != '}') {
                while (pos < json.size()) {
                    std::string field;
                    if (!SkipWs(json, pos) || !ReadJsonString(json, pos, field)) break;
                    if (!SkipWs(json, pos) || json[pos] != ':') break;
                    ++pos;
                    if (!SkipWs(json, pos)) break;
                    if (field == "message" && json[pos] == '"') {
                        if (ReadJsonString(json, pos, msgValue)) {
                            foundMessage = true;
                        } else {
                            break;
                        }
                    } else {
                        if (!SkipJsonValue(json, pos)) break;
                    }
                    if (!SkipWs(json, pos)) break;
                    if (json[pos] == ',') {
                        ++pos;
                        continue;
                    }
                    if (json[pos] == '}') {
                        ++pos;
                        break;
                    }
                    break;
                }
            } else if (pos < json.size() && json[pos] == '}') {
                ++pos;
            }
            if (foundMessage && !msgKey.empty()) {
                exactOut[msgKey] = msgValue;
                lowerOut[ToLowerAscii(msgKey)] = msgValue;
                ++count;
            }
        } else if (json[pos] == '"') {
            std::string directVal;
            if (!ReadJsonString(json, pos, directVal)) break;
            if (!msgKey.empty()) {
                exactOut[msgKey] = directVal;
                lowerOut[ToLowerAscii(msgKey)] = directVal;
                ++count;
            }
        } else {
            if (!SkipJsonValue(json, pos)) break;
        }

        if (!SkipWs(json, pos)) break;
        if (json[pos] == ',') {
            ++pos;
            continue;
        }
        break;
    }
}

void KiwiPermissionGate::ConfigureExtension(const std::string& extensionId,
                                            const std::string& permissionsJson,
                                            const std::string& hostPatternsJson,
                                            const std::string& manifestJson,
                                            const std::string& messagesJson,
                                            bool allowedInPrivate,
                                            bool allowedFileSchemeAccess,
                                            const std::string& blockedHostPatternsJson,
                                            const std::string& blockedPermissionsJson) {
    const std::string normId = NormalizeId(extensionId);
    if (normId.empty()) return;

    ExtensionPolicy policy;
    policy.configured = true;
    policy.allowedInPrivate = allowedInPrivate;
    policy.allowedFileSchemeAccess = allowedFileSchemeAccess;

    const auto perms = ParseJsonStringArray(permissionsJson);
    for (const auto& p : perms) {
        if (policy.permissions.size() >= kMaxPermissionsPerExtension) break;
        policy.permissions.insert(ToLowerAscii(p));
    }

    const auto hosts = ParseJsonStringArray(hostPatternsJson);
    for (const auto& h : hosts) {
        if (policy.hostPatterns.size() >= kMaxHostPatternsPerExtension) break;
        policy.hostPatterns.push_back(h);
    }

    const auto blockedHosts = ParseJsonStringArray(blockedHostPatternsJson);
    for (const auto& bh : blockedHosts) {
        if (policy.blockedHostPatterns.size() >= kMaxHostPatternsPerExtension) break;
        policy.blockedHostPatterns.push_back(bh);
    }

    const auto blockedPerms = ParseJsonStringArray(blockedPermissionsJson);
    for (const auto& bp : blockedPerms) {
        if (policy.blockedPermissions.size() >= kMaxPermissionsPerExtension) break;
        policy.blockedPermissions.insert(ToLowerAscii(bp));
    }

    if (!manifestJson.empty() && manifestJson.size() <= kMaxManifestJsonBytes) {
        policy.manifestJson = manifestJson;
    }

    if (!messagesJson.empty() && messagesJson.size() <= kMaxMessagesJsonBytes) {
        ParseMessagesJson(messagesJson, policy.exactMessages, policy.lowerMessages);
        policy.hasMessagesTable = true;
    }

    std::lock_guard<std::mutex> lock(m_mutex);
    m_policies[normId] = std::move(policy);
}

void KiwiPermissionGate::UpdatePermissions(const std::string& extensionId,
                                           const std::string& permissionsJson,
                                           const std::string& hostPatternsJson,
                                           bool allowedInPrivate,
                                           bool allowedFileSchemeAccess,
                                           const std::string& blockedHostPatternsJson,
                                           const std::string& blockedPermissionsJson) {
    const std::string normId = NormalizeId(extensionId);
    if (normId.empty()) return;

    std::unordered_set<std::string> nextPerms;
    const auto perms = ParseJsonStringArray(permissionsJson);
    for (const auto& p : perms) {
        if (nextPerms.size() >= kMaxPermissionsPerExtension) break;
        nextPerms.insert(ToLowerAscii(p));
    }

    std::vector<std::string> nextHosts;
    const auto hosts = ParseJsonStringArray(hostPatternsJson);
    for (const auto& h : hosts) {
        if (nextHosts.size() >= kMaxHostPatternsPerExtension) break;
        nextHosts.push_back(h);
    }

    std::vector<std::string> nextBlockedHosts;
    const auto blockedHosts = ParseJsonStringArray(blockedHostPatternsJson);
    for (const auto& bh : blockedHosts) {
        if (nextBlockedHosts.size() >= kMaxHostPatternsPerExtension) break;
        nextBlockedHosts.push_back(bh);
    }

    std::unordered_set<std::string> nextBlockedPerms;
    const auto blockedPerms = ParseJsonStringArray(blockedPermissionsJson);
    for (const auto& bp : blockedPerms) {
        if (nextBlockedPerms.size() >= kMaxPermissionsPerExtension) break;
        nextBlockedPerms.insert(ToLowerAscii(bp));
    }

    std::lock_guard<std::mutex> lock(m_mutex);
    ExtensionPolicy& policy = m_policies[normId];
    policy.configured = true;
    policy.allowedInPrivate = allowedInPrivate;
    policy.allowedFileSchemeAccess = allowedFileSchemeAccess;
    policy.permissions = std::move(nextPerms);
    policy.hostPatterns = std::move(nextHosts);
    policy.blockedHostPatterns = std::move(nextBlockedHosts);
    policy.blockedPermissions = std::move(nextBlockedPerms);
}

void KiwiPermissionGate::RemoveExtension(const std::string& extensionId) {
    const std::string normId = NormalizeId(extensionId);
    if (normId.empty()) return;
    std::lock_guard<std::mutex> lock(m_mutex);
    m_policies.erase(normId);
}

void KiwiPermissionGate::ClearAll() {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_policies.clear();
}

bool KiwiPermissionGate::IsConfigured(const std::string& extensionId) const {
    const std::string normId = NormalizeId(extensionId);
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_policies.find(normId);
    return it != m_policies.end() && it->second.configured;
}

bool KiwiPermissionGate::IsAllowedInPrivate(const std::string& extensionId) const {
    const std::string normId = NormalizeId(extensionId);
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_policies.find(normId);
    return it != m_policies.end() && it->second.allowedInPrivate;
}

bool KiwiPermissionGate::IsAllowedFileSchemeAccess(const std::string& extensionId) const {
    const std::string normId = NormalizeId(extensionId);
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_policies.find(normId);
    return it != m_policies.end() && it->second.allowedFileSchemeAccess;
}

bool KiwiPermissionGate::CheckApiCall(const std::string& extensionId,
                                      const std::string& apiName,
                                      const std::string& /*argsJson*/,
                                      std::string& outDenialReason) const {
    outDenialReason.clear();
    const std::string normId = NormalizeId(extensionId);
    const std::string apiLower = ToLowerAscii(apiName);

    // Internal callback plumbing APIs are always allowed.
    if (apiLower.rfind("extension.", 0) == 0 ||
        apiLower.rfind("i18n.", 0) == 0 ||
        apiLower.rfind("permissions.", 0) == 0 ||
        apiLower.rfind("port.", 0) == 0 ||
        apiLower.rfind("events.", 0) == 0 ||
        apiLower.rfind("eventsubscription.", 0) == 0 ||
        apiLower == "webrequest.resolveauthrequired") {
        return true;
    }

    const size_t dot = apiLower.find('.');
    const std::string ns = (dot == std::string::npos) ? apiLower : apiLower.substr(0, dot);
    const bool isImplicitRuntimeOrAction =
        (ns == "runtime" || ns == "action" || ns == "browseraction" || ns == "pageaction");
    const bool isImplicitStorageOrTabs =
        (ns == "storage" || ns == "tabs" || ns == "activetab");

    const auto requiredAny = RequiredPermissionsForApi(apiLower);

    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_policies.find(normId);
    if (it == m_policies.end() || !it->second.configured) {
        if (isImplicitRuntimeOrAction || requiredAny.empty()) {
            return true;
        }
        // Fail closed for sensitive APIs until the host pushes an explicit policy.
        if (apiLower.rfind("proxy.", 0) == 0 ||
            apiLower.rfind("webrequest.", 0) == 0 ||
            apiLower.rfind("declarativenetrequest.", 0) == 0 ||
            apiLower.rfind("cookies.", 0) == 0 ||
            apiLower.rfind("privacy.", 0) == 0 ||
            apiLower.rfind("vpnprovider.", 0) == 0 ||
            apiLower.rfind("debugger.", 0) == 0) {
            outDenialReason = "Extension permission policy not configured for chrome." + apiName;
            return false;
        }
        // Policy not pushed yet for non-sensitive APIs (e.g., standalone unit test): defer to host router.
        return true;
    }

    const auto& blocked = it->second.blockedPermissions;
    const auto& granted = it->second.permissions;

    // Enforce explicit user BLOCK overrides first (including implicit runtime/action/sidepanel/storage/tabs/activeTab).
    if (ns == "runtime" && blocked.find("runtime") != blocked.end()) {
        outDenialReason = "Permission 'runtime' is blocked by user for chrome." + apiName;
        return false;
    }
    if ((ns == "action" || ns == "browseraction" || ns == "pageaction") &&
        blocked.find("action") != blocked.end()) {
        outDenialReason = "Permission 'action' is blocked by user for chrome." + apiName;
        return false;
    }
    if (ns == "sidepanel" &&
        (blocked.find("sidepanel") != blocked.end() || blocked.find("side_panel") != blocked.end())) {
        outDenialReason = "Permission 'sidePanel' is blocked by user for chrome." + apiName;
        return false;
    }
    if (isImplicitStorageOrTabs) {
        if (blocked.find(ns) != blocked.end()) {
            outDenialReason = "Permission '" + ns + "' is blocked by user for chrome." + apiName;
            return false;
        }
        // Option B parity with ExtensionPermissionAdapter.hasApiPermission:
        // storage/tabs/activeTab are implicitly allowed unless explicitly blocked by the user.
        return true;
    }
    if (isImplicitRuntimeOrAction) {
        return true;
    }
    if (requiredAny.empty()) {
        return true;
    }

    for (const auto& req : requiredAny) {
        if (blocked.find(req) != blocked.end()) {
            continue;
        }
        if (granted.find(req) != granted.end()) {
            return true;
        }
    }

    outDenialReason = "Permission '" + requiredAny.front() +
                      "' is required to call chrome." + apiName;
    return false;
}

bool KiwiPermissionGate::MatchesHostPattern(const std::string& pattern,
                                            const std::string& url) {
    if (pattern.empty() || url.empty()) return false;
    if (pattern == "<all_urls>") {
        const std::string low = ToLowerAscii(url);
        return low.rfind("http://", 0) == 0 ||
               low.rfind("https://", 0) == 0 ||
               low.rfind("ws://", 0) == 0 ||
               low.rfind("wss://", 0) == 0 ||
               low.rfind("ftp://", 0) == 0 ||
               low.rfind("file://", 0) == 0;
    }
    if (pattern == "*://*/*") {
        const std::string low = ToLowerAscii(url);
        return low.rfind("http://", 0) == 0 ||
               low.rfind("https://", 0) == 0 ||
               low.rfind("ws://", 0) == 0 ||
               low.rfind("wss://", 0) == 0;
    }

    const size_t pSep = pattern.find("://");
    const size_t uSep = url.find("://");
    if (pSep == std::string::npos || uSep == std::string::npos) return false;

    const std::string pScheme = ToLowerAscii(pattern.substr(0, pSep));
    const std::string uScheme = ToLowerAscii(url.substr(0, uSep));
    if (pScheme == "*") {
        if (uScheme != "http" && uScheme != "https" && uScheme != "ws" && uScheme != "wss") {
            return false;
        }
    } else if (pScheme != uScheme) {
        return false;
    }

    const size_t pRest = pSep + 3;
    const size_t pSlash = pattern.find('/', pRest);
    std::string pHost = ToLowerAscii(
        pSlash == std::string::npos ? pattern.substr(pRest) : pattern.substr(pRest, pSlash - pRest));
    if (!pHost.empty() && pHost.front() != '[') {
        const size_t pColon = pHost.find(':');
        if (pColon != std::string::npos) pHost.resize(pColon);
    }
    const std::string pPath = pSlash == std::string::npos ? "/*" : pattern.substr(pSlash);

    const size_t uRest = uSep + 3;
    if (uScheme == "file") {
        const size_t uSlash = url.find('/', uRest);
        std::string uPath = uSlash == std::string::npos ? "/" : url.substr(uSlash);
        const size_t hashPos = uPath.find('#');
        if (hashPos != std::string::npos) uPath.resize(hashPos);
        return WildcardMatchBounded(pPath, uPath);
    }

    const size_t uPathStart = url.find_first_of("/?#", uRest);
    std::string uAuthority = ToLowerAscii(
        uPathStart == std::string::npos ? url.substr(uRest) : url.substr(uRest, uPathStart - uRest));
    const size_t atPos = uAuthority.rfind('@');
    if (atPos != std::string::npos) {
        uAuthority = uAuthority.substr(atPos + 1);
    }
    std::string uHost;
    if (!uAuthority.empty() && uAuthority.front() == '[') {
        const size_t closeBracket = uAuthority.find(']');
        uHost = closeBracket == std::string::npos ? uAuthority : uAuthority.substr(0, closeBracket + 1);
    } else {
        const size_t colon = uAuthority.find(':');
        uHost = colon == std::string::npos ? uAuthority : uAuthority.substr(0, colon);
    }

    std::string uPath;
    if (uPathStart == std::string::npos || url[uPathStart] != '/') {
        uPath = "/";
        if (uPathStart != std::string::npos && url[uPathStart] == '?') {
            const size_t hashPos = url.find('#', uPathStart);
            uPath += (hashPos == std::string::npos)
                         ? url.substr(uPathStart)
                         : url.substr(uPathStart, hashPos - uPathStart);
        }
    } else {
        const size_t hashPos = url.find('#', uPathStart);
        uPath = (hashPos == std::string::npos)
                    ? url.substr(uPathStart)
                    : url.substr(uPathStart, hashPos - uPathStart);
    }

    bool hostOk = false;
    if (pHost == "*") {
        hostOk = !uHost.empty();
    } else if (pHost.size() > 2 && pHost[0] == '*' && pHost[1] == '.') {
        const std::string suffix = pHost.substr(2);
        hostOk = (uHost == suffix) ||
                 (uHost.size() > suffix.size() + 1 &&
                  uHost.compare(uHost.size() - suffix.size(), suffix.size(), suffix) == 0 &&
                  uHost[uHost.size() - suffix.size() - 1] == '.');
    } else {
        hostOk = (uHost == pHost);
    }
    if (!hostOk) return false;

    return WildcardMatchBounded(pPath, uPath);
}

bool KiwiPermissionGate::HasHostPermission(const std::string& extensionId,
                                           const std::string& url) const {
    const std::string normId = NormalizeId(extensionId);
    const std::string lowerUrl = ToLowerAscii(url);
    const bool isFileUrl = lowerUrl.rfind("file://", 0) == 0;

    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_policies.find(normId);
    if (it == m_policies.end() || !it->second.configured) return false;
    if (isFileUrl && !it->second.allowedFileSchemeAccess) return false;

    for (const auto& blockedPat : it->second.blockedHostPatterns) {
        if (MatchesHostPattern(blockedPat, url)) return false;
    }

    for (const auto& pat : it->second.hostPatterns) {
        if (MatchesHostPattern(pat, url)) return true;
    }
    for (const auto& perm : it->second.permissions) {
        if (perm == "<all_urls>" || perm.find("://") != std::string::npos) {
            if (MatchesHostPattern(perm, url)) return true;
        }
    }
    return false;
}

bool KiwiPermissionGate::GetManifestJson(const std::string& extensionId,
                                         std::string& outManifestJson) const {
    outManifestJson.clear();
    const std::string normId = NormalizeId(extensionId);
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_policies.find(normId);
    if (it == m_policies.end() || it->second.manifestJson.empty()) return false;
    outManifestJson = it->second.manifestJson;
    return true;
}

bool KiwiPermissionGate::TryGetI18nMessage(const std::string& extensionId,
                                           const std::string& messageName,
                                           const std::vector<std::string>& substitutions,
                                           std::string& outMessage) const {
    outMessage.clear();
    if (messageName == "@@extension_id") {
        outMessage = extensionId;
        return true;
    }
    if (messageName == "@@ui_locale") {
        outMessage = "en";
        return true;
    }
    if (messageName == "@@bidi_dir") {
        outMessage = "ltr";
        return true;
    }

    const std::string normId = NormalizeId(extensionId);
    std::string raw;
    {
        std::lock_guard<std::mutex> lock(m_mutex);
        auto it = m_policies.find(normId);
        if (it == m_policies.end() || !it->second.hasMessagesTable) {
            return false;
        }
        auto exIt = it->second.exactMessages.find(messageName);
        if (exIt != it->second.exactMessages.end()) {
            raw = exIt->second;
        } else {
            auto lowIt = it->second.lowerMessages.find(ToLowerAscii(messageName));
            if (lowIt != it->second.lowerMessages.end()) {
                raw = lowIt->second;
            } else {
                // Configured table does not contain key: Chrome spec returns "".
                outMessage.clear();
                return true;
            }
        }
    }

    // Apply Chrome $1..$9 positional substitutions & $$ escaping.
    outMessage.reserve(raw.size() + 32);
    for (size_t i = 0; i < raw.size(); ++i) {
        if (raw[i] == '$' && i + 1 < raw.size()) {
            char next = raw[i + 1];
            if (next == '$') {
                outMessage.push_back('$');
                ++i;
                continue;
            }
            if (next >= '1' && next <= '9') {
                size_t idx = static_cast<size_t>(next - '1');
                if (idx < substitutions.size()) {
                    outMessage.append(substitutions[idx]);
                }
                ++i;
                continue;
            }
        }
        outMessage.push_back(raw[i]);
    }
    return true;
}

} // namespace orion::v8runtime
