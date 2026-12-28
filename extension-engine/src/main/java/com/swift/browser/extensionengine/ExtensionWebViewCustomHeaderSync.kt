package com.swift.browser.extensionengine

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import androidx.webkit.CustomHeader
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import java.util.concurrent.ConcurrentHashMap

data class DesiredWebViewCustomHeader(
    val name: String,
    val value: String,
    val originRules: Set<String>
)

/**
 * Synchronizes static / origin-scoped Chrome DNR `modifyHeaders` (`requestHeaders` `set`/`append`)
 * rules to Android System WebView's Chromium network layer via `androidx.webkit.Profile.addCustomHeader`.
 *
 * Scope & honest limitations on stock Android `WebView` (`androidx.webkit:webkit:1.17.0`):
 * - Static origin-scoped `requestHeaders` (`set` and `append`) are pushed to Chromium so navigations,
 *   subresources, fetch/XHR, and WebView service workers receive them natively without OkHttp proxying.
 * - Rules requiring per-request/response conditions not representable via `CustomHeader`
 *   (`remove`, `responseHeaders`, `regexFilter`, `requestMethods`, `resourceTypes`, `initiatorDomains`,
 *   `excludedDomains`, `domainType`, or path-restricted `urlFilter`) remain outside `CustomHeader` sync
 *   to avoid over-injecting headers onto unintended paths or request types.
 */
