package com.swift.browser.extensionengine

enum class CapabilityStatus {
    FULL,
    PARTIAL,
    UNSUPPORTED
}

data class ApiCapability(
    val namespace: String,
    val status: CapabilityStatus,
    val backend: String,
    val note: String
)

/**
 * Authoritative runtime capability registry. A namespace is FULL only when its
 * browser operation and Chrome-visible semantics are backed by the canonical
 * browser engine; adapters, parsers, or simulated state alone are PARTIAL.
 */
object ExtensionCapabilityMatrix {
    val capabilities: Map<String, ApiCapability> = mapOf(
        "runtime" to ApiCapability("runtime", CapabilityStatus.PARTIAL, "ExtensionRuntimeEngine + isolated V8 worker", "Messaging, connections, and events are host-backed; Chromium Service Worker lifecycle/clients/registration parity is not complete"),
        "extension" to ApiCapability("extension", CapabilityStatus.PARTIAL, "ExtensionPermissionAdapter", "Incognito and file-scheme access queries are browser preference backed; complete legacy extension namespace parity is not claimed"),
        "dns" to ApiCapability("dns", CapabilityStatus.PARTIAL, "NativeExtensionCoreBridge + POSIX getaddrinfo", "dns.resolve is a real native hostname lookup and requires the dns permission; API availability is Chrome-channel/platform dependent"),
        "sockets" to ApiCapability("sockets", CapabilityStatus.UNSUPPORTED, "None", "Chrome Apps sockets APIs are not exposed to ordinary Android extensions by Chromium's Android API feature registry; no simulated socket handles are returned"),
        "socket" to ApiCapability("socket", CapabilityStatus.UNSUPPORTED, "None", "Legacy Chrome Apps socket API is not exposed as a standard Android extension API"),
        "usb" to ApiCapability("usb", CapabilityStatus.UNSUPPORTED, "None", "Android USB device enumeration is not equivalent to Chrome's USB API; no synthetic device handles are exposed"),
        "hid" to ApiCapability("hid", CapabilityStatus.UNSUPPORTED, "None", "Chrome HID API device/connection semantics are not implemented through Android USB host permissions"),
        "serial" to ApiCapability("serial", CapabilityStatus.UNSUPPORTED, "None", "Chrome serial API requires real Android USB/serial transport and permission lifecycle; synthetic handles are disabled"),
        "bluetooth" to ApiCapability("bluetooth", CapabilityStatus.UNSUPPORTED, "None", "Chrome Apps/ChromeOS Bluetooth extension APIs are not exposed by the Android WebView host"),
        "bluetoothLowEnergy" to ApiCapability("bluetoothLowEnergy", CapabilityStatus.UNSUPPORTED, "None", "BLE GATT connections and service discovery are not implemented; fake empty service lists are disabled"),
        "bluetoothSocket" to ApiCapability("bluetoothSocket", CapabilityStatus.UNSUPPORTED, "None", "Chrome Apps Bluetooth socket APIs are not implemented by the Android extension host"),
        "storage" to ApiCapability("storage", CapabilityStatus.PARTIAL, "StorageManager + ExtensionStorageSyncJournal + StorageSyncTransport", "Local/managed/session persistence plus durable sync journal and quota policy are implemented; a real external account sync provider must be supplied through StorageSyncTransport"),
        "tabs" to ApiCapability("tabs", CapabilityStatus.PARTIAL, "TabEngineApi", "Tab creation, query, update, removal, capture, and messaging; full Chrome permission redaction and tab event parity remain partial"),
        "windows" to ApiCapability("windows", CapabilityStatus.PARTIAL, "TabEngineApi logical profile views", "Query is limited to logical normal/private profile views and the caller's owning private-session id. Android exposes one Activity; create/update/remove of independent browser windows fail explicitly"),
        "history" to ApiCapability("history", CapabilityStatus.PARTIAL, "HistoryEngine + Room history_visits ledger", "Search, add, delete, and getVisits are backed by the canonical persistent Room history repository; pre-ledger historical entries have no reconstructed visit transition metadata"),
        "bookmarks" to ApiCapability("bookmarks", CapabilityStatus.PARTIAL, "BookmarkEngineApi", "Bookmark creation, editing, deletion, and tree navigation"),
        "downloads" to ApiCapability("downloads", CapabilityStatus.PARTIAL, "DownloadEngine + Room DownloadItem endTime", "Start/end time, range filtering, pause/resume/cancel, record-only erase, real Android open-handler icon and persistent history are host-backed; desktop reveal/shelf/default-folder picker/danger confirmation are explicitly unsupported"),
        "cookies" to ApiCapability("cookies", CapabilityStatus.PARTIAL, "CookieEngineApi", "Cookie operations with profile/private-session routing; host permission enforcement is partial"),
        "i18n" to ApiCapability("i18n", CapabilityStatus.FULL, "ExtensionI18nAdapter", "Manifest locale message resolution"),
        "scripting" to ApiCapability("scripting", CapabilityStatus.PARTIAL, "WebViewCanonicalFrameBridge + WebViewExtensionWorldBridge", "FrameIds/documentIds/allFrames and MAIN/ISOLATED execution are provider-backed; dynamic CSS targeting uses the canonical frame transport on supported AndroidX WebView"),
        "webRequest" to ApiCapability("webRequest", CapabilityStatus.PARTIAL, "WebResourceInterceptionCoordinator + V8ServiceWorkerBackend", "Real lifecycle is wired for V8 service-worker fetch; normal page traffic remains limited by Android WebView callbacks"),
        "declarativeNetRequest" to ApiCapability("declarativeNetRequest", CapabilityStatus.PARTIAL, "ExtensionDnrAdapter + ExtensionRustDnrAccelerator (.dat cache) + ExtensionWebViewCustomHeaderSync + V8ServiceWorkerBackend", "Real DNR block (Rust FlatBuffers .dat + Kotlin), redirect, request-header, and response-header enforcement runs across V8 fetch & WebView interception; static origin-scoped requestHeaders sync natively via AndroidX WebView Profile.addCustomHeader while dynamic per-request/response WebView headers remain bounded by stock WebView APIs"),
        "webNavigation" to ApiCapability("webNavigation", CapabilityStatus.PARTIAL, "ExtensionWebNavigationAdapter + WebView callbacks", "Main-frame navigation callbacks are host-backed; Chromium frame/document lifecycle and all WebNavigation event ordering are not fully equivalent"),
        "permissions" to ApiCapability("permissions", CapabilityStatus.PARTIAL, "ExtensionPermissionAdapter", "Manifest/optional permission state and host-pattern checks are implemented; Chrome Web Store feature gating and all permission warning semantics are not identical"),
        "alarms" to ApiCapability("alarms", CapabilityStatus.PARTIAL, "ExtensionAlarmsAdapter + Android scheduler", "Alarm scheduling is host-backed; exact Chrome browser-restart/Doze delivery guarantees remain Android lifecycle dependent"),
        "action" to ApiCapability("action", CapabilityStatus.PARTIAL, "ExtensionActionAdapter + ExtensionEngineApi", "Per-tab state and popup routing use the existing Android browser host; exact Chrome toolbar placement/icon rendering remains host-dependent"),
        "browserAction" to ApiCapability("browserAction", CapabilityStatus.PARTIAL, "ExtensionActionAdapter", "Manifest V2 state is implemented; visible toolbar integration remains host-dependent"),
        "pageAction" to ApiCapability("pageAction", CapabilityStatus.PARTIAL, "ExtensionActionAdapter", "State is implemented; visible page-action UI integration remains host-dependent"),
        "contextMenus" to ApiCapability("contextMenus", CapabilityStatus.PARTIAL, "ExtensionContextMenusAdapter + WebContextMenuBottomSheet", "Menu tree, URL-pattern filtering, and click routing use the existing Android context-menu host; exact desktop menu parity is partial"),
        "commands" to ApiCapability("commands", CapabilityStatus.PARTIAL, "ExtensionCommandsAdapter", "Command state is implemented; Android keyboard/shortcut delivery is host-dependent"),
        "omnibox" to ApiCapability("omnibox", CapabilityStatus.PARTIAL, "ExtensionOmniboxAdapter + BrowserScreen", "Keyword, input events, and suggestions are connected to the existing Android address-bar host; exact Chrome provider parity remains partial"),
        "sidePanel" to ApiCapability("sidePanel", CapabilityStatus.PARTIAL, "ExtensionSidePanelAdapter + ExtensionEngineApi", "Options and open() require and route through the existing Android side-panel host; unsupported host surfaces fail explicitly"),
        "management" to ApiCapability("management", CapabilityStatus.PARTIAL, "ExtensionRegistry", "Installed-extension query, enable/disable, and uninstall are local browser operations; Chrome Web Store install/update/runtime permission parity is not complete"),
        "notifications" to ApiCapability("notifications", CapabilityStatus.PARTIAL, "NotificationEngine + NotificationManager", "Basic, image (BigPicture), list (Inbox), and progress Chrome notification templates are posted through Android NotificationManager and awaited before success; interactive button click actions are host-dependent; Android POST_NOTIFICATIONS permission is required"),
        "idle" to ApiCapability("idle", CapabilityStatus.PARTIAL, "ExtensionIdleAdapter + Android PowerManager/KeyguardManager", "queryState reports screen-interactive/lock state only; Chrome-style inactivity based on system-wide user input and setDetectionInterval are unsupported"),
        "tts" to ApiCapability("tts", CapabilityStatus.PARTIAL, "ExtensionTtsAdapter + Android TextToSpeech", "speak/stop/isSpeaking/getVoices use the Android TTS service; pause/resume are explicitly unsupported because Android TextToSpeech has no equivalent pause contract"),
        "search" to ApiCapability("search", CapabilityStatus.PARTIAL, "BrowserCoreServices.search + SearchEngineProvider + PreferenceManager + BrowserDelegate", "Uses the browser's selected search engine and real tab navigation; NEW_WINDOW is explicitly unsupported by the single-Activity WebView host"),
        "topSites" to ApiCapability("topSites", CapabilityStatus.PARTIAL, "ExtensionTopSitesAdapter + HistoryEngine", "Top-site candidates are derived from the canonical history engine; exact Chrome Top Sites ranking/host parity is not guaranteed"),
        "browsingData" to ApiCapability("browsingData", CapabilityStatus.PARTIAL, "HistoryEngine + DownloadEngine + CookieEngine + WebView cache", "remove, removeHistory, removeDownloads, removeCookies, removeCache and settings are backed by canonical browser stores; IndexedDB, localStorage, service workers, form data, passwords and bookmark deletion through browsingData are explicitly unsupported"),
        "system" to ApiCapability("system", CapabilityStatus.FULL, "ExtensionSystemAdapter", "CPU, memory, and storage information"),
        "sessions" to ApiCapability("sessions", CapabilityStatus.PARTIAL, "TabEngineApi + ExtensionSessionJournal", "Recently closed and local restore are durable through the browser tab/session engine; cross-device getDevices synchronization is unavailable"),
        "tabGroups" to ApiCapability("tabGroups", CapabilityStatus.PARTIAL, "TabEngineApi", "Group state exists; full Chrome group semantics and UI are incomplete"),

        // Implemented only as explicit unsupported/partial boundaries.
        "debugger" to ApiCapability("debugger", CapabilityStatus.PARTIAL, "ChromeDebuggerAdapter + ChromeDebuggerSessionManager + ChromeDebuggerCdpTransport", "CDP WebSocket transport is real for supported WebView page targets; Chromium browser targets, extension targets, and full debugger protocol parity are unavailable"),
        "devtools" to ApiCapability("devtools", CapabilityStatus.PARTIAL, "ExtensionDevToolsAdapter + DevToolsExtensionPanelRegistry + TabEngine WebView", "Panel registration and inspected WebView eval/reload/tabId are host-backed; native DevTools panel rendering and full Chromium DevTools protocol parity remain partial"),
        "desktopCapture" to ApiCapability("desktopCapture", CapabilityStatus.UNSUPPORTED, "None", "No MediaProjection consent flow or real desktop/tab stream transport is connected; fake stream IDs are disabled"),
        "identity" to ApiCapability("identity", CapabilityStatus.PARTIAL, "ExtensionIdentityAdapter + WebResourceInterceptionCoordinator", "OAuth2 launchWebAuthFlow with https://<ext-id>.chromiumapp.org/ redirect interception and token extraction"),
        "offscreen" to ApiCapability("offscreen", CapabilityStatus.PARTIAL, "ExtensionOffscreenAdapter", "Hidden synthetic-origin WebView with RuntimeBridge, WebMessageListener, resource interception, and bootstrap injection; full Chrome offscreen lifecycle parity remains Android-bounded"),
        "userScripts" to ApiCapability("userScripts", CapabilityStatus.PARTIAL, "ExtensionUserScriptsAdapter + WebViewUserScriptWorldBridge", "USER_SCRIPT world, worldId, globs, messaging, execute(), getWorldConfigurations(), and resetWorldConfiguration() use the canonical WebView world transport; CSP enforcement remains explicitly unsupported"),
        "privacy" to ApiCapability("privacy", CapabilityStatus.PARTIAL, "ExtensionPrivacyAdapter + WebRtcRuntimeManager", "Implemented preferences are backed by Android/WebView settings; complete Chrome privacy preference surface and platform behavior are not identical"),
        "contentSettings" to ApiCapability("contentSettings", CapabilityStatus.PARTIAL, "ExtensionContentSettingsAdapter + WebView WebSettings + WebChromeClient permission callbacks", "Per-origin JavaScript, images, popups, location, microphone and camera rules are enforced. Cookies, notifications, secondaryPattern, incognito scope and getResourceIdentifiers are explicitly unsupported because Android WebView has no equivalent per-origin host controls for those contracts"),
        "power" to ApiCapability("power", CapabilityStatus.FULL, "ExtensionPowerAdapter", "Android WakeLock-backed requestKeepAwake/releaseKeepAwake with per-extension ownership"),
        "gcm" to ApiCapability("gcm", CapabilityStatus.UNSUPPORTED, "None", "Legacy Google Cloud Messaging API is unsupported"),
        "instanceID" to ApiCapability("instanceID", CapabilityStatus.UNSUPPORTED, "None", "Instance ID API is unsupported"),
        "fontSettings" to ApiCapability("fontSettings", CapabilityStatus.PARTIAL, "ExtensionFontSettingsAdapter + ExtensionFontSettingsRuntime + TabEngineApi + BrowserWebViewController", "Real system-font inventory and global family/default/fixed/minimum sizes are applied to live and newly-created WebViews; per-script font mapping is unsupported because Android WebView exposes global family settings only"),
        "wallpaper" to ApiCapability("wallpaper", CapabilityStatus.UNSUPPORTED, "None", "ChromeOS wallpaper API is unsupported"),
        "proxy" to ApiCapability("proxy", CapabilityStatus.PARTIAL, "ExtensionProxyAdapter + PAC engine + Android proxy controller", "Browser-scoped proxy modes are host-backed; system-wide proxy, all Chromium request paths, and full Chrome proxy auth semantics are not guaranteed by WebView"),
        "vpnProvider" to ApiCapability("vpnProvider", CapabilityStatus.UNSUPPORTED, "None", "ChromeOS VPN provider API is unsupported")
    )

    private val normalizedCapabilities: Map<String, ApiCapability> by lazy {
        capabilities.entries.associate { (key, value) -> key.lowercase() to value }
    }

    fun getCapability(namespace: String): ApiCapability? {
        val normalized = namespace.trim().lowercase()
        return capabilities[namespace] ?: normalizedCapabilities[normalized]
    }

    fun getStatus(namespace: String): CapabilityStatus =
        getCapability(namespace)?.status ?: CapabilityStatus.UNSUPPORTED

    fun isSupported(namespace: String): Boolean =
        getStatus(namespace) != CapabilityStatus.UNSUPPORTED
}
