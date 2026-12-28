#include "kiwi_dnr_matcher.h"

#include <algorithm>
#include <cctype>
#include <regex>

namespace swift::extension {

namespace {

constexpr size_t kMaxRulesPerExtension = 100000;
constexpr size_t kMaxFilterBytes = 2048;
constexpr size_t kMaxUrlBytes = 16384;
constexpr size_t kMaxMatchSteps = 65536;
constexpr size_t kMaxCachedRegexEntries = 256;

std::mutex& RegexCacheMutex() {
    static std::mutex* m = new std::mutex();
    return *m;
}

std::unordered_map<std::string, std::shared_ptr<const std::regex>>& RegexCacheMap() {
    static auto* cache = new std::unordered_map<std::string, std::shared_ptr<const std::regex>>();
    return *cache;
}

std::shared_ptr<const std::regex> GetOrCompileCachedRegex(const std::string& pattern, bool caseSensitive) {
    if (pattern.empty() || pattern.size() > 1024) return nullptr;
    const std::string key = std::string(caseSensitive ? "1:" : "0:") + pattern;
    {
        std::lock_guard<std::mutex> lock(RegexCacheMutex());
        auto& cache = RegexCacheMap();
        auto it = cache.find(key);
        if (it != cache.end()) return it->second;
    }
    try {
        auto flags = std::regex::ECMAScript;
        if (!caseSensitive) flags |= std::regex::icase;
        auto compiled = std::make_shared<const std::regex>(pattern, flags);
        std::lock_guard<std::mutex> lock(RegexCacheMutex());
        auto& cache = RegexCacheMap();
        if (cache.size() >= kMaxCachedRegexEntries) cache.clear();
        cache[key] = compiled;
        return compiled;
    } catch (...) {
        return nullptr;
    }
}

std::string ToLowerAscii(std::string s) {
    for (char& ch : s) ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
    return s;
}

std::string ExtractHost(const std::string& url) {
    size_t pos = url.find("://");
    size_t start = (pos == std::string::npos) ? 0 : (pos + 3);
    size_t end = url.find_first_of("/:?#", start);
    std::string host = (end == std::string::npos) ? url.substr(start) : url.substr(start, end - start);
    size_t at = host.rfind('@');
    if (at != std::string::npos) host = host.substr(at + 1);
    return ToLowerAscii(host);
}

bool HostMatchesAny(const std::string& host, const std::vector<std::string>& domains) {
    if (host.empty()) return false;
    for (const auto& rawDomain : domains) {
        const std::string d = ToLowerAscii(rawDomain);
        if (d.empty()) continue;
        if (host == d) return true;
        if (host.size() > d.size() + 1 &&
            host.compare(host.size() - d.size(), d.size(), d) == 0 &&
            host[host.size() - d.size() - 1] == '.') {
            return true;
        }
    }
    return false;
}

bool IsSeparatorChar(unsigned char c) {
    return !(std::isalnum(c) || c == '_' || c == '-' || c == '.' || c == '%');
}

// Iterative, linear-time two-pointer wildcard + '^' separator matcher.
// When requireFullEnd is true, the pattern must consume through strEnd (right anchor `|`).
// Bounded by kMaxMatchSteps so malicious filters can never cause ReDoS or stack overflow.
bool MatchFilterIterative(const char* pat, const char* patEnd,
                          const char* str, const char* strEnd,
                          bool requireFullEnd) {
    const char* p = pat;
    const char* s = str;
    const char* starP = nullptr;
    const char* starS = nullptr;
    size_t steps = 0;

    while (steps++ < kMaxMatchSteps) {
        if (p == patEnd) {
            if (!requireFullEnd || s == strEnd) return true;
            if (starP != nullptr && starS < strEnd) {
                ++starS;
                p = starP;
                s = starS;
                continue;
            }
            return false;
        }

        if (*p == '*') {
            while (p < patEnd && *p == '*') ++p;
            if (p == patEnd) return true;
            starP = p;
            starS = s;
            continue;
        }

        if (*p == '^') {
            if (s == strEnd) {
                ++p;
                continue;
            }
            if (IsSeparatorChar(static_cast<unsigned char>(*s))) {
                ++s;
                ++p;
                continue;
            }
        } else if (s < strEnd && *p == *s) {
            ++p;
            ++s;
            continue;
        }

        if (starP != nullptr && starS < strEnd) {
            ++starS;
            p = starP;
            s = starS;
            continue;
        }
        return false;
    }
    return false;
}

int ActionRank(KiwiDnrAction action) {
    switch (action) {
        case KiwiDnrAction::ALLOW_ALL_REQUESTS: return 5;
        case KiwiDnrAction::ALLOW:              return 4;
        case KiwiDnrAction::BLOCK:              return 3;
        case KiwiDnrAction::REDIRECT:           return 2;
        case KiwiDnrAction::UPGRADE_SCHEME:     return 1;
        case KiwiDnrAction::MODIFY_HEADERS:     return 0;
        case KiwiDnrAction::NONE:               return -1;
    }
    return -1;
}

} // namespace

KiwiDnrMatcher& KiwiDnrMatcher::GetInstance() {
    static KiwiDnrMatcher* instance = new KiwiDnrMatcher();
    return *instance;
}

void KiwiDnrMatcher::SetExtensionRules(const std::string& extensionId,
                                       std::vector<KiwiDnrRule> rules) {
    if (extensionId.empty()) return;
    if (rules.size() > kMaxRulesPerExtension) {
        rules.resize(kMaxRulesPerExtension);
    }
    for (auto& rule : rules) {
        if (!rule.regexFilter.empty() && !rule.compiledRegex) {
            rule.compiledRegex = GetOrCompileCachedRegex(rule.regexFilter, rule.caseSensitive);
        }
    }
    std::lock_guard<std::mutex> lock(m_mutex);
    if (rules.empty()) {
        m_rulesByExtension.erase(extensionId);
    } else {
        m_rulesByExtension[extensionId] = std::move(rules);
    }
}

void KiwiDnrMatcher::ClearExtensionRules(const std::string& extensionId) {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_rulesByExtension.erase(extensionId);
}

void KiwiDnrMatcher::ClearAll() {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_rulesByExtension.clear();
}

bool KiwiDnrMatcher::MatchesUrlFilter(const std::string& rawFilter,
                                      const std::string& rawUrl,
                                      bool caseSensitive) {
    if (rawFilter.empty() || rawFilter == "*") return true;
    if (rawFilter.size() > kMaxFilterBytes || rawUrl.size() > kMaxUrlBytes) return false;

    std::string filter = caseSensitive ? rawFilter : ToLowerAscii(rawFilter);
    std::string url = caseSensitive ? rawUrl : ToLowerAscii(rawUrl);

    bool anchorDomain = false;
    bool anchorLeft = false;
    bool anchorRight = false;

    if (filter.size() >= 2 && filter[0] == '|' && filter[1] == '|') {
        anchorDomain = true;
        filter.erase(0, 2);
    } else if (!filter.empty() && filter[0] == '|') {
        anchorLeft = true;
        filter.erase(0, 1);
    }

    if (!filter.empty() && filter.back() == '|') {
        anchorRight = true;
        filter.pop_back();
    }

    const char* pat = filter.data();
    const char* patEnd = pat + filter.size();
    const char* uBeg = url.data();
    const char* uEnd = uBeg + url.size();

    auto matchAt = [&](const char* startPos) -> bool {
        return MatchFilterIterative(pat, patEnd, startPos, uEnd, anchorRight);
    };

    if (anchorLeft) {
        return matchAt(uBeg);
    }

    if (anchorDomain) {
        const size_t schemePos = url.find("://");
        if (schemePos == std::string::npos) return false;
        const size_t hostStart = schemePos + 3;
        const size_t hostEnd = std::min(url.find_first_of("/:?#", hostStart),
                                        static_cast<size_t>(uEnd - uBeg));
        for (size_t pos = hostStart; pos < hostEnd; ++pos) {
            if (pos == hostStart || url[pos - 1] == '.') {
                if (matchAt(uBeg + pos)) return true;
            }
        }
        return false;
    }

    for (const char* pos = uBeg; pos <= uEnd; ++pos) {
        if (matchAt(pos)) return true;
    }
    return false;
}

bool KiwiDnrMatcher::IsRegexSupported(const std::string& pattern, bool caseSensitive) {
    return GetOrCompileCachedRegex(pattern, caseSensitive) != nullptr;
}

bool KiwiDnrMatcher::MatchesRegex(const std::string& pattern,
                                  const std::string& url,
                                  bool caseSensitive) {
    if (url.empty() || url.size() > kMaxUrlBytes) return false;
    auto compiled = GetOrCompileCachedRegex(pattern, caseSensitive);
    if (!compiled) return false;
    try {
        return std::regex_search(url, *compiled);
    } catch (...) {
        return false;
    }
}

KiwiDnrMatchResult KiwiDnrMatcher::EvaluateRequest(const std::string& url,
                                                   const std::string& initiatorHost,
                                                   const std::string& resourceType) const {
    KiwiDnrMatchResult best;
    if (url.empty() || url.size() > kMaxUrlBytes) return best;

    const std::string normInitHost = ToLowerAscii(initiatorHost);
    const std::string normReqHost = ExtractHost(url);
    const std::string targetDomainHost = normReqHost.empty() ? normInitHost : normReqHost;
    const std::string normType = ToLowerAscii(resourceType);

    std::lock_guard<std::mutex> lock(m_mutex);
    for (const auto& kv : m_rulesByExtension) {
        for (const auto& rule : kv.second) {
            if (!rule.resourceTypes.empty() && !normType.empty()) {
                bool typeOk = false;
                for (const auto& rt : rule.resourceTypes) {
                    if (ToLowerAscii(rt) == normType) {
                        typeOk = true;
                        break;
                    }
                }
                if (!typeOk) continue;
            }
            if (!rule.excludedResourceTypes.empty() && !normType.empty()) {
                bool excluded = false;
                for (const auto& rt : rule.excludedResourceTypes) {
                    if (ToLowerAscii(rt) == normType) {
                        excluded = true;
                        break;
                    }
                }
                if (excluded) continue;
            }
            if (!rule.domainType.empty() && !normReqHost.empty() && !normInitHost.empty()) {
                const bool isFirstParty = (normReqHost == normInitHost) ||
                    HostMatchesAny(normReqHost, {normInitHost}) ||
                    HostMatchesAny(normInitHost, {normReqHost});
                const std::string dt = ToLowerAscii(rule.domainType);
                if (dt == "firstparty" && !isFirstParty) continue;
                if (dt == "thirdparty" && isFirstParty) continue;
            }
            if (!rule.requestDomains.empty() &&
                !HostMatchesAny(targetDomainHost, rule.requestDomains)) {
                continue;
            }
            if (!rule.excludedRequestDomains.empty() &&
                HostMatchesAny(targetDomainHost, rule.excludedRequestDomains)) {
                continue;
            }
            if (!rule.initiatorDomains.empty() &&
                !HostMatchesAny(normInitHost, rule.initiatorDomains)) {
                continue;
            }
            if (!rule.excludedInitiatorDomains.empty() &&
                HostMatchesAny(normInitHost, rule.excludedInitiatorDomains)) {
                continue;
            }
            if (!rule.regexFilter.empty()) {
                auto compiled = rule.compiledRegex
                    ? rule.compiledRegex
                    : GetOrCompileCachedRegex(rule.regexFilter, rule.caseSensitive);
                if (!compiled) continue;
                try {
                    if (!std::regex_search(url, *compiled)) continue;
                } catch (...) {
                    continue;
                }
            } else if (!MatchesUrlFilter(rule.urlFilter, url, rule.caseSensitive)) {
                continue;
            }

            if (!best.matched ||
                rule.priority > best.priority ||
                (rule.priority == best.priority && ActionRank(rule.action) > ActionRank(best.action))) {
                best.matched = true;
                best.ruleId = rule.id;
                best.priority = rule.priority;
                best.extensionId = rule.extensionId;
                best.action = rule.action;
                best.redirectUrl = rule.redirectUrl;
            }
        }
    }
    return best;
}

size_t KiwiDnrMatcher::TotalRuleCount() const {
    std::lock_guard<std::mutex> lock(m_mutex);
    size_t count = 0;
    for (const auto& kv : m_rulesByExtension) count += kv.second.size();
    return count;
}

} // namespace swift::extension
