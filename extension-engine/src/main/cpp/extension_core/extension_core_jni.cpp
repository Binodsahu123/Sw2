#include <jni.h>
#include <cstdint>
#include <sstream>
#include <string>
#include <vector>

#include "isolated_world_manager.h"
#include "main_world_executor.h"
#include "kiwi_crx_stream_parser.h"
#include "kiwi_dnr_matcher.h"
#include "kiwi_proxy_pac_engine.h"
#include "kiwi_alarm_manager.h"
#include "kiwi_web_request_router.h"
#include "kiwi_sockets_engine.h"
#include "kiwi_device_hardware_bridge.h"
#include "kiwi_app_platform_core.h"
#include "kiwi_tabs_navigation_core.h"
#include "kiwi_cookies_browsing_core.h"
#include "kiwi_extension_ui_prefs_core.h"
#include "kiwi_vpn_declarative_core.h"
#include "kiwi_extension_service_core.h"
#include "kiwi_script_injection_engine.h"
#include "kiwi_url_pattern_matcher.h"

namespace {
swift::extension::IsolatedWorldManager g_worlds;
swift::extension::MainWorldExecutor g_main_world_executor;

std::string JString(JNIEnv* env, jstring value) {
    if (!env || !value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    std::string out = chars ? chars : "";
    if (chars) env->ReleaseStringUTFChars(value, chars);
    if (env->ExceptionCheck()) env->ExceptionClear();
    return out;
}

jstring ToJString(JNIEnv* env, const std::string& value) {
    if (!env) return nullptr;
    if (value.empty()) {
        jstring empty = env->NewString(nullptr, 0);
        if (env->ExceptionCheck()) env->ExceptionClear();
        return empty;
    }
    std::vector<jchar> utf16;
    utf16.reserve(value.size());
    const unsigned char* bytes = reinterpret_cast<const unsigned char*>(value.data());
    const size_t len = value.size();
    size_t i = 0;
    while (i < len) {
        uint32_t cp = 0xFFFD;
        unsigned char c = bytes[i];
        if (c < 0x80) {
            cp = c;
            i += 1;
        } else if ((c & 0xE0) == 0xC0 && i + 1 < len && (bytes[i + 1] & 0xC0) == 0x80) {
            uint32_t v = ((c & 0x1F) << 6) | (bytes[i + 1] & 0x3F);
            cp = (v >= 0x80) ? v : 0xFFFD;
            i += 2;
        } else if ((c & 0xF0) == 0xE0 && i + 2 < len &&
                   (bytes[i + 1] & 0xC0) == 0x80 && (bytes[i + 2] & 0xC0) == 0x80) {
            uint32_t v = ((c & 0x0F) << 12) | ((bytes[i + 1] & 0x3F) << 6) | (bytes[i + 2] & 0x3F);
            cp = (v >= 0x800 && (v < 0xD800 || v > 0xDFFF)) ? v : 0xFFFD;
            i += 3;
        } else if ((c & 0xF8) == 0xF0 && i + 3 < len &&
                   (bytes[i + 1] & 0xC0) == 0x80 &&
                   (bytes[i + 2] & 0xC0) == 0x80 &&
                   (bytes[i + 3] & 0xC0) == 0x80) {
            uint32_t v = ((c & 0x07) << 18) | ((bytes[i + 1] & 0x3F) << 12) |
                         ((bytes[i + 2] & 0x3F) << 6) | (bytes[i + 3] & 0x3F);
            cp = (v >= 0x10000 && v <= 0x10FFFF) ? v : 0xFFFD;
            i += 4;
        } else {
            i += 1;
        }
        if (cp <= 0xFFFF) {
            utf16.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            utf16.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            utf16.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
    }
    jstring res = env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
    if (env->ExceptionCheck()) env->ExceptionClear();
    return res;
}

std::vector<std::string> SplitPipeList(const std::string& raw) {
    constexpr size_t kMaxListEntries = 2048;
    std::vector<std::string> out;
    if (raw.empty()) return out;
    size_t start = 0;
    while (start <= raw.size() && out.size() < kMaxListEntries) {
        size_t pos = raw.find('\n', start);
        std::string item = (pos == std::string::npos) ? raw.substr(start) : raw.substr(start, pos - start);
        if (!item.empty()) out.push_back(std::move(item));
        if (pos == std::string::npos) break;
        start = pos + 1;
    }
    return out;
}
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeGetWorldName(
    JNIEnv* env, jobject, jstring ext) {
    try {
        return ToJString(env, g_worlds.WorldNameForExtension(JString(env, ext)));
    } catch (...) {
        return ToJString(env, "");
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeValidateMainWorldScript(
    JNIEnv* env, jobject, jstring code) {
    try {
        return g_main_world_executor.ValidateJavaScript(JString(env, code)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeRegisterExtensionLifecycle(
    JNIEnv* env, jobject, jstring extId, jint manifestVersion, jboolean hasServiceWorker, jboolean enabled) {
    try {
        return swift::extension::KiwiExtensionServiceCore::GetInstance().RegisterOrUpdateExtension(
            JString(env, extId),
            static_cast<int32_t>(manifestVersion),
            hasServiceWorker == JNI_TRUE,
            enabled == JNI_TRUE);
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeDisableExtensionImmediately(
    JNIEnv* env, jobject, jstring extId) {
    try {
        return swift::extension::KiwiExtensionServiceCore::GetInstance().DisableExtensionImmediately(
            JString(env, extId)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeRemoveExtensionImmediately(
    JNIEnv* env, jobject, jstring extId) {
    try {
        return swift::extension::KiwiExtensionServiceCore::GetInstance().RemoveExtensionImmediately(
            JString(env, extId)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeMatchesUrlPattern(
    JNIEnv* env, jobject, jstring pattern, jstring url) {
    try {
        return swift::extension::KiwiUrlPatternMatcher::MatchesPattern(
            JString(env, pattern), JString(env, url)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeInspectPackageFile(
    JNIEnv* env, jobject, jstring filePath) {
    try {
        kiwi_crx_inspect_result_t info{};
        const int ok = kiwi_crx_inspect_file(JString(env, filePath).c_str(), &info);
        std::ostringstream oss;
        oss << "{\"valid\":" << (ok && info.valid ? "true" : "false")
            << ",\"format\":" << static_cast<int>(info.format)
            << ",\"version\":" << info.version
            << ",\"zipOffset\":" << info.zip_offset
            << ",\"archiveSize\":" << info.archive_size
            << "}";
        return ToJString(env, oss.str());
    } catch (...) {
        return ToJString(env, "{\"valid\":false,\"format\":0,\"version\":0,\"zipOffset\":0,\"archiveSize\":0}");
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeRegisterScriptRule(
    JNIEnv* env,
    jobject,
    jstring extId,
    jstring scriptId,
    jstring runAt,
    jstring world,
    jboolean allFrames,
    jboolean matchAboutBlank,
    jboolean cssOnly,
    jstring matchesJoined,
    jstring excludeMatchesJoined,
    jstring includeGlobsJoined,
    jstring excludeGlobsJoined) {
    try {
        swift::extension::KiwiScriptInjectionEngine::GetInstance().RegisterScriptRule(
            JString(env, extId),
            JString(env, scriptId),
            JString(env, runAt),
            JString(env, world),
            allFrames == JNI_TRUE,
            matchAboutBlank == JNI_TRUE,
            cssOnly == JNI_TRUE,
            SplitPipeList(JString(env, matchesJoined)),
            SplitPipeList(JString(env, excludeMatchesJoined)),
            SplitPipeList(JString(env, includeGlobsJoined)),
            SplitPipeList(JString(env, excludeGlobsJoined)));
    } catch (...) {}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeMatchScripts(
    JNIEnv* env,
    jobject,
    jstring url,
    jstring runAt,
    jboolean isMainFrame,
    jint frameWidthPx,
    jint frameHeightPx) {
    try {
        auto ids = swift::extension::KiwiScriptInjectionEngine::GetInstance().MatchScriptIds(
            JString(env, url),
            JString(env, runAt),
            isMainFrame == JNI_TRUE,
            static_cast<int>(frameWidthPx),
            static_cast<int>(frameHeightPx));
        std::string joined;
        for (size_t i = 0; i < ids.size(); ++i) {
            if (i > 0) joined.push_back('\n');
            joined += ids[i];
        }
        return ToJString(env, joined);
    } catch (...) {
        return ToJString(env, "");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeGetCoreStatusJson(
    JNIEnv* env, jobject) {
    try {
        return ToJString(env, swift::extension::KiwiExtensionServiceCore::GetInstance().BuildStatusJson());
    } catch (...) {
        return ToJString(env, "{}");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeParsePacScriptJson(
    JNIEnv* env, jobject, jstring pacData) {
    try {
        return ToJString(env, swift::extension::KiwiProxyPacEngine::ParsePacScriptToJson(JString(env, pacData)));
    } catch (...) {
        return ToJString(env, "{\"proxies\":[],\"bypassRules\":[],\"hasDirectFallback\":false}");
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeMatchesProxyBypassRule(
    JNIEnv* env, jobject, jstring host, jstring rule) {
    try {
        return swift::extension::KiwiProxyPacEngine::MatchesBypassRule(
            JString(env, host), JString(env, rule)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeAlarmCreate(
    JNIEnv* env, jobject, jstring extId, jstring name,
    jboolean hasWhen, jdouble whenMs,
    jboolean hasDelay, jdouble delayMin,
    jboolean hasPeriod, jdouble periodMin,
    jboolean isUnpacked, jdouble nowMs) {
    try {
        swift::extension::KiwiAlarmCreateInfo info;
        info.hasWhen = (hasWhen == JNI_TRUE);
        info.whenMs = static_cast<double>(whenMs);
        info.hasDelayInMinutes = (hasDelay == JNI_TRUE);
        info.delayInMinutes = static_cast<double>(delayMin);
        info.hasPeriodInMinutes = (hasPeriod == JNI_TRUE);
        info.periodInMinutes = static_cast<double>(periodMin);
        return ToJString(env, swift::extension::KiwiAlarmManager::GetInstance().CreateAlarm(
            JString(env, extId), JString(env, name), info, isUnpacked == JNI_TRUE, static_cast<double>(nowMs)));
    } catch (...) {
        return ToJString(env, "{\"ok\":false,\"error\":\"Native alarm create exception\"}");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeAlarmGet(
    JNIEnv* env, jobject, jstring extId, jstring name) {
    try {
        auto rec = swift::extension::KiwiAlarmManager::GetInstance().GetAlarm(
            JString(env, extId), JString(env, name));
        return ToJString(env, rec.has_value() ? rec->ToJson() : "");
    } catch (...) {
        return ToJString(env, "");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeAlarmGetAll(
    JNIEnv* env, jobject, jstring extId) {
    try {
        return ToJString(env, swift::extension::KiwiAlarmManager::GetInstance().ExportExtensionAlarmsJson(
            JString(env, extId)));
    } catch (...) {
        return ToJString(env, "[]");
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeAlarmClear(
    JNIEnv* env, jobject, jstring extId, jstring name) {
    try {
        return swift::extension::KiwiAlarmManager::GetInstance().RemoveAlarm(
            JString(env, extId), JString(env, name)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeAlarmClearAll(
    JNIEnv* env, jobject, jstring extId) {
    try {
        return swift::extension::KiwiAlarmManager::GetInstance().RemoveAllAlarms(
            JString(env, extId)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeAlarmPollDue(
    JNIEnv* env, jobject, jdouble nowMs) {
    try {
        auto fired = swift::extension::KiwiAlarmManager::GetInstance().PollDueAlarms(static_cast<double>(nowMs));
        if (fired.empty()) return ToJString(env, "[]");
        std::ostringstream oss;
        oss << "[";
        for (size_t i = 0; i < fired.size(); ++i) {
            if (i > 0) oss << ",";
            oss << "{\"extensionId\":\"";
            for (char c : fired[i].extensionId) {
                if (c == '"' || c == '\\') oss << '\\';
                oss << c;
            }
            oss << "\",\"alarm\":" << fired[i].alarm.ToJson() << "}";
        }
        oss << "]";
        return ToJString(env, oss.str());
    } catch (...) {
        return ToJString(env, "[]");
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeAlarmNextPollDelayMs(
    JNIEnv*, jobject, jdouble nowMs) {
    try {
        return static_cast<jlong>(
            swift::extension::KiwiAlarmManager::GetInstance().ComputeNextPollDelayMs(static_cast<double>(nowMs)));
    } catch (...) {
        return -1;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeAlarmImportJson(
    JNIEnv* env, jobject, jstring extId, jstring jsonArray, jboolean isUnpacked) {
    try {
        swift::extension::KiwiAlarmManager::GetInstance().ImportExtensionAlarmsJson(
            JString(env, extId), JString(env, jsonArray), isUnpacked == JNI_TRUE);
    } catch (...) {}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeWebRequestAddListener(
    JNIEnv* env, jobject, jstring extId, jstring eventName, jstring listenerId,
    jstring urlsJoined, jstring typesJoined, jint tabId, jint windowId,
    jstring extraSpecsJoined, jlong installOrder) {
    try {
        auto splitLines = [](const std::string& raw) {
            std::vector<std::string> out;
            std::istringstream iss(raw);
            std::string line;
            while (std::getline(iss, line)) {
                if (!line.empty()) out.push_back(line);
            }
            return out;
        };
        swift::extension::KiwiWebRequestFilter filter;
        filter.urls = splitLines(JString(env, urlsJoined));
        filter.types = splitLines(JString(env, typesJoined));
        filter.tabId = static_cast<int32_t>(tabId);
        filter.windowId = static_cast<int32_t>(windowId);
        uint32_t flags = swift::extension::KiwiWebRequestRouter::ParseExtraInfoSpec(
            splitLines(JString(env, extraSpecsJoined)));
        return swift::extension::KiwiWebRequestRouter::GetInstance().AddEventListener(
            JString(env, extId), JString(env, eventName), JString(env, listenerId),
            filter, flags, static_cast<int64_t>(installOrder)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeWebRequestRemoveListener(
    JNIEnv* env, jobject, jstring extId, jstring eventName, jstring listenerId) {
    try {
        swift::extension::KiwiWebRequestRouter::GetInstance().RemoveEventListener(
            JString(env, extId), JString(env, eventName), JString(env, listenerId));
    } catch (...) {}
}

extern "C" JNIEXPORT void JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeWebRequestRemoveAllForExtension(
    JNIEnv* env, jobject, jstring extId) {
    try {
        swift::extension::KiwiWebRequestRouter::GetInstance().RemoveAllForExtension(
            JString(env, extId));
    } catch (...) {}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeWebRequestMatchListenersJson(
    JNIEnv* env, jobject, jstring eventName, jstring url, jstring resourceType,
    jint tabId, jint windowId) {
    try {
        return ToJString(env, swift::extension::KiwiWebRequestRouter::GetInstance().GetMatchingListenersJson(
            JString(env, eventName), JString(env, url), JString(env, resourceType),
            static_cast<int32_t>(tabId), static_cast<int32_t>(windowId)));
    } catch (...) {
        return ToJString(env, "{\"extraInfoSpec\":0,\"listeners\":[]}");
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeDnrMatchesUrlFilter(
    JNIEnv* env, jobject, jstring filter, jstring url, jboolean caseSensitive) {
    try {
        return swift::extension::KiwiDnrMatcher::MatchesUrlFilter(
            JString(env, filter), JString(env, url), caseSensitive == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeDnrIsRegexSupported(
    JNIEnv* env, jobject, jstring regex, jboolean caseSensitive) {
    try {
        return swift::extension::KiwiDnrMatcher::IsRegexSupported(
            JString(env, regex), caseSensitive == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeDnrMatchesRegex(
    JNIEnv* env, jobject, jstring regex, jstring url, jboolean caseSensitive) {
    try {
        return swift::extension::KiwiDnrMatcher::MatchesRegex(
            JString(env, regex), JString(env, url), caseSensitive == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeDnrClearExtension(
    JNIEnv* env, jobject, jstring extId) {
    try {
        swift::extension::KiwiDnrMatcher::GetInstance().ClearExtensionRules(JString(env, extId));
    } catch (...) {}
}

// --- POSIX Sockets & DNS (sockets.tcp / sockets.tcpServer / sockets.udp / socket / dns) ---

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeDnsResolve(
    JNIEnv* env, jobject, jstring hostname) {
    try {
        return ToJString(env, swift::extension::KiwiSocketsEngine::DnsResolveJson(JString(env, hostname)));
    } catch (...) {
        return ToJString(env, "{\"resultCode\":-2}");
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeSocketCreate(
    JNIEnv* env, jobject, jstring extId, jint socketType, jboolean persistent, jstring name, jint bufferSize) {
    try {
        return static_cast<jint>(swift::extension::KiwiSocketsEngine::GetInstance().CreateSocket(
            JString(env, extId),
            static_cast<swift::extension::KiwiSocketType>(socketType),
            persistent == JNI_TRUE,
            JString(env, name),
            static_cast<int32_t>(bufferSize)));
    } catch (...) {
        return -1;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeSocketUpdate(
    JNIEnv* env, jobject, jstring extId, jint socketId,
    jboolean hasPersistent, jboolean persistent,
    jboolean hasName, jstring name,
    jboolean hasBufferSize, jint bufferSize) {
    try {
        return swift::extension::KiwiSocketsEngine::GetInstance().UpdateSocket(
            JString(env, extId), socketId,
            hasPersistent == JNI_TRUE, persistent == JNI_TRUE,
            hasName == JNI_TRUE, JString(env, name),
            hasBufferSize == JNI_TRUE, bufferSize) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeSocketSetPaused(
    JNIEnv* env, jobject, jstring extId, jint socketId, jboolean paused) {
    try {
        return swift::extension::KiwiSocketsEngine::GetInstance().SetPaused(
            JString(env, extId), socketId, paused == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeSocketSetKeepAlive(
    JNIEnv* env, jobject, jstring extId, jint socketId, jboolean enable, jint delaySec) {
    try {
        return swift::extension::KiwiSocketsEngine::GetInstance().SetKeepAlive(
            JString(env, extId), socketId, enable == JNI_TRUE, delaySec);
    } catch (...) {
        return -2;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeSocketSetNoDelay(
    JNIEnv* env, jobject, jstring extId, jint socketId, jboolean noDelay) {
    try {
        return swift::extension::KiwiSocketsEngine::GetInstance().SetNoDelay(
            JString(env, extId), socketId, noDelay == JNI_TRUE);
    } catch (...) {
        return -2;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeTcpConnect(
    JNIEnv* env, jobject, jstring extId, jint socketId, jstring peerAddress, jint peerPort) {
    try {
        return swift::extension::KiwiSocketsEngine::GetInstance().TcpConnect(
            JString(env, extId), socketId, JString(env, peerAddress), peerPort);
    } catch (...) {
        return -2;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeTcpSend(
    JNIEnv* env, jobject, jstring extId, jint socketId, jbyteArray data) {
    try {
        jsize len = data ? env->GetArrayLength(data) : 0;
        std::vector<uint8_t> buf(static_cast<size_t>(len > 0 ? len : 0));
        if (len > 0 && data) {
            env->GetByteArrayRegion(data, 0, len, reinterpret_cast<jbyte*>(buf.data()));
        }
        return ToJString(env, swift::extension::KiwiSocketsEngine::GetInstance().TcpSend(
            JString(env, extId), socketId, buf.data(), buf.size()));
    } catch (...) {
        return ToJString(env, "{\"resultCode\":-2,\"bytesSent\":0}");
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeSocketDisconnect(
    JNIEnv* env, jobject, jstring extId, jint socketId) {
    try {
        return swift::extension::KiwiSocketsEngine::GetInstance().DisconnectSocket(
            JString(env, extId), socketId) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeSocketClose(
    JNIEnv* env, jobject, jstring extId, jint socketId) {
    try {
        return swift::extension::KiwiSocketsEngine::GetInstance().CloseSocket(
            JString(env, extId), socketId) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeTcpServerListen(
    JNIEnv* env, jobject, jstring extId, jint socketId, jstring address, jint port, jint backlog) {
    try {
        return swift::extension::KiwiSocketsEngine::GetInstance().TcpServerListen(
            JString(env, extId), socketId, JString(env, address), port, backlog);
    } catch (...) {
        return -2;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeUdpBind(
    JNIEnv* env, jobject, jstring extId, jint socketId, jstring address, jint port) {
    try {
        return swift::extension::KiwiSocketsEngine::GetInstance().UdpBind(
            JString(env, extId), socketId, JString(env, address), port);
    } catch (...) {
        return -2;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeUdpSend(
    JNIEnv* env, jobject, jstring extId, jint socketId, jbyteArray data, jstring address, jint port) {
    try {
        jsize len = data ? env->GetArrayLength(data) : 0;
        std::vector<uint8_t> buf(static_cast<size_t>(len > 0 ? len : 0));
        if (len > 0 && data) {
            env->GetByteArrayRegion(data, 0, len, reinterpret_cast<jbyte*>(buf.data()));
        }
        return ToJString(env, swift::extension::KiwiSocketsEngine::GetInstance().UdpSend(
            JString(env, extId), socketId, buf.data(), buf.size(), JString(env, address), port));
    } catch (...) {
        return ToJString(env, "{\"resultCode\":-2,\"bytesSent\":0}");
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeUdpControl(
    JNIEnv* env, jobject, jstring extId, jint socketId, jint op, jstring strArg, jint intArg) {
    try {
        auto& eng = swift::extension::KiwiSocketsEngine::GetInstance();
        const std::string ext = JString(env, extId);
        switch (op) {
            case 0: return eng.UdpJoinGroup(ext, socketId, JString(env, strArg));
            case 1: return eng.UdpLeaveGroup(ext, socketId, JString(env, strArg));
            case 2: return eng.UdpSetMulticastTtl(ext, socketId, intArg);
            case 3: return eng.UdpSetMulticastLoopback(ext, socketId, intArg != 0);
            case 4: return eng.UdpSetBroadcast(ext, socketId, intArg != 0);
            default: return -2;
        }
    } catch (...) {
        return -2;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeSocketGetInfo(
    JNIEnv* env, jobject, jstring extId, jint socketId) {
    try {
        return ToJString(env, swift::extension::KiwiSocketsEngine::GetInstance().GetSocketInfoJson(
            JString(env, extId), socketId));
    } catch (...) {
        return ToJString(env, "");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeSocketGetAll(
    JNIEnv* env, jobject, jstring extId, jint socketType) {
    try {
        return ToJString(env, swift::extension::KiwiSocketsEngine::GetInstance().GetSocketsJson(
            JString(env, extId), static_cast<swift::extension::KiwiSocketType>(socketType)));
    } catch (...) {
        return ToJString(env, "[]");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeSocketsPollEvents(
    JNIEnv* env, jobject) {
    try {
        return ToJString(env, swift::extension::KiwiSocketsEngine::GetInstance().PollIncomingEventsJson());
    } catch (...) {
        return ToJString(env, "[]");
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeCleanupExtensionSubsystems(
    JNIEnv* env, jobject, jstring extId) {
    try {
        const std::string ext = JString(env, extId);
        swift::extension::KiwiSocketsEngine::GetInstance().CloseAllForExtension(ext);
        swift::extension::KiwiDeviceHardwareBridge::GetInstance().CloseAllForExtension(ext);
        swift::extension::KiwiAppPlatformCore::GetInstance().ClearExtension(ext);
        swift::extension::KiwiExtensionUiPrefsCore::GetInstance().ClearExtension(ext);
        swift::extension::KiwiVpnDeclarativeCore::GetInstance().ClearExtension(ext);
    } catch (...) {}
}

// --- Hardware & App Platform Native Handle / State Bridges ---

extern "C" JNIEXPORT jint JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeHwOpenHandle(
    JNIEnv* env, jobject, jstring extId, jstring kind, jstring deviceKey, jint bitrate) {
    try {
        return swift::extension::KiwiDeviceHardwareBridge::GetInstance().OpenHandle(
            JString(env, extId), JString(env, kind), JString(env, deviceKey), bitrate);
    } catch (...) {
        return -1;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeHwCloseHandle(
    JNIEnv* env, jobject, jstring extId, jint handleId) {
    try {
        return swift::extension::KiwiDeviceHardwareBridge::GetInstance().CloseHandle(
            JString(env, extId), handleId) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeHwListHandles(
    JNIEnv* env, jobject, jstring extId, jstring kind) {
    try {
        return ToJString(env, swift::extension::KiwiDeviceHardwareBridge::GetInstance().ListHandlesJson(
            JString(env, extId), JString(env, kind)));
    } catch (...) {
        return ToJString(env, "[]");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeAppWindowCreate(
    JNIEnv* env, jobject, jstring extId, jstring winId, jstring url, jint width, jint height) {
    try {
        return ToJString(env, swift::extension::KiwiAppPlatformCore::GetInstance().CreateAppWindow(
            JString(env, extId), JString(env, winId), JString(env, url), width, height));
    } catch (...) {
        return ToJString(env, "{}");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeAppWindowList(
    JNIEnv* env, jobject, jstring extId) {
    try {
        return ToJString(env, swift::extension::KiwiAppPlatformCore::GetInstance().GetAppWindowsJson(
            JString(env, extId)));
    } catch (...) {
        return ToJString(env, "[]");
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeAppWindowClose(
    JNIEnv* env, jobject, jstring extId, jstring winId) {
    try {
        return swift::extension::KiwiAppPlatformCore::GetInstance().CloseAppWindow(
            JString(env, extId), JString(env, winId)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeFsRetain(
    JNIEnv* env, jobject, jstring extId, jstring path) {
    try {
        return ToJString(env, swift::extension::KiwiAppPlatformCore::GetInstance().RetainFileEntry(
            JString(env, extId), JString(env, path)));
    } catch (...) {
        return ToJString(env, "");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeFsRestore(
    JNIEnv* env, jobject, jstring extId, jstring entryId) {
    try {
        return ToJString(env, swift::extension::KiwiAppPlatformCore::GetInstance().RestoreFileEntry(
            JString(env, extId), JString(env, entryId)));
    } catch (...) {
        return ToJString(env, "");
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeCookieDomainMatches(
    JNIEnv* env, jobject, jstring host, jstring domain) {
    try {
        return swift::extension::KiwiCookiesBrowsingCore::CookieDomainMatches(
            JString(env, host), JString(env, domain)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeSanitizeDownloadFilename(
    JNIEnv* env, jobject, jstring rawFilename, jstring fallbackUrl) {
    try {
        return ToJString(env, swift::extension::KiwiCookiesBrowsingCore::SanitizeDownloadFilename(
            JString(env, rawFilename), JString(env, fallbackUrl)));
    } catch (...) {
        return ToJString(env, "download.bin");
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeParseBrowsingDataMask(
    JNIEnv* env, jobject, jstring dataToRemoveJson) {
    try {
        return static_cast<jint>(swift::extension::KiwiCookiesBrowsingCore::ParseBrowsingDataMask(
            JString(env, dataToRemoveJson)));
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeSetActionBadgeText(
    JNIEnv* env, jobject, jstring extId, jstring text) {
    try {
        swift::extension::KiwiExtensionUiPrefsCore::GetInstance().SetActionBadgeText(
            JString(env, extId), JString(env, text));
    } catch (...) {}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeGetActionStateJson(
    JNIEnv* env, jobject, jstring extId) {
    try {
        return ToJString(env, swift::extension::KiwiExtensionUiPrefsCore::GetInstance().GetActionStateJson(
            JString(env, extId)));
    } catch (...) {
        return ToJString(env, "{}");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeVpnCreateConfig(
    JNIEnv* env, jobject, jstring extId, jstring name) {
    try {
        return ToJString(env, swift::extension::KiwiVpnDeclarativeCore::GetInstance().CreateVpnConfig(
            JString(env, extId), JString(env, name)));
    } catch (...) {
        return ToJString(env, "");
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeVpnDestroyConfig(
    JNIEnv* env, jobject, jstring extId, jstring configId) {
    try {
        return swift::extension::KiwiVpnDeclarativeCore::GetInstance().DestroyVpnConfig(
            JString(env, extId), JString(env, configId)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeVpnSetParameters(
    JNIEnv* env, jobject, jstring extId, jstring addressCidr,
    jstring exclusionJoined, jstring inclusionJoined, jstring dnsJoined, jint mtu) {
    try {
        auto splitLines = [](const std::string& raw) {
            std::vector<std::string> out;
            std::istringstream iss(raw);
            std::string line;
            while (std::getline(iss, line)) {
                if (!line.empty()) out.push_back(line);
            }
            return out;
        };
        return ToJString(env, swift::extension::KiwiVpnDeclarativeCore::GetInstance().SetVpnParameters(
            JString(env, extId),
            JString(env, addressCidr),
            splitLines(JString(env, exclusionJoined)),
            splitLines(JString(env, inclusionJoined)),
            splitLines(JString(env, dnsJoined)),
            static_cast<int32_t>(mtu)));
    } catch (...) {
        return ToJString(env, "{\"ok\":false,\"error\":\"Native VPN setParameters exception\"}");
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeVpnNotifyState(
    JNIEnv* env, jobject, jstring extId, jstring state) {
    try {
        return swift::extension::KiwiVpnDeclarativeCore::GetInstance().NotifyVpnState(
            JString(env, extId), JString(env, state)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

jint JNI_OnLoad(JavaVM*, void*) {
    return JNI_VERSION_1_6;
}
