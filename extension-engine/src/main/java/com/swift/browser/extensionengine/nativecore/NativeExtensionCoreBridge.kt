package com.swift.browser.extensionengine.nativecore

import android.util.Log
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Browser-engine native bridge hosting Kiwi/Chromium-style C/C++17 subsystems
 * (`libswift_extension_core.so`: CRX streaming parser, URLPattern matcher,
 * ScriptInjectionEngine, DNR matcher, and ExtensionService lifecycle state).
 */
object NativeExtensionCoreBridge {
    private const val TAG = "NativeExtensionCoreBridge"
    private const val LIB = "swift_extension_core"
    private val loadAttempted = AtomicBoolean(false)
    @Volatile private var loaded = false

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        if (loadAttempted.compareAndSet(false, true)) {
            loaded = try {
                System.loadLibrary(LIB)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Native extension core unavailable; retaining Kotlin/WebView provider", t)
                false
            }
        }
        return loaded
    }

    fun worldName(extensionId: String): String? =
        if (!ensureLoaded()) null else runCatching { nativeGetWorldName(extensionId) }.getOrNull()

    fun validateMainWorldScript(code: String): Boolean {
        val trimmed = code.trimStart()
        if (trimmed.isEmpty()) return false
        if (!ensureLoaded()) return !trimmed.startsWith("javascript:", ignoreCase = true)
        return runCatching { nativeValidateMainWorldScript(code) }.getOrDefault(false)
    }

    fun registerExtensionLifecycle(
        extensionId: String,
        manifestVersion: Int,
        hasServiceWorker: Boolean,
        enabled: Boolean
    ): Int {
        if (extensionId.isBlank() || !ensureLoaded()) return 0
        return runCatching {
            nativeRegisterExtensionLifecycle(extensionId, manifestVersion, hasServiceWorker, enabled)
        }.getOrDefault(0)
    }

    fun disableExtensionImmediately(extensionId: String): Boolean {
        if (extensionId.isBlank() || !ensureLoaded()) return false
        return runCatching { nativeDisableExtensionImmediately(extensionId) }.getOrDefault(false)
    }

    fun removeExtensionImmediately(extensionId: String): Boolean {
        if (extensionId.isBlank() || !ensureLoaded()) return false
        return runCatching { nativeRemoveExtensionImmediately(extensionId) }.getOrDefault(false)
    }

    fun matchesUrlPattern(pattern: String, url: String): Boolean? {
        if (pattern.isBlank() || url.isBlank() || !ensureLoaded()) return null
        return runCatching { nativeMatchesUrlPattern(pattern, url) }.getOrNull()
    }

    fun inspectPackageFile(filePath: String): JSONObject? {
        if (filePath.isBlank() || !ensureLoaded()) return null
        return runCatching { JSONObject(nativeInspectPackageFile(filePath)) }.getOrNull()
    }

    fun registerScriptRule(
        extensionId: String,
        scriptId: String,
        runAt: String,
        world: String,
        allFrames: Boolean,
        matchAboutBlank: Boolean,
        cssOnly: Boolean,
        matches: List<String>,
        excludeMatches: List<String>,
        includeGlobs: List<String>,
        excludeGlobs: List<String>
    ) {
        if (extensionId.isBlank() || scriptId.isBlank() || !ensureLoaded()) return
        runCatching {
            nativeRegisterScriptRule(
                extId = extensionId,
                scriptId = scriptId,
                runAt = runAt,
                world = world,
                allFrames = allFrames,
                matchAboutBlank = matchAboutBlank,
                cssOnly = cssOnly,
                matchesJoined = matches.joinToString("\n"),
                excludeMatchesJoined = excludeMatches.joinToString("\n"),
                includeGlobsJoined = includeGlobs.joinToString("\n"),
                excludeGlobsJoined = excludeGlobs.joinToString("\n")
            )
        }
    }

    fun matchScripts(
        url: String,
        runAt: String,
        isMainFrame: Boolean,
        frameWidthPx: Int = -1,
        frameHeightPx: Int = -1
    ): List<String>? {
        if (url.isBlank() || !ensureLoaded()) return null
        return runCatching {
            nativeMatchScripts(url, runAt, isMainFrame, frameWidthPx, frameHeightPx)
                .split('\n')
                .filter { it.isNotBlank() }
        }.getOrNull()
    }

    fun getCoreStatusJson(): String {
        if (!ensureLoaded()) return "{}"
        return runCatching { nativeGetCoreStatusJson() }.getOrDefault("{}")
    }

    fun parsePacScriptJson(pacData: String): JSONObject? {
        if (pacData.isBlank() || !ensureLoaded()) return null
        return runCatching { JSONObject(nativeParsePacScriptJson(pacData)) }.getOrNull()
    }

    fun matchesProxyBypassRule(host: String, rule: String): Boolean? {
        if (host.isBlank() || rule.isBlank() || !ensureLoaded()) return null
        return runCatching { nativeMatchesProxyBypassRule(host, rule) }.getOrNull()
    }

    fun alarmCreate(
        extensionId: String,
        name: String,
        hasWhen: Boolean,
        whenMs: Double,
        hasDelay: Boolean,
        delayMinutes: Double,
        hasPeriod: Boolean,
        periodMinutes: Double,
        isUnpacked: Boolean,
        nowMs: Double
    ): JSONObject? {
        if (!ensureLoaded()) return null
        return runCatching {
            JSONObject(
                nativeAlarmCreate(
                    extensionId, name, hasWhen, whenMs, hasDelay, delayMinutes,
                    hasPeriod, periodMinutes, isUnpacked, nowMs
                )
            )
        }.getOrNull()
    }

    fun alarmGet(extensionId: String, name: String): JSONObject? {
        if (!ensureLoaded()) return null
        val raw = runCatching { nativeAlarmGet(extensionId, name) }.getOrNull() ?: return null
        if (raw.isBlank()) return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    fun alarmGetAll(extensionId: String): org.json.JSONArray? {
        if (!ensureLoaded()) return null
        return runCatching { org.json.JSONArray(nativeAlarmGetAll(extensionId)) }.getOrNull()
    }

    fun alarmClear(extensionId: String, name: String): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeAlarmClear(extensionId, name) }.getOrNull()
    }

    fun alarmClearAll(extensionId: String): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeAlarmClearAll(extensionId) }.getOrNull()
    }

    fun alarmPollDue(nowMs: Double): org.json.JSONArray? {
        if (!ensureLoaded()) return null
        return runCatching { org.json.JSONArray(nativeAlarmPollDue(nowMs)) }.getOrNull()
    }

    fun alarmNextPollDelayMs(nowMs: Double): Long? {
        if (!ensureLoaded()) return null
        return runCatching { nativeAlarmNextPollDelayMs(nowMs) }.getOrNull()
    }

    fun alarmImportJson(extensionId: String, jsonArray: String, isUnpacked: Boolean) {
        if (!ensureLoaded()) return
        runCatching { nativeAlarmImportJson(extensionId, jsonArray, isUnpacked) }
    }

    fun webRequestAddListener(
        extensionId: String,
        eventName: String,
        listenerId: String,
        urls: List<String>,
        types: List<String>,
        tabId: Int,
        windowId: Int,
        extraSpecs: List<String>,
        installOrder: Long = 0L
    ): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching {
            nativeWebRequestAddListener(
                extensionId,
                eventName,
                listenerId,
                urls.joinToString("\n"),
                types.joinToString("\n"),
                tabId,
                windowId,
                extraSpecs.joinToString("\n"),
                installOrder
            )
        }.getOrNull()
    }

    fun webRequestRemoveListener(extensionId: String, eventName: String, listenerId: String) {
        if (!ensureLoaded()) return
        runCatching { nativeWebRequestRemoveListener(extensionId, eventName, listenerId) }
    }

    fun webRequestRemoveAllForExtension(extensionId: String) {
        if (!ensureLoaded()) return
        runCatching { nativeWebRequestRemoveAllForExtension(extensionId) }
    }

    fun webRequestMatchListenersJson(
        eventName: String,
        url: String,
        resourceType: String,
        tabId: Int = -1,
        windowId: Int = -1
    ): JSONObject? {
        if (!ensureLoaded()) return null
        return runCatching {
            JSONObject(nativeWebRequestMatchListenersJson(eventName, url, resourceType, tabId, windowId))
        }.getOrNull()
    }

    fun dnrMatchesUrlFilter(filter: String, url: String, caseSensitive: Boolean): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeDnrMatchesUrlFilter(filter, url, caseSensitive) }.getOrNull()
    }

    fun dnrIsRegexSupported(regex: String, caseSensitive: Boolean): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeDnrIsRegexSupported(regex, caseSensitive) }.getOrNull()
    }

    fun dnrMatchesRegex(regex: String, url: String, caseSensitive: Boolean): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeDnrMatchesRegex(regex, url, caseSensitive) }.getOrNull()
    }

    fun dnrClearExtension(extensionId: String) {
        if (!ensureLoaded()) return
        runCatching { nativeDnrClearExtension(extensionId) }
    }

    fun dnsResolve(hostname: String): JSONObject? {
        if (!ensureLoaded()) return null
        return runCatching { JSONObject(nativeDnsResolve(hostname)) }.getOrNull()
    }

    fun socketCreate(extensionId: String, socketType: Int, persistent: Boolean, name: String, bufferSize: Int): Int? {
        if (!ensureLoaded()) return null
        return runCatching { nativeSocketCreate(extensionId, socketType, persistent, name, bufferSize) }.getOrNull()
    }

    fun socketUpdate(
        extensionId: String, socketId: Int,
        hasPersistent: Boolean, persistent: Boolean,
        hasName: Boolean, name: String,
        hasBufferSize: Boolean, bufferSize: Int
    ): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching {
            nativeSocketUpdate(extensionId, socketId, hasPersistent, persistent, hasName, name, hasBufferSize, bufferSize)
        }.getOrNull()
    }

    fun socketSetPaused(extensionId: String, socketId: Int, paused: Boolean): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeSocketSetPaused(extensionId, socketId, paused) }.getOrNull()
    }

    fun socketSetKeepAlive(extensionId: String, socketId: Int, enable: Boolean, delaySec: Int): Int? {
        if (!ensureLoaded()) return null
        return runCatching { nativeSocketSetKeepAlive(extensionId, socketId, enable, delaySec) }.getOrNull()
    }

    fun socketSetNoDelay(extensionId: String, socketId: Int, noDelay: Boolean): Int? {
        if (!ensureLoaded()) return null
        return runCatching { nativeSocketSetNoDelay(extensionId, socketId, noDelay) }.getOrNull()
    }

    fun tcpConnect(extensionId: String, socketId: Int, peerAddress: String, peerPort: Int): Int? {
        if (!ensureLoaded()) return null
        return runCatching { nativeTcpConnect(extensionId, socketId, peerAddress, peerPort) }.getOrNull()
    }

    fun tcpSend(extensionId: String, socketId: Int, data: ByteArray): JSONObject? {
        if (!ensureLoaded()) return null
        return runCatching { JSONObject(nativeTcpSend(extensionId, socketId, data)) }.getOrNull()
    }

    fun socketDisconnect(extensionId: String, socketId: Int): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeSocketDisconnect(extensionId, socketId) }.getOrNull()
    }

    fun socketClose(extensionId: String, socketId: Int): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeSocketClose(extensionId, socketId) }.getOrNull()
    }

    fun tcpServerListen(extensionId: String, socketId: Int, address: String, port: Int, backlog: Int): Int? {
        if (!ensureLoaded()) return null
        return runCatching { nativeTcpServerListen(extensionId, socketId, address, port, backlog) }.getOrNull()
    }

    fun udpBind(extensionId: String, socketId: Int, address: String, port: Int): Int? {
        if (!ensureLoaded()) return null
        return runCatching { nativeUdpBind(extensionId, socketId, address, port) }.getOrNull()
    }

    fun udpSend(extensionId: String, socketId: Int, data: ByteArray, address: String, port: Int): JSONObject? {
        if (!ensureLoaded()) return null
        return runCatching { JSONObject(nativeUdpSend(extensionId, socketId, data, address, port)) }.getOrNull()
    }

    fun udpControl(extensionId: String, socketId: Int, op: Int, strArg: String = "", intArg: Int = 0): Int? {
        if (!ensureLoaded()) return null
        return runCatching { nativeUdpControl(extensionId, socketId, op, strArg, intArg) }.getOrNull()
    }

    fun socketGetInfo(extensionId: String, socketId: Int): JSONObject? {
        if (!ensureLoaded()) return null
        val raw = runCatching { nativeSocketGetInfo(extensionId, socketId) }.getOrNull() ?: return null
        return if (raw.isBlank()) null else runCatching { JSONObject(raw) }.getOrNull()
    }

    fun socketGetAll(extensionId: String, socketType: Int): org.json.JSONArray? {
        if (!ensureLoaded()) return null
        return runCatching { org.json.JSONArray(nativeSocketGetAll(extensionId, socketType)) }.getOrNull()
    }

    fun socketsPollEvents(): org.json.JSONArray? {
        if (!ensureLoaded()) return null
        return runCatching { org.json.JSONArray(nativeSocketsPollEvents()) }.getOrNull()
    }

    fun hwOpenHandle(extensionId: String, kind: String, deviceKey: String, bitrate: Int = 9600): Int? {
        if (!ensureLoaded()) return null
        return runCatching { nativeHwOpenHandle(extensionId, kind, deviceKey, bitrate) }.getOrNull()
    }

    fun hwCloseHandle(extensionId: String, handleId: Int): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeHwCloseHandle(extensionId, handleId) }.getOrNull()
    }

    fun hwListHandles(extensionId: String, kind: String): org.json.JSONArray? {
        if (!ensureLoaded()) return null
        return runCatching { org.json.JSONArray(nativeHwListHandles(extensionId, kind)) }.getOrNull()
    }

    fun appWindowCreate(extensionId: String, winId: String, url: String, width: Int, height: Int): JSONObject? {
        if (!ensureLoaded()) return null
        return runCatching { JSONObject(nativeAppWindowCreate(extensionId, winId, url, width, height)) }.getOrNull()
    }

    fun appWindowList(extensionId: String): org.json.JSONArray? {
        if (!ensureLoaded()) return null
        return runCatching { org.json.JSONArray(nativeAppWindowList(extensionId)) }.getOrNull()
    }

    fun appWindowClose(extensionId: String, winId: String): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeAppWindowClose(extensionId, winId) }.getOrNull()
    }

    fun fsRetain(extensionId: String, path: String): String? {
        if (!ensureLoaded()) return null
        return runCatching { nativeFsRetain(extensionId, path) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun fsRestore(extensionId: String, entryId: String): String? {
        if (!ensureLoaded()) return null
        return runCatching { nativeFsRestore(extensionId, entryId) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun cleanupExtensionSubsystems(extensionId: String) {
        if (!ensureLoaded()) return
        runCatching { nativeCleanupExtensionSubsystems(extensionId) }
    }

    fun cookieDomainMatches(host: String, domain: String): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeCookieDomainMatches(host, domain) }.getOrNull()
    }

    fun sanitizeDownloadFilename(rawFilename: String, fallbackUrl: String): String? {
        if (!ensureLoaded()) return null
        return runCatching { nativeSanitizeDownloadFilename(rawFilename, fallbackUrl) }.getOrNull()
    }

    fun parseBrowsingDataMask(dataToRemoveJson: String): Int? {
        if (!ensureLoaded()) return null
        return runCatching { nativeParseBrowsingDataMask(dataToRemoveJson) }.getOrNull()
    }

    fun setActionBadgeText(extensionId: String, text: String) {
        if (!ensureLoaded()) return
        runCatching { nativeSetActionBadgeText(extensionId, text) }
    }

    fun getActionStateJson(extensionId: String): JSONObject? {
        if (!ensureLoaded()) return null
        return runCatching { JSONObject(nativeGetActionStateJson(extensionId)) }.getOrNull()
    }

    fun vpnCreateConfig(extensionId: String, name: String): String? {
        if (!ensureLoaded()) return null
        return runCatching { nativeVpnCreateConfig(extensionId, name) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun vpnDestroyConfig(extensionId: String, configId: String): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeVpnDestroyConfig(extensionId, configId) }.getOrNull()
    }

    fun vpnSetParameters(
        extensionId: String,
        addressCidr: String,
        exclusionList: List<String>,
        inclusionList: List<String>,
        dnsServers: List<String>,
        mtu: Int
    ): JSONObject? {
        if (!ensureLoaded()) return null
        return runCatching {
            JSONObject(
                nativeVpnSetParameters(
                    extensionId,
                    addressCidr,
                    exclusionList.joinToString("\n"),
                    inclusionList.joinToString("\n"),
                    dnsServers.joinToString("\n"),
                    mtu
                )
            )
        }.getOrNull()
    }

    fun vpnNotifyState(extensionId: String, state: String): Boolean? {
        if (!ensureLoaded()) return null
        return runCatching { nativeVpnNotifyState(extensionId, state) }.getOrNull()
    }

    private external fun nativeGetWorldName(extensionId: String): String
    private external fun nativeValidateMainWorldScript(code: String): Boolean
    private external fun nativeRegisterExtensionLifecycle(
        extId: String,
        manifestVersion: Int,
        hasServiceWorker: Boolean,
        enabled: Boolean
    ): Int
    private external fun nativeDisableExtensionImmediately(extId: String): Boolean
    private external fun nativeRemoveExtensionImmediately(extId: String): Boolean
    private external fun nativeMatchesUrlPattern(pattern: String, url: String): Boolean
    private external fun nativeInspectPackageFile(filePath: String): String
    private external fun nativeRegisterScriptRule(
        extId: String,
        scriptId: String,
        runAt: String,
        world: String,
        allFrames: Boolean,
        matchAboutBlank: Boolean,
        cssOnly: Boolean,
        matchesJoined: String,
        excludeMatchesJoined: String,
        includeGlobsJoined: String,
        excludeGlobsJoined: String
    )
    private external fun nativeMatchScripts(
        url: String,
        runAt: String,
        isMainFrame: Boolean,
        frameWidthPx: Int,
        frameHeightPx: Int
    ): String
    private external fun nativeGetCoreStatusJson(): String
    private external fun nativeParsePacScriptJson(pacData: String): String
    private external fun nativeMatchesProxyBypassRule(host: String, rule: String): Boolean
    private external fun nativeAlarmCreate(
        extId: String,
        name: String,
        hasWhen: Boolean,
        whenMs: Double,
        hasDelay: Boolean,
        delayMin: Double,
        hasPeriod: Boolean,
        periodMin: Double,
        isUnpacked: Boolean,
        nowMs: Double
    ): String
    private external fun nativeAlarmGet(extId: String, name: String): String
    private external fun nativeAlarmGetAll(extId: String): String
    private external fun nativeAlarmClear(extId: String, name: String): Boolean
    private external fun nativeAlarmClearAll(extId: String): Boolean
    private external fun nativeAlarmPollDue(nowMs: Double): String
    private external fun nativeAlarmNextPollDelayMs(nowMs: Double): Long
    private external fun nativeAlarmImportJson(extId: String, jsonArray: String, isUnpacked: Boolean)
    private external fun nativeWebRequestAddListener(
        extId: String,
        eventName: String,
        listenerId: String,
        urlsJoined: String,
        typesJoined: String,
        tabId: Int,
        windowId: Int,
        extraSpecsJoined: String,
        installOrder: Long
    ): Boolean
    private external fun nativeWebRequestRemoveListener(extId: String, eventName: String, listenerId: String)
    private external fun nativeWebRequestRemoveAllForExtension(extId: String)
    private external fun nativeWebRequestMatchListenersJson(
        eventName: String,
        url: String,
        resourceType: String,
        tabId: Int,
        windowId: Int
    ): String
    private external fun nativeDnrMatchesUrlFilter(filter: String, url: String, caseSensitive: Boolean): Boolean
    private external fun nativeDnrIsRegexSupported(regex: String, caseSensitive: Boolean): Boolean
    private external fun nativeDnrMatchesRegex(regex: String, url: String, caseSensitive: Boolean): Boolean
    private external fun nativeDnrClearExtension(extId: String)
    private external fun nativeDnsResolve(hostname: String): String
    private external fun nativeSocketCreate(extId: String, socketType: Int, persistent: Boolean, name: String, bufferSize: Int): Int
    private external fun nativeSocketUpdate(extId: String, socketId: Int, hasPersistent: Boolean, persistent: Boolean, hasName: Boolean, name: String, hasBufferSize: Boolean, bufferSize: Int): Boolean
    private external fun nativeSocketSetPaused(extId: String, socketId: Int, paused: Boolean): Boolean
    private external fun nativeSocketSetKeepAlive(extId: String, socketId: Int, enable: Boolean, delaySec: Int): Int
    private external fun nativeSocketSetNoDelay(extId: String, socketId: Int, noDelay: Boolean): Int
    private external fun nativeTcpConnect(extId: String, socketId: Int, peerAddress: String, peerPort: Int): Int
    private external fun nativeTcpSend(extId: String, socketId: Int, data: ByteArray): String
    private external fun nativeSocketDisconnect(extId: String, socketId: Int): Boolean
    private external fun nativeSocketClose(extId: String, socketId: Int): Boolean
    private external fun nativeTcpServerListen(extId: String, socketId: Int, address: String, port: Int, backlog: Int): Int
    private external fun nativeUdpBind(extId: String, socketId: Int, address: String, port: Int): Int
    private external fun nativeUdpSend(extId: String, socketId: Int, data: ByteArray, address: String, port: Int): String
    private external fun nativeUdpControl(extId: String, socketId: Int, op: Int, strArg: String, intArg: Int): Int
    private external fun nativeSocketGetInfo(extId: String, socketId: Int): String
    private external fun nativeSocketGetAll(extId: String, socketType: Int): String
    private external fun nativeSocketsPollEvents(): String
    private external fun nativeHwOpenHandle(extId: String, kind: String, deviceKey: String, bitrate: Int): Int
    private external fun nativeHwCloseHandle(extId: String, handleId: Int): Boolean
    private external fun nativeHwListHandles(extId: String, kind: String): String
    private external fun nativeAppWindowCreate(extId: String, winId: String, url: String, width: Int, height: Int): String
    private external fun nativeAppWindowList(extId: String): String
    private external fun nativeAppWindowClose(extId: String, winId: String): Boolean
    private external fun nativeFsRetain(extId: String, path: String): String
    private external fun nativeFsRestore(extId: String, entryId: String): String
    private external fun nativeCleanupExtensionSubsystems(extId: String)
    private external fun nativeCookieDomainMatches(host: String, domain: String): Boolean
    private external fun nativeSanitizeDownloadFilename(rawFilename: String, fallbackUrl: String): String
    private external fun nativeParseBrowsingDataMask(dataToRemoveJson: String): Int
    private external fun nativeSetActionBadgeText(extId: String, text: String)
    private external fun nativeGetActionStateJson(extId: String): String
    private external fun nativeVpnCreateConfig(extId: String, name: String): String
    private external fun nativeVpnDestroyConfig(extId: String, configId: String): Boolean
    private external fun nativeVpnSetParameters(
        extId: String,
        addressCidr: String,
        exclusionJoined: String,
        inclusionJoined: String,
        dnsJoined: String,
        mtu: Int
    ): String
    private external fun nativeVpnNotifyState(extId: String, state: String): Boolean
}
