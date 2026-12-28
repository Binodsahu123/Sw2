# Swift Browser — 3-Layer Desktop-Parity Extension & Rust Engine Architecture Plan

**Date:** 2026-12-28  
**Language:** Hinglish + Technical Reference  
**Status:** Researched Architecture Blueprint & Phased Execution Plan

---

## 1. Sabse Bada Sawal: Desktop (Kiwi Browser) Jaisa System Android Me Kaise Banega?

Android par extension-capable browser banane ke **sirf 2 real architectural approaches** hote hain:

| Approach | Kaise Kaam Karta Hai | Fayde (Pros) | Seemayein / Cost (Cons) |
| :--- | :--- | :--- | :--- |
| **Option A: Full Chromium C++ Fork (Asli Kiwi / Cromite Model)** | Android System `WebView` use **nahi** hota. Poora upstream Chromium C++ source (`//chrome/browser/extensions`, Blink, V8, `NetworkService`) GN + Ninja se compile karke `libchrome.so` banta hai. | **100% Desktop Parity**: Real C++ `webRequest` redirects/headers, native DNR, DevTools, background/SW isolation sab Chromium ke andar native milta hai. | Compile ke liye **100+ GB disk**, server-grade RAM, ghanton ka build time, **200–230+ MB APK size** per ABI, aur har Chrome security bump par hazaron C++ patch conflicts merge karne padte hain. |
| **Option B: 3-Layer Hybrid Architecture (SwiftBrowser Model)** | Rendering OS ke **Android System WebView** (`androidx.webkit:webkit:1.17.0`) se hoti hai, Service Workers alag **`:v8worker` (V8 14.9)** process me chalte hain, heavy adblocking **Rust (`adblock-rust`)** me chalti hai, aur matchers **C++17 (`libswift_extension_core.so`)** me. | Chhota APK (~94 MB), WebView security updates OS/Play Store se automatic milte hain, aur buggie extension JS `:v8worker` me isolate rehta hai (tabs crash nahi hote). | Stock Android `WebView` ek **black box** hai: `shouldInterceptRequest` sirf initial URL par chalta hai (**HTTP 301/302 redirect hops nahi aate**, `POST` body modify nahi hoti, live response headers mutate karne ke liye Chromium `NetworkService` hook nahi milta). |

---

## 2. Pehle Wala 3-Layer System Poora Kyun Nahi Bana? (Real Codebase Root Causes)

1. **Dual-Engine Takrav (`:extension-engine` vs `:kiwi-extension-engine`):**
   - `KIWI_EXTENSION_MASTER_PLAN.md` (2026-12-18) me shart rakhi gayi thi ki purane `:extension-engine` aur `:extension-v8-runtime` ko ek line bhi nahi chhua jayega, balki naya `:kiwi-extension-engine` bana kar WebView + V8 + Rust ko joda jayega.
   - Kyunki poora browser (tabs, cookies, storage, bookmarks, history, proxy) pehle se `:extension-engine` se juda tha, do parallel engines ke hooks aapas me takrane lage (`BrowserWebViewController.kt` me Kiwi `shouldInterceptRequest` comment karna pada) aur aakhir me `settings.gradle.kts` me `:kiwi-extension-engine` ko deactivate (`comment out`) kar diya gaya.
2. **Android WebView Ki C++ Hooks Ki Kami:**
   - Desktop Chromium jaisi single thin C++ pipeline na milne ki wajah se `:extension-engine` me Kotlin adapters aur `V8WorkerBootstrap.kt` me JS shims ka ek bada layer ban gaya. Jab in adapters me Chrome parity gaps reh jaate hain (jaise `runtime.onMessage` `sender.url`, `contextMenus`, `scripting`, `StorageManager`), to bade extensions fail hote hain.
3. **Extension DNR Me Rust Partial Offload:**
   - Browser ka apna **Brave AdBlock** (`AdBlockWebViewHook` via `WebResourceInterceptionCoordinator` Step 2.5) seedhe `BraveAdBlockEngine` (`libadblock_rust_jni.so`) se chalta hai.
   - Magar **Chrome Extensions** Step 3 par `ExtensionWebRequestAdapter` -> `ExtensionDnrAdapter` -> `ExtensionRustDnrAccelerator` se guzarte hain. Yeh accelerator sirf eligible simple `block` rules ko plain ABP text bana kar Rust me compile karta hai; **12 MiB text cap**, **82% heap memory pressure**, ya **30,000 static rules budget** cross hote hi (ya `allow`/`regexFilter`/`domains`/`modifyHeaders`/`redirect` rules par) Kotlin fallback me chala jaata hai.

