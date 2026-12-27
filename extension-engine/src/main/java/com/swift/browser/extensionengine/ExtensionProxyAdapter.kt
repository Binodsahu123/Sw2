package com.swift.browser.extensionengine

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.util.Log
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.swift.browser.extensionengine.nativecore.NativeExtensionCoreBridge
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class ExtensionProxyEndpoint(
    val scheme: String, // "http", "https", "socks4", "socks5"
    val host: String,
    val port: Int,
    val matchScheme: String = ProxyConfig.MATCH_ALL_SCHEMES,
    val username: String? = null,
    val password: String? = null
) {
    fun toProxyControllerUrl(): String = when (scheme.lowercase()) {
        "https" -> "https://$host:$port"
        "socks4", "socks5", "socks" -> "socks://$host:$port"
        else -> "http://$host:$port"
    }
}

data class ProxyChallengeInfo(
    val host: String,
    val port: Int,
    val isProxy: Boolean,
    val ownerExtensionId: String? = null,
    val fallbackUsername: String? = null,
    val fallbackPassword: String? = null
)

data class ActiveProxySnapshot(
    val active: Boolean,
    val ownerExtensionId: String? = null,
    val mode: String = "system",
    val endpoints: List<ExtensionProxyEndpoint> = emptyList(),
    val bypassRules: List<String> = emptyList()
)

/**
 * Kiwi/Chromium-parity `chrome.proxy` API adapter backed by:
 *  1. AndroidX WebView `ProxyController.setProxyOverride` (multi-hop fallback chains,
 *     scheme-scoped `MATCH_HTTP`/`MATCH_HTTPS`/`MATCH_ALL_SCHEMES`, and bypass rules),
 *  2. Native C++ `KiwiProxyPacEngine` (`libswift_extension_core.so`) + Kotlin JS PAC evaluator
 *     supporting `pacScript.data`, remote `pacScript.url`, dynamic JS variables/concatenations,
 *     multi-hop proxy chains (`HTTPS`, `PROXY`, `SOCKS5`, `SOCKS4`, `DIRECT`), and PAC bypass extraction,
 *  3. Exact proxy host/port/credential challenge resolution for `WebViewClient.onReceivedHttpAuthRequest`
 *     -> `chrome.webRequest.onAuthRequired`, and
 *  4. Live `chrome.proxy.settings.onChange` & `chrome.proxy.onProxyError` event dispatch.
 */
