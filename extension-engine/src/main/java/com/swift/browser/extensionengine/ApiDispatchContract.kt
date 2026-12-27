package com.swift.browser.extensionengine

import kotlinx.coroutines.TimeoutCancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Canonical API dispatch contract modeled after Chromium/Kiwi's
 * `ExtensionFunctionDispatcher` response tuple:
 * `(SUCCEEDED | FAILED, resultJson, errorMessage)`.
 *
 * Ensures every extension API call across MV3 Service Workers (`V8ServiceWorkerBackend`)
 * and DOM contexts (`RuntimeBridge`) returns clean JSON and Chrome-compatible
 * `chrome.runtime.lastError` messages without leaking raw JVM stack traces.
 */
data class ApiDispatchResult(
    val ok: Boolean,
    val resultJson: String,
    val errorCode: String? = null,
    val errorMessage: String? = null
)

object ApiErrorFormatter {
    fun serializeResult(result: Any?): String {
        return when (result) {
            is JSONObject, is JSONArray -> result.toString()
            null, is Unit, JSONObject.NULL -> "null"
            is String -> JSONObject.quote(result)
            is Number, is Boolean -> result.toString()
            else -> JSONObject.wrap(result)?.toString() ?: "null"
        }
    }

    fun errorCodeFor(throwable: Throwable): String {
        return when (throwable) {
            is SecurityException -> "PERMISSION_DENIED"
            is UnsupportedOperationException -> "NOT_SUPPORTED"
            is IllegalArgumentException -> "INVALID_ARGUMENT"
            is TimeoutCancellationException -> "REQUEST_TIMEOUT"
            else -> "RUNTIME_ERROR"
        }
    }

    /**
     * Converts a host exception into a concise Chrome-compatible error message suitable
     * for `chrome.runtime.lastError.message` (no multi-line stack traces).
     */
    fun toChromeError(apiName: String, throwable: Throwable): String {
        val raw = throwable.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        if (raw.isNotEmpty()) return raw
        return when (throwable) {
            is SecurityException -> "Permission denied for $apiName"
            is UnsupportedOperationException -> "API '$apiName' is not supported on this platform"
            is IllegalArgumentException -> "Invalid arguments for $apiName"
            is TimeoutCancellationException -> "Request timed out for $apiName"
            else -> "Extension API call failed: $apiName"
        }
    }

    fun failure(apiName: String, throwable: Throwable): ApiDispatchResult {
        return ApiDispatchResult(
            ok = false,
            resultJson = "",
            errorCode = errorCodeFor(throwable),
            errorMessage = toChromeError(apiName, throwable)
        )
    }

    fun success(result: Any?): ApiDispatchResult {
        return ApiDispatchResult(
            ok = true,
            resultJson = serializeResult(result)
        )
    }
}

/**
 * Normalizes overloaded Chrome extension API arguments to canonical forms before
 * dispatching to adapters.
 */
object ApiArgNormalizer {
    private val STORAGE_AREAS = setOf("local", "sync", "session", "managed")

    data class StorageRoute(
        val area: String,
        val payloadIndex: Int
    )

    /**
     * Resolves `storage.get([keys])` vs `storage.local.get([keys])` vs `storage.get("local", [keys])`.
     */
    fun resolveStorageRoute(api: String, args: JSONArray): StorageRoute {
        val first = args.opt(0)
        val hasExplicitArea = first is String && first in STORAGE_AREAS
        val areaFromApi = api.removePrefix("storage.")
            .substringBefore('.')
            .takeIf { it in STORAGE_AREAS }
            ?: "local"
        val area = if (hasExplicitArea) first as String else areaFromApi
        val payloadIndex = if (hasExplicitArea) 1 else 0
        return StorageRoute(area = area, payloadIndex = payloadIndex)
    }

    /**
     * Resolves Chrome's overloaded `alarms.create`:
     * - `alarms.create(alarmInfo)` -> `name = ""`, `info = args[0]`
     * - `alarms.create(name, alarmInfo)` -> `name = args[0]`, `info = args[1]`
     */
    data class AlarmCreateArgs(
        val name: String,
        val info: JSONObject
    )

    fun resolveAlarmCreateArgs(args: JSONArray): AlarmCreateArgs {
        val first = args.opt(0)
        return if (first is JSONObject) {
            AlarmCreateArgs(name = "", info = first)
        } else {
            AlarmCreateArgs(
                name = args.optString(0, ""),
                info = args.optJSONObject(1) ?: JSONObject()
            )
        }
    }

    /**
     * Resolves Chrome's `windows.*` populate flag from either `{populate: true}` or a raw boolean.
     */
    fun resolveWindowPopulate(args: JSONArray, index: Int): Boolean {
        return when (val raw = args.opt(index)) {
            is JSONObject -> raw.optBoolean("populate", false)
            is Boolean -> raw
            else -> false
        }
    }

    /**
     * Resolves Chrome's overloaded `tabs.captureVisibleTab([windowId], [options])`.
     */
    data class CaptureTabArgs(
        val windowId: Int,
        val options: JSONObject
    )

    fun resolveCaptureVisibleTabArgs(args: JSONArray): CaptureTabArgs {
        val first = args.opt(0)
        return if (first is JSONObject) {
            CaptureTabArgs(windowId = -1, options = first)
        } else {
            CaptureTabArgs(
                windowId = args.optInt(0, -1),
                options = args.optJSONObject(1) ?: JSONObject()
            )
        }
    }

    /**
     * Resolves Chrome's `scripting.unregisterContentScripts(filter)`:
     * accepts `{ids: [...]}` object or a direct JSONArray of ids.
     */
    fun resolveUnregisterScriptIds(args: JSONArray): JSONArray? {
        return when (val first = args.opt(0)) {
            is JSONArray -> first
            is JSONObject -> first.optJSONArray("ids")
            else -> null
        }
    }

    /**
     * Resolves Chrome's `browsingData.remove(options, dataToRemove)` two-arg form
     * into the single options object expected by `ExtensionBrowsingDataAdapter.remove`.
     * Preserves an already-merged `{ dataToRemove: ... }` object untouched.
     */
    fun resolveBrowsingDataRemoveArgs(args: JSONArray): JSONObject {
        val base = args.optJSONObject(0) ?: JSONObject()
        if (base.has("dataToRemove")) return base
        val dataToRemove = args.optJSONObject(1) ?: return base
        val merged = JSONObject(base.toString())
        merged.put("dataToRemove", dataToRemove)
        return merged
    }

    /**
     * Resolves Chrome's `action.enable([tabId])` / `action.disable([tabId])` argument:
     * accepts either a raw numeric `tabId` or a `{ tabId: ... }` details object.
     */
    fun resolveTabIdDetails(args: JSONArray): JSONObject {
        val first = args.opt(0)
        return when (first) {
            is JSONObject -> first
            is Number -> JSONObject().put("tabId", first.toInt())
            else -> JSONObject()
        }
    }

    /**
     * Normalizes a single string or JSONArray of strings into a clean list.
     */
    fun toStringList(value: Any?): List<String> {
        return when (value) {
            is JSONArray -> buildList(value.length()) {
                for (i in 0 until value.length()) {
                    val item = value.optString(i, "")
                    if (item.isNotBlank()) add(item)
                }
            }
            is String -> if (value.isNotBlank()) listOf(value) else emptyList()
            else -> emptyList()
        }
    }
}