---

## 3. Kya Rust Engine (`adblock-rust`) Jodna Sahi Hai?

**Haan, 100% sahi aur zaroori hai** — aur `:adblock-rust-engine` (`adblock-rust` + `BraveAdBlockNativeBridge`) repo me pehle se maujood hai:

- **Memory & Speed (Verified `adblock-rust` Architecture):** FlatBuffers **zero-copy `.dat` binary serialization** ki wajah se heap par lakhs Kotlin/JS objects nahi bante (Brave ke data ke mutabik **~75% kam RAM / 45+ MB bachat**), CPU cache-aligned microsecond matching hoti hai, aur `RwLock` multi-threaded WebView IO threads par lock contention hatata hai.
- **Sahi Zimmedari Division:**
  - **Rust (`:adblock-rust-engine`) kya kare:** Large adblock filter lists (`.dat`), cosmetic CSS selectors, scriptlets, `$popup`/`$redirect`, aur extension DNR static `block` filters (serialized `.dat` cache ke saath).
  - **V8 + Kotlin + WebView kya kare:** Saari `chrome.*` extension APIs (`runtime`, `storage`, `tabs`, `scripting`, `contextMenus`, `proxy`, `webRequest`), `fetch`/`IndexedDB`/`SubtleCrypto`, aur DNR priority/redirect/header rules. (AdBlock ke `errorCount: 198` me aaye crashes Rust ke nahi, balki `:v8worker` ↔ `:extension-engine` API contracts ke bugs hain!)

---

## 4. Target Clean 3-Layer Architecture

```text
┌──────────────────────────────────────────────────────────────────────────────┐
│ LAYER 1: NETWORK, ADBLOCK & RENDERING (`:browser-engine` + `:adblock-rust-engine`)
│  • Android System WebView (`androidx.webkit:webkit:1.17.0`)                  │
│  • `WebResourceInterceptionCoordinator`:                                     │
│      - Extension virtual origins (`chrome-extension://`, synthetic HTTPS)    │
│      - Step 2.5: BraveAdBlockEngine (precompiled FlatBuffers `.dat` in Rust) │
│      - Step 3  : Extension DNR & WebRequest (Rust `.dat` + C++/Kotlin exact) │
│  • `Profile.addCustomHeader` (stable `androidx.webkit` >= 1.15.0) for static │
│    Chromium-layer header injection without OkHttp proxying                   │
├──────────────────────────────────────────────────────────────────────────────┤
│ LAYER 2: ISOLATED SERVICE WORKER RUNTIME (`:extension-v8-runtime` :v8worker)│
│  • Per-extension V8 14.9 Isolate in isolated `:v8worker` process            │
│  • Full Chrome `chrome.*` & Web Platform parity (`URL`, `URLSearchParams`,   │
│    `fetch`, `AbortController`, `Storage`, `IndexedDB`, `MessageSender`)      │
│  • Binder AIDL async bridge (`ExtensionJsBridgeRouter`, `V8ServiceWorkerBackend`)
├──────────────────────────────────────────────────────────────────────────────┤
│ LAYER 3: EXTENSION UI, CONTENT WORLDS & NATIVE C++ CORE                      │
│  • Popup / Options / SidePanel / Offscreen (`ExtensionOffscreenAdapter`)     │
│  • `WebViewCanonicalFrameBridge` + `WebViewExtensionWorldBridge` (`ISOLATED` │
│    & `MAIN` world content script + CSS injection via `addDocumentStartJS`)   │
│  • `libswift_extension_core.so` (C++17 `kiwi_url_pattern_matcher`,           │
│    `kiwi_dnr_matcher`, `kiwi_proxy_pac_engine`, `kiwi_script_injection_engine`)
└──────────────────────────────────────────────────────────────────────────────┘
```

---

## 5. Phased Implementation Plan (Codebase Roadmap & Implementation Status)

### Phase 1 — Immediate Runtime Parity Fixes (`0a17284`, Implemented)
- [x] **Fix `runtime.onMessage` `MessageSender` parity (`V8ServiceWorkerBackend` + `ExtensionMessageRouter` + `ContentScriptManager` + `RuntimeBridge` + UI/content senders):** Populate full Chrome `MessageSender` (`id`, `url`, `origin`, `frameId`, `documentId`, `contextType`, `tab: { id, url, windowId }`).
- [x] **Fix `contextMenus.create` across Service Worker restarts (`ExtensionContextMenusAdapter` + `V8WorkerBootstrap`):** Synchronously return menu ID, suppress duplicate-ID unhandled promise rejections when no callback is provided, and replace stale-generation entries across SW restarts (`generation > 1`).
- [x] **Fix `URL`, `URLSearchParams`, `RegExp(rx)` & `scripting.removeCSS` (`V8WorkerBootstrap` + `ExtensionScriptingAdapter`):** Path normalization (`//host`, relative `.`/`..`, query/hash inheritance, `toJSON`/`canParse`/`parse`), non-`new` `RegExp(rx)` identity, and graceful no-op `removeCSS` on navigated/untracked tabs.