class ExtensionProxyAdapter(
    private val context: Context,
    private val permissionManager: PermissionManager,
    private val registry: ExtensionRegistry,
    private val eventManager: EventManager? = null
) {
    companion object {
        private const val TAG = "ExtensionProxyAdapter"
        private const val PREFS_NAME = "swift_extension_proxy_settings"
        private const val MAX_PAC_DOWNLOAD_BYTES = 1024 * 1024 // 1 MiB safety limit

        private val pacDownloadClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        private val pacFetchExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "SwiftExtensionPacFetch").apply { isDaemon = true }
        }

        private val proxyStateListeners = CopyOnWriteArrayList<(ActiveProxySnapshot) -> Unit>()
        private val managedHttpClients = CopyOnWriteArrayList<java.lang.ref.WeakReference<OkHttpClient>>()

        @Volatile
        var currentProxySnapshot: ActiveProxySnapshot = ActiveProxySnapshot(active = false)
            private set

        fun addProxyStateListener(listener: (ActiveProxySnapshot) -> Unit) {
            proxyStateListeners.addIfAbsent(listener)
        }

        fun removeProxyStateListener(listener: (ActiveProxySnapshot) -> Unit) {
            proxyStateListeners.remove(listener)
        }

        /**
         * Registers an OkHttpClient whose pooled connections should be evicted whenever proxy
         * routing changes so live HTTP/2 or keepalive sockets are not reused across proxy swaps.
         */
        fun registerManagedOkHttpClient(client: OkHttpClient): OkHttpClient {
            managedHttpClients.removeAll { it.get() == null || it.get() === client }
            managedHttpClients.add(java.lang.ref.WeakReference(client))
            return client
        }

        private fun matchesBypassRuleFallback(host: String, rawRule: String): Boolean {
            val rule = rawRule.trim().lowercase()
            if (rule.isEmpty()) return false
            if (rule == "<local>") return !host.contains('.') || host == "localhost" || host == "127.0.0.1"
            if (rule.contains('*') || rule.contains('?')) {
                val regexStr = buildString {
                    append('^')
                    for (ch in rule) {
                        when (ch) {
                            '*' -> append(".*")
                            '?' -> append('.')
                            '.', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\' -> append('\\').append(ch)
                            else -> append(ch)
                        }
                    }
                    append('$')
                }
                return runCatching { Regex(regexStr).matches(host) }.getOrDefault(false)
            }
            if (rule.startsWith(".")) return host.endsWith(rule)
            return host == rule || host.endsWith(".$rule")
        }

        /**
         * Single Kiwi/Chromium-style network-context proxy hook shared by every OkHttp client
         * in `:extension-engine` (Service Worker + Popup/Options/Side Panel/Offscreen fetches).
         */
        fun applyToOkHttpBuilder(builder: OkHttpClient.Builder): OkHttpClient.Builder {
            return builder
                .proxySelector(object : java.net.ProxySelector() {
                    override fun select(uri: java.net.URI?): List<java.net.Proxy> {
                        val snapshot = currentProxySnapshot
                        if (!snapshot.active || snapshot.endpoints.isEmpty() || uri == null) {
                            return listOf(java.net.Proxy.NO_PROXY)
                        }
                        val host = uri.host?.trim()?.lowercase().orEmpty()
                        if (host.isEmpty() || host == "localhost" || host == "127.0.0.1" || host == "::1") {
                            return listOf(java.net.Proxy.NO_PROXY)
                        }
                        if (snapshot.endpoints.any { it.host.equals(host, ignoreCase = true) } ||
                            snapshot.bypassRules.any { rule -> matchesBypassRuleFallback(host, rule) }
                        ) {
                            return listOf(java.net.Proxy.NO_PROXY)
                        }
                        // Java's java.net.Proxy.Type.HTTP cannot speak TLS directly to an HTTPS proxy
                        // port without wrapping the tunnel socket. Prefer any non-HTTPS fallback hop
                        // for OkHttp; otherwise fall back to NO_PROXY rather than stalling TLS handshakes.
                        val matching = snapshot.endpoints.filter {
                            it.matchScheme == ProxyConfig.MATCH_ALL_SCHEMES ||
                                it.matchScheme.equals(uri.scheme, ignoreCase = true)
                        }.ifEmpty { snapshot.endpoints }
                        val ep = matching.firstOrNull { !it.scheme.equals("https", ignoreCase = true) }
                            ?: return listOf(java.net.Proxy.NO_PROXY)
                        val proxyType = when (ep.scheme.lowercase()) {
                            "socks4", "socks5", "socks" -> java.net.Proxy.Type.SOCKS
                            else -> java.net.Proxy.Type.HTTP
                        }
                        return listOf(java.net.Proxy(proxyType, java.net.InetSocketAddress(ep.host, ep.port)))
                    }

                    override fun connectFailed(
                        uri: java.net.URI?,
                        sa: java.net.SocketAddress?,
                        ioe: java.io.IOException?
                    ) {
                        // Surfaced directly to caller's fetch promise
                    }
                })
                .proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) {
                        return@proxyAuthenticator null
                    }
                    val ep = currentProxySnapshot.endpoints
                        .firstOrNull { !it.username.isNullOrBlank() && it.password != null }
                        ?: return@proxyAuthenticator null
                    val credential = okhttp3.Credentials.basic(ep.username!!, ep.password!!)
                    response.request.newBuilder()
                        .header("Proxy-Authorization", credential)
                        .build()
                }
                .cookieJar(object : okhttp3.CookieJar {
                    override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
                        if (cookies.isEmpty()) return
                        val urlStr = url.toString()
                        val cm = runCatching { android.webkit.CookieManager.getInstance() }.getOrNull() ?: return
                        for (c in cookies) {
                            runCatching { cm.setCookie(urlStr, c.toString()) }
                        }
                        runCatching { cm.flush() }
                    }

                    override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> {
                        val cm = runCatching { android.webkit.CookieManager.getInstance() }.getOrNull() ?: return emptyList()
                        val header = runCatching { cm.getCookie(url.toString()) }.getOrNull().orEmpty()
                        if (header.isBlank()) return emptyList()
                        return header.split(";").mapNotNull { part ->
                            val trimmed = part.trim()
                            if (trimmed.isEmpty() || !trimmed.contains("=")) return@mapNotNull null
                            runCatching { okhttp3.Cookie.parse(url, trimmed) }.getOrNull()
                        }
                    }
                })
        }
    }

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val directExecutor = Executor { r -> r.run() }

    @Volatile
    private var activeEndpoints: List<ExtensionProxyEndpoint> = emptyList()

    @Volatile
    private var activeBypassRules: List<String> = emptyList()

    @Volatile
    private var activeOwnerExtensionId: String? = null

    private fun verifyProxyPermission(sender: ExtensionSender) {
        val ext = registry.getExtension(sender.extensionId)
            ?: throw SecurityException("SecurityError: Extension ${sender.extensionId} not found")
        if (!registry.isExtensionEnabled(sender.extensionId)) {
            throw SecurityException("SecurityError: Extension ${sender.extensionId} is disabled")
        }
        if (!permissionManager.hasApiPermission(sender.extensionId, ext.permissions, "proxy")) {
            throw SecurityException("SecurityError: Extension does not have 'proxy' permission")
        }
    }

    fun isProxyOverrideSupported(): Boolean = runCatching {
        WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
    }.getOrDefault(false)

    fun getActiveProxyEndpoints(): List<ExtensionProxyEndpoint> = activeEndpoints

    fun getActiveOwnerExtensionId(): String? = activeOwnerExtensionId ?: prefs.getString("active_owner", null)

    fun shouldBypassProxy(host: String): Boolean {
        val normalized = host.trim().lowercase()
        if (normalized.isEmpty()) return true
        if (normalized == "localhost" || normalized == "127.0.0.1" || normalized == "::1" ||
            normalized.endsWith(".extension.orion.invalid") || normalized.endsWith(".chromiumapp.org")
        ) {
            return true
        }
        for (rule in activeBypassRules) {
            val nativeMatch = NativeExtensionCoreBridge.matchesProxyBypassRule(normalized, rule)
            if (nativeMatch == true) return true
            if (nativeMatch == null && matchesBypassRuleFallback(normalized, rule)) return true
        }
        return false
    }

    /**
     * Resolves an Android WebView `onReceivedHttpAuthRequest(host, realm)` challenge against the
     * active extension proxy configuration. Android WebView does not pass a separate port parameter,
     * so matching against active proxy endpoints supplies the exact port (`443`, `8443`, `8080`, etc.),
     * `isProxy = true`, and any embedded proxy credentials for fallback.
     */
    fun resolveProxyChallenge(rawHost: String, rawPort: Int = 0): ProxyChallengeInfo {
        var parsedHost = rawHost.trim()
        var parsedPort = rawPort
        if (parsedHost.startsWith("[")) {
            val closeBracket = parsedHost.indexOf(']')
            if (closeBracket > 0 && closeBracket + 2 < parsedHost.length && parsedHost[closeBracket + 1] == ':') {
                parsedPort = parsedHost.substring(closeBracket + 2).toIntOrNull() ?: parsedPort
                parsedHost = parsedHost.substring(0, closeBracket + 1)
            }
        } else {
            val colonIdx = parsedHost.lastIndexOf(':')
            if (colonIdx > 0 && colonIdx + 1 < parsedHost.length) {
                val candidatePort = parsedHost.substring(colonIdx + 1).toIntOrNull()
                if (candidatePort != null && candidatePort in 1..65535) {
                    parsedPort = candidatePort
                    parsedHost = parsedHost.substring(0, colonIdx)
                }
            }
        }

        // Hydrate active endpoints from persisted config if process restarted
        if (activeEndpoints.isEmpty() && isProxyActive()) {
            hydrateActiveStateFromPrefs()
        }

        val endpoints = activeEndpoints
        val owner = getActiveOwnerExtensionId()
        val matched = endpoints.firstOrNull { ep ->
            ep.host.equals(parsedHost, ignoreCase = true) &&
                (parsedPort <= 0 || ep.port == parsedPort)
        } ?: endpoints.firstOrNull { ep ->
            parsedHost.isNotEmpty() && ep.host.equals(parsedHost, ignoreCase = true)
        } ?: if (isProxyActive() && endpoints.size == 1 && parsedHost.isEmpty()) endpoints.first() else null

        if (matched != null) {
            return ProxyChallengeInfo(
                host = matched.host,
                port = if (parsedPort > 0) parsedPort else matched.port,
                isProxy = true,
                ownerExtensionId = owner,
                fallbackUsername = matched.username,
                fallbackPassword = matched.password
            )
        }

        val proxyActive = isProxyActive()
        val inferredPort = if (parsedPort > 0) {
            parsedPort
        } else if (proxyActive && endpoints.isNotEmpty()) {
            endpoints.first().port
        } else {
            0
        }
        return ProxyChallengeInfo(
            host = parsedHost,
            port = inferredPort,
            isProxy = proxyActive,
            ownerExtensionId = owner,
            fallbackUsername = if (proxyActive) endpoints.firstOrNull { !it.username.isNullOrBlank() }?.username else null,
            fallbackPassword = if (proxyActive) endpoints.firstOrNull { !it.username.isNullOrBlank() }?.password else null
        )
    }

    fun getSettings(sender: ExtensionSender, details: JSONObject?): JSONObject {
        verifyProxyPermission(sender)
        val raw = prefs.getString("config_${sender.extensionId}", null)
            ?: prefs.getString("active_config", null)
        val valueObj = if (!raw.isNullOrBlank()) {
            runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject().put("mode", "system")
        } else {
            JSONObject().put("mode", "system")
        }
        val activeOwner = prefs.getString("active_owner", null)
        val levelOfControl = when {
            activeOwner == null -> "controllable_by_this_extension"
            activeOwner.equals(sender.extensionId, ignoreCase = true) -> "controlled_by_this_extension"
            else -> "controlled_by_other_extensions"
        }
        return JSONObject().apply {
            put("value", valueObj)
            put("levelOfControl", levelOfControl)
            put("incognitoSpecific", details?.optBoolean("incognito", false) ?: false)
            put("proxyOverrideSupported", isProxyOverrideSupported())
        }
    }

    fun setSettings(sender: ExtensionSender, details: JSONObject): JSONObject {
        verifyProxyPermission(sender)
        val value = details.optJSONObject("value") ?: details
        val mode = value.optString("mode", "system").lowercase()
        prefs.edit()
            .putString("config_${sender.extensionId}", value.toString())
            .putString("active_config", value.toString())
            .putString("active_owner", sender.extensionId)
            .apply()
        activeOwnerExtensionId = sender.extensionId

        val appliedToWebView = applyProxyConfigToWebView(sender.extensionId, mode, value)
        emitSettingsChanged(sender.extensionId, value, "controlled_by_this_extension")
        return JSONObject().apply {
            put("status", "success")
            put("mode", mode)
            put("appliedToWebView", appliedToWebView)
            put("activeProxyCount", activeEndpoints.size)
        }
    }

    fun clearSettings(sender: ExtensionSender, details: JSONObject?): JSONObject {
        verifyProxyPermission(sender)
        clearSettingsIfOwnedBy(sender.extensionId, removeSavedConfig = true)
        return JSONObject().put("status", "success")
    }

    /**
     * Clears any active WebView ProxyController override owned by [extensionId] when that
     * extension is disabled, uninstalled, or explicitly clears its settings.
     */
    fun clearSettingsIfOwnedBy(extensionId: String, removeSavedConfig: Boolean = false) {
        if (removeSavedConfig) {
            prefs.edit().remove("config_$extensionId").apply()
        }
        val activeOwner = prefs.getString("active_owner", null)
        if (activeOwner == extensionId) {
            prefs.edit().remove("active_config").remove("active_owner").apply()
            activeEndpoints = emptyList()
            activeBypassRules = emptyList()
            activeOwnerExtensionId = null
            clearWebViewProxyOverride()
            publishProxySnapshot(ActiveProxySnapshot(active = false, mode = "system"))
            emitSettingsChanged(extensionId, JSONObject().put("mode", "system"), "controllable_by_this_extension")
            Log.i(TAG, "Cleared WebView proxy override previously owned by $extensionId")
        }
    }

    /**
     * Defensive startup check: if a previously active proxy owner is missing or disabled,
     * clear the WebView proxy override so browsing cannot stay stuck offline.
     */
    fun clearStaleProxyOverrideIfOwnerDisabled() {
        val activeOwner = prefs.getString("active_owner", null) ?: return
        val ownerExt = registry.getExtension(activeOwner)
        if (ownerExt == null || !registry.isExtensionEnabled(activeOwner)) {
            prefs.edit().remove("active_config").remove("active_owner").apply()
            activeEndpoints = emptyList()
            activeBypassRules = emptyList()
            activeOwnerExtensionId = null
            clearWebViewProxyOverride()
            publishProxySnapshot(ActiveProxySnapshot(active = false, mode = "system"))
            Log.w(TAG, "Cleared stale WebView proxy override for disabled/missing owner $activeOwner")
        } else {
            hydrateActiveStateFromPrefs()
        }
    }

    fun isProxyActive(): Boolean {
        val raw = prefs.getString("active_config", null) ?: return false
        val mode = runCatching { JSONObject(raw).optString("mode", "") }.getOrDefault("").lowercase()
        return mode == "fixed_servers" || mode == "pac_script"
    }

    private fun hydrateActiveStateFromPrefs() {
        val owner = prefs.getString("active_owner", null) ?: return
        val raw = prefs.getString("active_config", null) ?: return
        val value = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val mode = value.optString("mode", "system").lowercase()
        activeOwnerExtensionId = owner
        when (mode) {
            "fixed_servers" -> {
                val (endpoints, bypass) = extractFixedServerRules(value)
                activeEndpoints = endpoints
                activeBypassRules = bypass
                publishProxySnapshot(
                    ActiveProxySnapshot(
                        active = endpoints.isNotEmpty(),
                        ownerExtensionId = owner,
                        mode = mode,
                        endpoints = endpoints,
                        bypassRules = bypass
                    )
                )
            }
            "pac_script" -> {
                val pacObj = value.optJSONObject("pacScript") ?: return
                val pacData = pacObj.optString("data", "")
                if (pacData.isNotBlank()) {
                    val (endpoints, bypass) = parsePacScript(pacData)
                    activeEndpoints = endpoints
                    activeBypassRules = bypass
                    publishProxySnapshot(
                        ActiveProxySnapshot(
                            active = endpoints.isNotEmpty(),
                            ownerExtensionId = owner,
                            mode = mode,
                            endpoints = endpoints,
                            bypassRules = bypass
                        )
                    )
                }
            }
        }
    }

    /**
     * Parses a VPN PAC script into ALL proxy hops + PAC `DIRECT` bypass rules.
     * Uses native C++ `KiwiProxyPacEngine` when loaded, with a full Kotlin fallback that
     * resolves JS `var/let/const` constants, string concatenations (`"HTTPS " + host + ":" + port`),
     * embedded credentials (`user:pass@host:port`), multi-hop chains, and `shExpMatch`/`dnsDomainIs`
     * bypass patterns.
     */
    internal fun parsePacScript(pacData: String): Pair<List<ExtensionProxyEndpoint>, List<String>> {
        if (pacData.isBlank()) return emptyList<ExtensionProxyEndpoint>() to emptyList()

        // 1. Native C++17 KiwiProxyPacEngine fast-path when libswift_extension_core.so is loaded
        val nativeJson = NativeExtensionCoreBridge.parsePacScriptJson(pacData)
        if (nativeJson != null) {
            val endpoints = mutableListOf<ExtensionProxyEndpoint>()
            val proxiesArr = nativeJson.optJSONArray("proxies")
            if (proxiesArr != null) {
                for (i in 0 until proxiesArr.length()) {
                    val item = proxiesArr.optJSONObject(i) ?: continue
                    val host = item.optString("host", "").trim()
                    val port = item.optInt("port", 0)
                    if (host.isNotBlank() && port in 1..65535) {
                        endpoints.add(
                            ExtensionProxyEndpoint(
                                scheme = item.optString("scheme", "http").lowercase(),
                                host = host,
                                port = port,
                                username = item.optString("username", "").takeIf { it.isNotBlank() },
                                password = item.optString("password", "").takeIf { it.isNotBlank() }
                            )
                        )
                    }
                }
            }
            val bypass = mutableListOf<String>()
            val bypassArr = nativeJson.optJSONArray("bypassRules")
            if (bypassArr != null) {
                for (i in 0 until bypassArr.length()) {
                    val r = bypassArr.optString(i, "").trim()
                    if (r.isNotEmpty()) bypass.add(r)
                }
            }
            if (endpoints.isNotEmpty() || bypass.isNotEmpty()) {
                return endpoints to bypass
            }
        }

        // 2. Full Kotlin PAC parser/evaluator fallback (mirrors KiwiProxyPacEngine)
        val expanded = expandPacJsConstants(pacData)
        val endpoints = mutableListOf<ExtensionProxyEndpoint>()
        val seenProxies = LinkedHashSet<String>()

        val directiveRegex = Regex(
            """\b(HTTPS|HTTP|PROXY|SOCKS5|SOCKS4|SOCKS)\s+([A-Za-z0-9._%+\-@\[\]:]+):(\d{1,5})\b""",
            RegexOption.IGNORE_CASE
        )
        for (match in directiveRegex.findAll(expanded)) {
            val kind = match.groupValues[1].uppercase()
            val rawAuthority = match.groupValues[2].trim()
            val port = match.groupValues[3].toIntOrNull() ?: continue
            if (rawAuthority.isBlank() || port !in 1..65535) continue

            var host = rawAuthority
            var user: String? = null
            var pass: String? = null
            val atIdx = rawAuthority.lastIndexOf('@')
            if (atIdx > 0 && atIdx + 1 < rawAuthority.length) {
                val creds = rawAuthority.substring(0, atIdx)
                host = rawAuthority.substring(atIdx + 1)
                val colonIdx = creds.indexOf(':')
                if (colonIdx >= 0) {
                    user = creds.substring(0, colonIdx)
                    pass = creds.substring(colonIdx + 1)
                } else {
                    user = creds
                }
            }
            if (host.isBlank()) continue
            val scheme = when (kind) {
                "HTTPS" -> "https"
                "SOCKS5", "SOCKS" -> "socks5"
                "SOCKS4" -> "socks4"
                else -> "http"
            }
            val dedupKey = "$scheme://${host.lowercase()}:$port"
            if (seenProxies.add(dedupKey)) {
                endpoints.add(
                    ExtensionProxyEndpoint(
                        scheme = scheme,
                        host = host,
                        port = port,
                        username = user,
                        password = pass
                    )
                )
            }
        }

        // Extract bypass domains from shExpMatch / dnsDomainIs / localHostOrDomainIs calls
        val bypass = LinkedHashSet<String>()
        val bypassRegex = Regex(
            """\b(?:shExpMatch|dnsDomainIs|localHostOrDomainIs)\s*\([^,]+,\s*["']([^"']+)["']\s*\)""",
            RegexOption.IGNORE_CASE
        )
        for (match in bypassRegex.findAll(expanded)) {
            val pattern = match.groupValues[1].trim()
            if (pattern.isNotEmpty() && pattern != "*" && pattern != "*.*") {
                bypass.add(pattern)
            }
        }

        return endpoints to bypass.toList()
    }

    private fun expandPacJsConstants(pacData: String): String {
        val vars = mutableMapOf<String, String>()
        val strVarRegex = Regex("""\b(?:var|let|const)\s+([A-Za-z_$][A-Za-z0-9_$]*)\s*=\s*["'`]([^"'`\r\n]+)["'`]""")
        for (m in strVarRegex.findAll(pacData)) {
            vars[m.groupValues[1]] = m.groupValues[2]
        }
        val numVarRegex = Regex("""\b(?:var|let|const)\s+([A-Za-z_$][A-Za-z0-9_$]*)\s*=\s*(\d{1,5})\b""")
        for (m in numVarRegex.findAll(pacData)) {
            vars[m.groupValues[1]] = m.groupValues[2]
        }
        if (vars.isEmpty()) return pacData

        // Expand JS template literals `${var}` and simple string concatenations `"HTTPS " + host + ":" + port`
        var expanded = pacData.replace(Regex("""\$\{\s*([A-Za-z_$][A-Za-z0-9_$]*)\s*\}""")) { m ->
            vars[m.groupValues[1]] ?: m.value
        }
        val concatRegex = Regex("""(["'`])([^"'`\r\n]*)\1\s*\+\s*([A-Za-z_$][A-Za-z0-9_$]*)(?:\s*\+\s*(?:(["'`])([^"'`\r\n]*)\4|([A-Za-z_$][A-Za-z0-9_$]*)))*""")
        expanded = concatRegex.replace(expanded) { match ->
            val raw = match.value
            val parts = raw.split("+")
            val sb = StringBuilder("\"")
            var resolvedAny = false
            for (part in parts) {
                val t = part.trim()
                if (t.length >= 2 && ((t.startsWith('"') && t.endsWith('"')) ||
                        (t.startsWith('\'') && t.endsWith('\'')) ||
                        (t.startsWith('`') && t.endsWith('`')))
                ) {
                    sb.append(t.substring(1, t.length - 1))
                } else if (vars.containsKey(t)) {
                    sb.append(vars[t])
                    resolvedAny = true
                } else {
                    return@replace raw
                }
            }
            sb.append('"')
            if (resolvedAny) sb.toString() else raw
        }
        return expanded
    }

    private fun extractFixedServerRules(value: JSONObject): Pair<List<ExtensionProxyEndpoint>, List<String>> {
        val rules = value.optJSONObject("rules") ?: JSONObject()
        val endpoints = mutableListOf<ExtensionProxyEndpoint>()

        fun parseServerObj(obj: JSONObject?, matchScheme: String) {
            if (obj == null) return
            val scheme = obj.optString("scheme", "http").lowercase()
            var host = obj.optString("host", "").trim()
            val defaultPort = when (scheme) {
                "https" -> 443
                "socks4", "socks5", "socks" -> 1080
                else -> 8080
            }
            val port = if (obj.has("port") && obj.optInt("port", 0) > 0) obj.optInt("port") else defaultPort
            var user = obj.optString("username", "").takeIf { it.isNotBlank() }
            var pass = obj.optString("password", "").takeIf { it.isNotBlank() }

            val atIdx = host.lastIndexOf('@')
            if (atIdx > 0 && atIdx + 1 < host.length) {
                val creds = host.substring(0, atIdx)
                host = host.substring(atIdx + 1)
                val colon = creds.indexOf(':')
                if (colon >= 0) {
                    if (user == null) user = creds.substring(0, colon)
                    if (pass == null) pass = creds.substring(colon + 1)
                } else if (user == null) {
                    user = creds
                }
            }

            if (host.isBlank() || port !in 1..65535) {
                throw IllegalArgumentException("Invalid proxy host or port")
            }
            endpoints.add(
                ExtensionProxyEndpoint(
                    scheme = scheme,
                    host = host,
                    port = port,
                    matchScheme = matchScheme,
                    username = user,
                    password = pass
                )
            )
        }

        val singleProxy = rules.optJSONObject("singleProxy")
        if (singleProxy != null) {
            parseServerObj(singleProxy, ProxyConfig.MATCH_ALL_SCHEMES)
        } else {
            parseServerObj(rules.optJSONObject("proxyForHttp"), ProxyConfig.MATCH_HTTP)
            parseServerObj(rules.optJSONObject("proxyForHttps"), ProxyConfig.MATCH_HTTPS)
            parseServerObj(rules.optJSONObject("fallbackProxy"), ProxyConfig.MATCH_ALL_SCHEMES)
        }

        val bypassList = mutableListOf<String>()
        val bypassJson = rules.optJSONArray("bypassList") ?: JSONArray()
        for (i in 0 until bypassJson.length()) {
            val pattern = bypassJson.optString(i, "").trim()
            if (pattern.isNotEmpty()) bypassList.add(pattern)
        }
        return endpoints to bypassList
    }

    private fun downloadPacScript(pacUrl: String): String? {
        if (!(pacUrl.startsWith("https://", ignoreCase = true) || pacUrl.startsWith("http://", ignoreCase = true))) {
            return null
        }
        return runCatching {
            val req = Request.Builder().url(pacUrl).get().build()
            pacDownloadClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body ?: return@runCatching null
                val bytes = body.bytes()
                if (bytes.size > MAX_PAC_DOWNLOAD_BYTES) return@runCatching null
                String(bytes, Charsets.UTF_8)
            }
        }.getOrNull()
    }

    private fun applyEndpointsToProxyController(
        extensionId: String,
        mode: String,
        endpoints: List<ExtensionProxyEndpoint>,
        bypassRules: List<String>
    ): Boolean {
        activeEndpoints = endpoints
        activeBypassRules = bypassRules
        publishProxySnapshot(
            ActiveProxySnapshot(
                active = endpoints.isNotEmpty(),
                ownerExtensionId = extensionId,
                mode = mode,
                endpoints = endpoints,
                bypassRules = bypassRules
            )
        )

        if (!isProxyOverrideSupported()) {
            Log.i(TAG, "WebViewFeature.PROXY_OVERRIDE not supported on this WebView APK; retaining active proxy metadata")
            eventManager?.triggerEventForExtension(
                extensionId,
                "proxy.onProxyError",
                JSONObject().apply {
                    put("fatal", false)
                    put("error", "net::ERR_NOT_IMPLEMENTED")
                    put("details", "Android WebView PROXY_OVERRIDE feature is not supported on this device")
                }
            )
            return false
        }
        if (endpoints.isEmpty()) {
            clearWebViewProxyOverride()
            return false
        }

        val builder = ProxyConfig.Builder()
        for (ep in endpoints) {
            val url = ep.toProxyControllerUrl()
            if (ep.matchScheme == ProxyConfig.MATCH_HTTP || ep.matchScheme == ProxyConfig.MATCH_HTTPS) {
                builder.addProxyRule(url, ep.matchScheme)
            } else {
                builder.addProxyRule(url)
            }
        }
        builder
            .addBypassRule("<local>")
            .addBypassRule("127.0.0.1")
            .addBypassRule("localhost")
            .addBypassRule("*.chromiumapp.org")
            .addBypassRule("*.extension.orion.invalid")
            .addBypassRule("*.swift")
        for (rule in bypassRules) {
            val trimmed = rule.trim()
            if (trimmed.isNotEmpty()) builder.addBypassRule(trimmed)
        }

        return try {
            ProxyController.getInstance().setProxyOverride(
                builder.build(),
                directExecutor
            ) {
                Log.i(TAG, "ProxyController override applied for $extensionId -> ${endpoints.joinToString { it.toProxyControllerUrl() }}")
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "ProxyController.setProxyOverride failed for $extensionId", t)
            eventManager?.triggerEventForExtension(
                extensionId,
                "proxy.onProxyError",
                JSONObject().apply {
                    put("fatal", true)
                    put("error", "net::ERR_PROXY_CONNECTION_FAILED")
                    put("details", t.message ?: "ProxyController override rejected")
                }
            )
            false
        }
    }

    private fun applyProxyConfigToWebView(extensionId: String, mode: String, value: JSONObject): Boolean {
        return try {
            when (mode) {
                "direct", "system", "auto_detect" -> {
                    activeEndpoints = emptyList()
                    activeBypassRules = emptyList()
                    publishProxySnapshot(ActiveProxySnapshot(active = false, ownerExtensionId = extensionId, mode = mode))
                    clearWebViewProxyOverride()
                    true
                }
                "fixed_servers" -> {
                    val (endpoints, bypassRules) = extractFixedServerRules(value)
                    if (endpoints.isEmpty()) {
                        activeEndpoints = emptyList()
                        activeBypassRules = emptyList()
                        publishProxySnapshot(ActiveProxySnapshot(active = false, ownerExtensionId = extensionId, mode = mode))
                        clearWebViewProxyOverride()
                        return true
                    }
                    applyEndpointsToProxyController(extensionId, mode, endpoints, bypassRules)
                }
                "pac_script" -> {
                    val pacObj = value.optJSONObject("pacScript") ?: JSONObject()
                    var pacData = pacObj.optString("data", "")
                    val pacUrl = pacObj.optString("url", "").trim()

                    if (pacData.isBlank() && pacUrl.isNotBlank()) {
                        if (Looper.myLooper() != Looper.getMainLooper()) {
                            pacData = downloadPacScript(pacUrl).orEmpty()
                        } else {
                            // Never block Android main thread: download on background executor and apply live
                            pacFetchExecutor.execute {
                                val downloaded = downloadPacScript(pacUrl)
                                if (!downloaded.isNullOrBlank()) {
                                    val (eps, bypass) = parsePacScript(downloaded)
                                    if (eps.isNotEmpty()) {
                                        runCatching { applyEndpointsToProxyController(extensionId, mode, eps, bypass) }
                                    }
                                }
                            }
                            return false
                        }
                    }

                    val (endpoints, bypassRules) = parsePacScript(pacData)
                    if (endpoints.isEmpty()) {
                        activeEndpoints = emptyList()
                        activeBypassRules = emptyList()
                        publishProxySnapshot(ActiveProxySnapshot(active = false, ownerExtensionId = extensionId, mode = mode))
                        clearWebViewProxyOverride()
                        return false
                    }
                    applyEndpointsToProxyController(extensionId, mode, endpoints, bypassRules)
                }
                else -> {
                    activeEndpoints = emptyList()
                    activeBypassRules = emptyList()
                    publishProxySnapshot(ActiveProxySnapshot(active = false, mode = mode))
                    clearWebViewProxyOverride()
                    false
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to apply ProxyController override", t)
            eventManager?.triggerEventForExtension(
                extensionId,
                "proxy.onProxyError",
                JSONObject().apply {
                    put("fatal", false)
                    put("error", "net::ERR_PROXY_CONNECTION_FAILED")
                    put("details", t.message ?: "Proxy override failed")
                }
            )
            false
        }
    }

    private fun emitSettingsChanged(extensionId: String, value: JSONObject, levelOfControl: String) {
        val payload = JSONObject().apply {
            put("value", value)
            put("levelOfControl", levelOfControl)
            put("incognitoSpecific", false)
        }
        eventManager?.triggerEventForExtension(extensionId, "proxy.settings.onChange", payload)
    }

    private fun publishProxySnapshot(snapshot: ActiveProxySnapshot) {
        val previous = currentProxySnapshot
        currentProxySnapshot = snapshot
        if (previous != snapshot) {
            val iterator = managedHttpClients.iterator()
            while (iterator.hasNext()) {
                val ref = iterator.next()
                val client = ref.get()
                if (client == null) {
                    managedHttpClients.remove(ref)
                } else {
                    runCatching { client.connectionPool.evictAll() }
                }
            }
        }
        for (listener in proxyStateListeners) {
            runCatching { listener(snapshot) }
        }
    }

    private fun clearWebViewProxyOverride() {
        if (!isProxyOverrideSupported()) return
        runCatching {
            ProxyController.getInstance().clearProxyOverride(directExecutor) {
                Log.d(TAG, "ProxyController override cleared")
            }
        }
    }
}