class ExtensionWebViewCustomHeaderSync(
    private val isCustomHeadersSupported: () -> Boolean = { defaultFeatureSupportCheck() },
    private val runOnUiThread: (() -> Unit) -> Unit = { block -> dispatchOnUiThread(block) },
    private val listProfileNames: () -> List<String> = { defaultListProfileNames() },
    private val applyProfileHeaders: (
        profileName: String,
        headers: List<DesiredWebViewCustomHeader>,
        previousHeaderNames: Set<String>
    ) -> Set<String> = { profileName, headers, previousHeaderNames ->
        defaultApplyProfileHeaders(profileName, headers, previousHeaderNames)
    }
) {
    private val syncedHeaderNamesByProfile = ConcurrentHashMap<String, Set<String>>()
    private val syncLock = Any()

    fun syncSnapshots(
        snapshots: List<DnrRuleSnapshot>,
        registry: ExtensionRegistry,
        permissionAdapter: ExtensionPermissionAdapter
    ) {
        if (!isCustomHeadersSupported()) return
        val snapshotCopy = snapshots.toList()
        val normalHeaders = computeDesiredHeaders(snapshotCopy, registry, permissionAdapter, isPrivate = false)
        val privateHeaders = computeDesiredHeaders(snapshotCopy, registry, permissionAdapter, isPrivate = true)

        runOnUiThread {
            if (!isCustomHeadersSupported()) return@runOnUiThread
            val profiles = listProfileNames()
                .ifEmpty { listOf(DEFAULT_PROFILE_NAME) }
                .distinct()
            for (profileName in profiles) {
                val desired = if (isPrivateProfileName(profileName)) privateHeaders else normalHeaders
                syncSingleProfileAlreadyOnUiThread(profileName, desired)
            }
        }
    }

    fun syncProfile(
        profileName: String,
        snapshots: List<DnrRuleSnapshot>,
        registry: ExtensionRegistry,
        permissionAdapter: ExtensionPermissionAdapter
    ) {
        if (profileName.isBlank() || !isCustomHeadersSupported()) return
        val isPrivate = isPrivateProfileName(profileName)
        val desired = computeDesiredHeaders(snapshots.toList(), registry, permissionAdapter, isPrivate)

        runOnUiThread {
            if (!isCustomHeadersSupported()) return@runOnUiThread
            syncSingleProfileAlreadyOnUiThread(profileName, desired)
        }
    }

    fun resetTrackingForTests() {
        syncedHeaderNamesByProfile.clear()
    }

    private fun syncSingleProfileAlreadyOnUiThread(
        profileName: String,
        desired: List<DesiredWebViewCustomHeader>
    ) {
        synchronized(syncLock) {
            val prevNames = syncedHeaderNamesByProfile[profileName].orEmpty()
            val activeNames = runCatching {
                applyProfileHeaders(profileName, desired, prevNames)
            }.getOrElse { prevNames }
            if (activeNames.isEmpty()) {
                syncedHeaderNamesByProfile.remove(profileName)
            } else {
                syncedHeaderNamesByProfile[profileName] = activeNames
            }
        }
    }

    /**
     * Pure planner converting eligible DNR `modifyHeaders` request rules into origin-scoped
     * WebView `CustomHeader` descriptors while strictly honoring extension enablement,
     * incognito/private allowance, host permissions, and DNR rule precedence.
     */
    fun computeDesiredHeaders(
        snapshots: List<DnrRuleSnapshot>,
        registry: ExtensionRegistry,
        permissionAdapter: ExtensionPermissionAdapter,
        isPrivate: Boolean
    ): List<DesiredWebViewCustomHeader> {
        data class Candidate(
            val headerNameLower: String,
            val headerNameOriginal: String,
            val operation: String,
            val value: String,
            val originRules: Set<String>,
            val priority: Int,
            val installedTimestamp: Long
        )

        val candidates = ArrayList<Candidate>()
        for (snapshot in snapshots) {
            val extId = snapshot.extensionId
            if (!registry.isExtensionEnabled(extId)) continue
            if (isPrivate && !permissionAdapter.isAllowedInPrivate(extId)) continue

            val hasFullDnr = permissionAdapter.hasApiPermission(extId, "declarativeNetRequest", isPrivate)
            val hasHostDnr = permissionAdapter.hasApiPermission(extId, "declarativeNetRequestWithHostAccess", isPrivate)
            if (!hasFullDnr && !hasHostDnr) continue

            val installedTs = registry.getRegisteredInfo(extId)?.installedTimestamp ?: Long.MIN_VALUE

            for (compiled in snapshot.compiledRules) {
                val rule = compiled.rule
                if (!rule.action.type.equals("modifyHeaders", ignoreCase = true)) continue
                if (rule.action.requestHeaders.isEmpty()) continue
                if (!isConditionExpressibleAsCustomHeader(rule.condition)) continue

                val rawOrigins = extractOriginRulesFromCondition(rule.condition)
                if (rawOrigins.isEmpty()) continue

                val permittedOrigins = filterOriginsByHostPermission(
                    rawOrigins = rawOrigins,
                    extensionId = extId,
                    isPrivate = isPrivate,
                    permissionAdapter = permissionAdapter
                )
                if (permittedOrigins.isEmpty()) continue

                for (hdr in rule.action.requestHeaders) {
                    val op = hdr.operation.lowercase().trim()
                    if (op != "set" && op != "append") continue
                    val headerName = hdr.header.trim()
                    val headerValue = hdr.value ?: continue
                    if (!isValidCustomHeaderPair(headerName, headerValue)) continue

                    candidates.add(
                        Candidate(
                            headerNameLower = headerName.lowercase(),
                            headerNameOriginal = headerName,
                            operation = op,
                            value = headerValue,
                            originRules = permittedOrigins,
                            priority = rule.priority,
                            installedTimestamp = installedTs
                        )
                    )
                }
            }
        }

        if (candidates.isEmpty()) return emptyList()

        // Evaluate highest precedence first (DNR priority descending, then newest installed extension).
        val sorted = candidates.sortedWith(
            compareByDescending<Candidate> { it.priority }
                .thenByDescending { it.installedTimestamp }
        )

        val resolvedPerHeaderAndOrigin = LinkedHashMap<Pair<String, String>, Pair<String, MutableList<Pair<String, String>>>>()
        val wildcardSetCovered = HashSet<String>()

        for (c in sorted) {
            if (wildcardSetCovered.contains(c.headerNameLower)) continue
            for (origin in c.originRules) {
                if (origin == "*" && c.operation == "set") {
                    wildcardSetCovered.add(c.headerNameLower)
                }
                val key = c.headerNameLower to origin
                val existing = resolvedPerHeaderAndOrigin[key]
                if (existing == null) {
                    resolvedPerHeaderAndOrigin[key] = c.headerNameOriginal to mutableListOf(c.operation to c.value)
                } else if (existing.second.firstOrNull()?.first == "set") {
                    // Already superseded by a higher-priority `set` on this origin.
                    continue
                } else if (c.operation == "append") {
                    existing.second.add(c.operation to c.value)
                }
            }
        }

        // Collapse origins sharing identical `(headerName, mergedValue)` so each WebView
        // `CustomHeader` registration is minimal and non-redundant.
        val groupedByNameAndValue = LinkedHashMap<Pair<String, String>, Pair<String, LinkedHashSet<String>>>()
        for ((key, entry) in resolvedPerHeaderAndOrigin) {
            val (_, origin) = key
            val displayName = entry.first
            val ops = entry.second
            val finalValue = if (ops.size == 1) {
                ops[0].second
            } else {
                ops.asReversed().joinToString(", ") { it.second }
            }
            val groupKey = key.first to finalValue
            val bucket = groupedByNameAndValue.getOrPut(groupKey) { displayName to linkedSetOf() }
            bucket.second.add(origin)
        }

        return groupedByNameAndValue.entries
            .take(MAX_SYNCED_CUSTOM_HEADER_ENTRIES)
            .map { (groupKey, bucket) ->
                DesiredWebViewCustomHeader(
                    name = bucket.first,
                    value = groupKey.second,
                    originRules = bucket.second
                )
            }
    }

    private fun isConditionExpressibleAsCustomHeader(cond: DnrCondition): Boolean {
        if (cond.regexFilter != null) return false
        if (cond.resourceTypes.isNotEmpty() || cond.excludedResourceTypes.isNotEmpty()) return false
        if (cond.requestMethods.isNotEmpty() || cond.excludedRequestMethods.isNotEmpty()) return false
        if (cond.excludedDomains.isNotEmpty() || cond.excludedRequestDomains.isNotEmpty()) return false
        if (cond.initiatorDomains.isNotEmpty() || cond.excludedInitiatorDomains.isNotEmpty()) return false
        if (cond.domains.isNotEmpty() && cond.domains != cond.requestDomains) return false
        if (cond.domainType != null) return false
        return true
    }

    private fun extractOriginRulesFromCondition(cond: DnrCondition): Set<String> {
        val rawFilter = cond.urlFilter?.trim().orEmpty()
        if (rawFilter.isNotEmpty() && rawFilter != "*") {
            if (cond.requestDomains.isNotEmpty()) return emptySet()
            return originRulesFromOriginUrlFilter(rawFilter)
        }
        if (cond.requestDomains.isEmpty()) {
            return setOf("*")
        }
        val out = linkedSetOf<String>()
        for (domain in cond.requestDomains) {
            addDomainOriginVariants(domain, scheme = null, out = out)
        }
        return out
    }

    private fun originRulesFromOriginUrlFilter(rawFilter: String): Set<String> {
        // Pure domain anchor: `||example.com`, `||example.com^`, `||example.com^*`, `||example.com/*`
        if (rawFilter.startsWith("||")) {
            var body = rawFilter.removePrefix("||")
            if (body.endsWith("*")) body = body.dropLast(1)
            if (body.endsWith("/")) body = body.dropLast(1)
            if (body.endsWith("^")) body = body.dropLast(1)
            if (body.isEmpty() || body.contains('/') || body.contains('^') ||
                body.contains('*') || body.contains('?') || body.contains('|')
            ) {
                return emptySet()
            }
            val out = linkedSetOf<String>()
            addDomainOriginVariants(body, scheme = null, out = out)
            return out
        }

        // Exact origin prefix: `|https://api.example.com/*`, `*://api.example.com/*`, `https://api.example.com`
        var candidate = rawFilter
        if (candidate.startsWith("|") && !candidate.startsWith("||")) {
            candidate = candidate.removePrefix("|")
        }
        if (candidate.endsWith("|")) {
            candidate = candidate.dropLast(1)
        }
        val schemeSep = candidate.indexOf("://")
        if (schemeSep <= 0) return emptySet()
        val scheme = candidate.substring(0, schemeSep).lowercase()
        if (scheme != "http" && scheme != "https" && scheme != "*") return emptySet()

        val afterScheme = candidate.substring(schemeSep + 3)
        val slashIdx = afterScheme.indexOf('/')
        val authority = if (slashIdx >= 0) afterScheme.substring(0, slashIdx) else afterScheme
        val pathPart = if (slashIdx >= 0) afterScheme.substring(slashIdx) else ""
        if (pathPart.isNotEmpty() && pathPart != "/" && pathPart != "/*") return emptySet()

        val cleanAuth = authority.removeSuffix("^")
        if (cleanAuth.isEmpty() || cleanAuth.contains('?') || cleanAuth.contains('|')) return emptySet()
        if (cleanAuth == "*") return setOf("*")

        val host = cleanAuth.substringBefore(':')
        val port = cleanAuth.substringAfter(':', "")
        if (host.contains('*') && !host.startsWith("*.")) return emptySet()
        if (port.isNotEmpty() && (port == "*" || port.toIntOrNull() == null)) return emptySet()

        val schemes = if (scheme == "*") listOf("https", "http") else listOf(scheme)
        val out = linkedSetOf<String>()
        for (s in schemes) {
            if (port.isNotEmpty()) {
                out.add("$s://${host.lowercase()}:$port")
            } else if (host.startsWith("*.")) {
                out.add("$s://${host.lowercase()}")
            } else {
                addDomainOriginVariants(host, scheme = s, out = out)
            }
        }
        return out
    }

    private fun addDomainOriginVariants(rawDomain: String, scheme: String?, out: MutableSet<String>) {
        val clean = rawDomain.lowercase().trim().removePrefix(".").removePrefix("*.")
        if (clean.isEmpty() || !HOST_REGEX.matches(clean)) return
        val schemes = if (scheme != null) listOf(scheme) else listOf("https", "http")
        for (s in schemes) {
            out.add("$s://$clean")
            if (clean.contains('.')) {
                out.add("$s://*.$clean")
            }
        }
    }

    private fun filterOriginsByHostPermission(
        rawOrigins: Set<String>,
        extensionId: String,
        isPrivate: Boolean,
        permissionAdapter: ExtensionPermissionAdapter
    ): Set<String> {
        val allowed = linkedSetOf<String>()
        for (origin in rawOrigins) {
            if (origin == "*") {
                if (permissionAdapter.hasHostPermission(extensionId, "https://example.com/", isPrivate) &&
                    permissionAdapter.hasHostPermission(extensionId, "http://example.com/", isPrivate)
                ) {
                    allowed.add("*")
                }
                continue
            }
            val probeUrl = origin.replace("://*.", "://sub.") + "/"
            if (permissionAdapter.hasHostPermission(extensionId, probeUrl, isPrivate)) {
                allowed.add(origin)
            }
        }
        return allowed
    }

    private fun isValidCustomHeaderPair(name: String, value: String): Boolean {
        if (name.isEmpty() || !VALID_HEADER_NAME_REGEX.matches(name)) return false
        if (value.contains('\r') || value.contains('\n') || value.contains('\u0000')) return false
        return true
    }

    companion object {
        const val DEFAULT_PROFILE_NAME = Profile.DEFAULT_PROFILE_NAME
        private const val PRIVATE_PROFILE_PREFIX = "private_profile_"
        private const val MAX_SYNCED_CUSTOM_HEADER_ENTRIES = 64
        private val VALID_HEADER_NAME_REGEX = Regex("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$")
        private val HOST_REGEX = Regex("^[a-z0-9.-]+(:[0-9]{1,5})?$")

        internal fun isPrivateProfileName(profileName: String): Boolean =
            profileName.startsWith(PRIVATE_PROFILE_PREFIX)

        private fun defaultFeatureSupportCheck(): Boolean = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
                WebViewFeature.isFeatureSupported(WebViewFeature.CUSTOM_REQUEST_HEADERS)
        }.getOrDefault(false)

        private fun dispatchOnUiThread(block: () -> Unit) {
            val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
            if (mainLooper == null || runCatching { Looper.myLooper() }.getOrNull() == mainLooper) {
                block()
            } else {
                Handler(mainLooper).post(block)
            }
        }

        @SuppressLint("RequiresFeature")
        private fun defaultListProfileNames(): List<String> = runCatching {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                return emptyList()
            }
            val names = ProfileStore.getInstance().allProfileNames
            if (names.contains(Profile.DEFAULT_PROFILE_NAME)) names
            else listOf(Profile.DEFAULT_PROFILE_NAME) + names
        }.getOrElse { listOf(Profile.DEFAULT_PROFILE_NAME) }

        @SuppressLint("RequiresFeature")
        private fun defaultApplyProfileHeaders(
            profileName: String,
            headers: List<DesiredWebViewCustomHeader>,
            previousHeaderNames: Set<String>
        ): Set<String> {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) ||
                !WebViewFeature.isFeatureSupported(WebViewFeature.CUSTOM_REQUEST_HEADERS)
            ) {
                return emptySet()
            }
            val profileStore = ProfileStore.getInstance()
            val profile = if (profileName == Profile.DEFAULT_PROFILE_NAME) {
                profileStore.getOrCreateProfile(Profile.DEFAULT_PROFILE_NAME)
            } else {
                profileStore.getProfile(profileName) ?: return emptySet()
            }

            val toClear = LinkedHashSet<String>(previousHeaderNames.size + headers.size)
            toClear.addAll(previousHeaderNames)
            headers.forEach { toClear.add(it.name) }
            for (headerName in toClear) {
                runCatching { profile.clearCustomHeader(headerName) }
            }

            val appliedNames = linkedSetOf<String>()
            for (desired in headers) {
                if (desired.originRules.isEmpty()) continue
                val added = runCatching {
                    profile.addCustomHeader(CustomHeader(desired.name, desired.value, desired.originRules))
                    true
                }.getOrDefault(false)
                if (added) {
                    appliedNames.add(desired.name)
                }
            }
            return appliedNames
        }
    }
}