### Phase 2 — Upgrade Extension DNR to True Rust `.dat` FlatBuffers Cache & C++ Pattern Acceleration (Implemented)
- [x] Stream offloaded ABP static `block` filters into a SHA-256 cache digest and byte-budget check BEFORE allocating multi-MB filter strings in `ExtensionRustDnrAccelerator`.
- [x] Persist serialized FlatBuffers `.dat` snapshots (`BraveAdBlockNativeBridge.nativeSerializeEngine`) into `ExtensionDnrRuleStore.rustDatCacheDir()` (`orion_rust_dnr_dat_v1`) and load directly on subsequent builds/restarts via `nativeCreateEngineFromDat` with automatic corrupt-file recovery and 3-file LRU pruning.
- [x] Upgrade C++ `KiwiDnrMatcher` (`libswift_extension_core.so`) with bounded compiled `std::regex` caching (`MatchesRegex`, `SetExtensionRules`) and close the fallback gap when `CompiledDnrRule.compiledRegex == null` in `ExtensionDnrAdapter`.

### Phase 3 — Native WebView Header Injection (`androidx.webkit:1.17.0` `CustomHeader`, Implemented)
- [x] Add `ExtensionWebViewCustomHeaderSync` converting enabled static/origin-scoped DNR `modifyHeaders` (`requestHeaders` `set`/`append`) into Chromium `CustomHeader` objects on active normal & private WebView `Profile` instances (`Profile.addCustomHeader` / `clearCustomHeader` guarded by `MULTI_PROFILE` & `CUSTOM_REQUEST_HEADERS`).
- [x] Enforce `ExtensionPermissionAdapter` host permissions, `isAllowedInPrivate` session isolation (`BrowserWebViewController` + `ExtensionEngineImpl.setAllowedInPrivate`), DNR priority precedence, and clean header revocation on extension disable/uninstall.
- **Honest Caveat:** Stock Android `WebView` (`webkit:1.17.0`) supports static origin-scoped request header injection; per-request conditional/response header mutations and `remove` operations continue running in `:v8worker` `fetch`, while arbitrary HTTP `3xx` subresource redirects remain a stock Android `WebView` boundary.

### Phase 4 — Single Authoritative Engine Cleanup (Implemented)
- [x] Remove dormant commented `:kiwi-extension-engine` build/dependency/bridge/UI hooks from `settings.gradle.kts`, `browser-engine/build.gradle.kts`, `BrowserWebViewController.kt`, `BrowserNavigationEngine.kt`, and `BrowserScreen.kt` so `:extension-engine` + `:extension-v8-runtime` + `:adblock-rust-engine` form the single active runtime path (preserving `kiwi-extension-engine/` source files dormant on disk untouched).
- [x] Update `ExtensionCapabilityMatrix` (`declarativeNetRequest`) and verify all phases with `ThreeLayerRustAndWebViewHeaderTest`.
