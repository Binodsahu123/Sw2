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

## 5. Phased Implementation Plan (Codebase Roadmap)

### Phase 1 — Immediate Runtime Parity Fixes (`:extension-engine` + `:extension-v8-runtime` ONLY)
*(Unblocking AdBlock — block ads across the web & MV3 extensions right now without breaking unrelated modules)*
1. **Fix `runtime.onMessage` `MessageSender` parity (`V8ServiceWorkerBackend` + `ExtensionMessageRouter` + UI/content senders):**
   - Override `onStructuredMessageReceived(sender: ExtensionSender, ...)` in `V8ServiceWorkerBackend` and populate complete Chrome `MessageSender` fields: `id`, `url`, `origin`, `frameId`, `documentId`, `contextType`, and `tab` (`id`, `url`, `windowId`).
   - Fixes AdBlock's `TypeError: Invalid URL:` (`getSenderOrigin`) and `Cannot read properties of undefined (reading 'startsWith')` (`isTrustedSender`).
2. **Fix `contextMenus.create` across Service Worker restarts (`ExtensionContextMenusAdapter` + bootstrap):**
   - Handle SW lifecycle restarts / duplicate IDs cleanly per Chrome semantics so background restart (`generation=2`) does not crash extension initialization with `CONTEXT_MENU_DUPLICATE_ID`.
3. **Fix `scripting.removeCSS` / `scripting.insertCSS` Chrome parity (`ExtensionScriptingAdapter`):**
   - Treat `removeCSS` on non-tracked/navigated tabs cleanly (Chrome resolves instead of crashing extension pipelines) and handle empty CSS/element-hiding edge cases safely without breaking explicit invalid-input tests.
4. **Trace & fix `RemoteConfigSchema` / `[ipm]: No remote configuration` (`abp-background.js:93703`):**
   - Audit `URL`, JSON Schema / AJV compatibility, `chrome.storage`, and local resource `fetch` paths so AdBlock initializes IPM & remote config schema cleanly.

### Phase 2 — Upgrade Extension DNR to True Rust `.dat` FlatBuffers Cache
*(Separate step after Phase 1 verification)*
- Replace repeated plain-text `nativeCreateEngineFromLists` rebuilds + 12 MiB string buffer in `ExtensionRustDnrAccelerator` with **install-time compilation + `nativeSerializeEngine` cached `.dat` files** loaded via `nativeCreateEngineFromDat`.
- Expand offloaded static rule support and pair `libswift_extension_core.so` (`kiwi_dnr_matcher.cpp`) for non-ABP rules (`allow`, `redirect`, `regexFilter`) to minimize Kotlin GC pressure.

### Phase 3 — Native WebView Header Injection (`androidx.webkit:1.17.0`)
*(Touches `:browser-engine` — only when approved for Phase 3)*
- Wire static DNR `modifyHeaders` rules via `Profile.addCustomHeader` (available in `androidx.webkit` >= 1.15.0; current repo uses `1.17.0`) directly inside Chromium's network pipeline without OkHttp proxying.
- **Honest Caveat:** Dynamic per-request header modification on WebView traffic depends on newer `androidx.webkit` experimental APIs (`addHeaderInterceptor` in `1.19.0-alpha+`), and arbitrary HTTP `3xx` subresource redirects remain a stock Android `WebView` limitation unless building custom Chromium (Option A).

### Phase 4 — Single Authoritative Engine Cleanup
- Consolidate or cleanly remove dormant `:kiwi-extension-engine` references once all tests & real-device E2E checks (AdBlock, uBlock Origin Lite, Urban VPN Proxy) pass on the unified pipeline.
