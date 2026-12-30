package com.swift.browser.extensionengine

import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.swift.browser.notificationengine.NotificationBrowsingContext
import com.swift.browser.notificationengine.showWebNotificationAndAwait
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class ExtensionNotificationsAdapter(
    private val context: Context? = null,
    private val permissionManager: PermissionManager,
    private val registry: ExtensionRegistry,
    private val eventManager: EventManager
) {
    private val activeNotifications = ConcurrentHashMap<String, JSONObject>() // "extId_notifId"
    private val autoIdGenerator = AtomicInteger(1)

    private fun validate(sender: ExtensionSender): ParsedExtension =
        ExtensionSenderAccessValidator.validate(
            sender = sender,
            registry = registry,
            permissionManager = permissionManager,
            apiPermission = "notifications",
            useSecurityException = true
        )

    companion object {
        internal val SUPPORTED_TEMPLATE_TYPES = setOf("basic", "image", "list", "progress")
        private const val MAX_DECODED_IMAGE_BYTES = 2 * 1024 * 1024

        fun cleanupExtensionState(adapter: ExtensionNotificationsAdapter, extensionId: String) {
            adapter.clearAllForExtension(extensionId)
        }
    }

    fun clearAllForExtension(extensionId: String) {
        val prefix = "${extensionId.lowercase().trim()}_"
        val keysToRemove = activeNotifications.keys().toList().filter { it.startsWith(prefix) }
        for (k in keysToRemove) {
            val notifId = k.removePrefix(prefix)
            activeNotifications.remove(k)
            context?.let { ctx ->
                try {
                    val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    val normalizedExtensionId = extensionId.lowercase().trim()
                    val clickUrl = "chrome-extension://$normalizedExtensionId/$notifId"
                    manager?.cancel("chrome-extension://$normalizedExtensionId|$clickUrl", 0)
                } catch (_: Exception) {}
            }
        }
    }

    suspend fun create(sender: ExtensionSender, notificationId: String?, options: JSONObject, delegate: BrowserDelegate? = null): JSONObject {
        val ext = validate(sender)
        val notifId = notificationId?.takeIf { it.isNotBlank() } ?: "notif_${autoIdGenerator.getAndIncrement()}"
        validateNotificationOptions(options)
        val normalized = JSONObject(options.toString())
        val posted = postExtensionNotification(sender, ext, notifId, normalized)
        if (!posted) throw SecurityException("NOTIFICATIONS_SYSTEM_PERMISSION_DENIED")
        activeNotifications["${ext.id}_$notifId"] = normalized
        return JSONObject().put("status", "created").put("notificationId", notifId)
    }

    suspend fun update(sender: ExtensionSender, notificationId: String, options: JSONObject): JSONObject {
        val ext = validate(sender)
        val key = "${ext.id}_$notificationId"
        val existing = activeNotifications[key] ?: return JSONObject().put("updated", false)
        validateNotificationOptions(options, allowPartial = true)
        val merged = JSONObject(existing.toString())
        val keys = options.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            merged.put(k, options.get(k))
        }
        val posted = postExtensionNotification(sender, ext, notificationId, merged)
        if (!posted) throw SecurityException("NOTIFICATIONS_SYSTEM_PERMISSION_DENIED")
        activeNotifications[key] = merged
        return JSONObject().put("updated", true)
    }

    private suspend fun postExtensionNotification(
        sender: ExtensionSender,
        ext: ParsedExtension,
        notifId: String,
        options: JSONObject
    ): Boolean {
        val ctx = context ?: throw IllegalStateException("NOTIFICATIONS_ANDROID_HOST_UNAVAILABLE")
        val type = resolveTemplateType(options)
        val listItems = extractListItems(options)
        val rawTitle = optNonNullString(options, "title")
        val title = rawTitle.ifBlank { ext.name }
        val rawMessage = optNonNullString(options, "message").ifBlank { optNonNullString(options, "body") }
        val message = if (rawMessage.isNotBlank()) rawMessage else listItems.firstOrNull().orEmpty()
        val subText = optNonNullString(options, "contextMessage").takeIf { it.isNotBlank() }
        val progress = if (type == "progress") {
            if (options.has("progress") && !options.isNull("progress")) {
                options.optInt("progress", 0).coerceIn(0, 100)
            } else 0
        } else null
        val priorityOverride = if (options.has("priority") && !options.isNull("priority")) {
            options.optInt("priority", 0).coerceIn(-2, 2)
        } else null
        val silent = options.optBoolean("silent", false)

        val largeIcon = decodeBitmapAsset(ctx, ext, optNonNullString(options, "iconUrl"))
        val bigPicture = if (type == "image") {
            decodeBitmapAsset(ctx, ext, optNonNullString(options, "imageUrl"))
        } else null

        val clickUrl = "chrome-extension://${ext.id}/$notifId"
        return showWebNotificationAndAwait(
            context = ctx,
            websiteUrl = "chrome-extension://${ext.id}",
            websiteName = ext.name,
            title = title,
            body = message,
            clickUrl = clickUrl,
            contextMode = NotificationBrowsingContext(isPrivate = sender.isPrivate),
            // Extension notifications are governed by the extension permission + Android POST_NOTIFICATIONS,
            // not a website notification permission prompt for chrome-extension:// origins.
            requireWebsitePermission = false,
            subText = subText,
            progress = progress,
            listItems = if (type == "list") listItems else emptyList(),
            largeIcon = largeIcon,
            bigPicture = bigPicture,
            priorityOverride = priorityOverride,
            silent = silent
        )
    }

    private fun optNonNullString(obj: JSONObject, key: String): String {
        if (!obj.has(key) || obj.isNull(key)) return ""
        return obj.optString(key, "").trim()
    }

    private fun resolveTemplateType(options: JSONObject): String {
        val raw = optNonNullString(options, "type")
        return if (raw.isEmpty()) "basic" else raw.lowercase()
    }

    private fun extractListItems(options: JSONObject): List<String> {
        val arr = options.optJSONArray("items") ?: return emptyList()
        val lines = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val itemTitle = optNonNullString(item, "title")
            val itemMessage = optNonNullString(item, "message")
            val combined = when {
                itemTitle.isNotBlank() && itemMessage.isNotBlank() -> "$itemTitle: $itemMessage"
                itemTitle.isNotBlank() -> itemTitle
                itemMessage.isNotBlank() -> itemMessage
                else -> ""
            }
            if (combined.isNotBlank()) lines.add(combined)
        }
        return lines
    }

    private suspend fun decodeBitmapAsset(context: Context, ext: ParsedExtension, rawUrl: String): Bitmap? {
        val url = rawUrl.trim()
        if (url.isEmpty()) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                when {
                    url.startsWith("data:image/", ignoreCase = true) -> {
                        val markerIdx = url.indexOf(";base64,", ignoreCase = true)
                        if (markerIdx < 0) return@runCatching null
                        val b64 = url.substring(markerIdx + 8).trim()
                        if (b64.length > MAX_DECODED_IMAGE_BYTES * 2) return@runCatching null
                        val bytes = Base64.decode(b64, Base64.DEFAULT)
                        if (bytes.size > MAX_DECODED_IMAGE_BYTES) return@runCatching null
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }
                    url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) -> null
                    else -> {
                        val extRoot = ExtensionDirectoryResolver.getExtensionDir(context, ext.id, ext.name).canonicalFile
                        val relPath = when {
                            url.startsWith("chrome-extension://${ext.id}/", ignoreCase = true) ->
                                url.substringAfter("chrome-extension://${ext.id}/")
                            url.startsWith("chrome-extension://", ignoreCase = true) || url.contains("://") -> return@runCatching null
                            else -> url.trimStart('/')
                        }.substringBefore('?').substringBefore('#')
                        if (relPath.isBlank()) return@runCatching null
                        val candidate = File(extRoot, relPath).canonicalFile
                        if (!candidate.path.startsWith(extRoot.path + File.separator) || !candidate.isFile) return@runCatching null
                        if (candidate.length() > MAX_DECODED_IMAGE_BYTES) return@runCatching null
                        BitmapFactory.decodeFile(candidate.absolutePath)
                    }
                }
            }.getOrNull()
        }
    }

    private fun validateNotificationOptions(options: JSONObject, allowPartial: Boolean = false) {
        val type = resolveTemplateType(options)
        if (type !in SUPPORTED_TEMPLATE_TYPES) {
            throw UnsupportedOperationException("NOTIFICATIONS_TYPE_UNSUPPORTED: unsupported notification type '$type'")
        }
        val hasTitle = optNonNullString(options, "title").isNotBlank()
        val hasMessage = optNonNullString(options, "message").isNotBlank() || optNonNullString(options, "body").isNotBlank()
        val hasListItems = type == "list" && extractListItems(options).isNotEmpty()
        if (!allowPartial && !hasTitle && !hasMessage && !hasListItems) {
            throw IllegalArgumentException("NOTIFICATIONS_TITLE_OR_MESSAGE_REQUIRED")
        }
    }

    fun clear(sender: ExtensionSender, notificationId: String): JSONObject {
        val ext = validate(sender)
        val key = "${ext.id}_$notificationId"
        val existed = activeNotifications.remove(key) != null

        if (existed) {
            context?.let { ctx ->
                try {
                    val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    val clickUrl = "chrome-extension://${ext.id}/$notificationId"
                    manager?.cancel("chrome-extension://${ext.id}|$clickUrl", 0)
                } catch (_: Exception) {}
            }
            eventManager.triggerEvent("notifications.onClosed", JSONObject().apply {
                put("notificationId", notificationId)
                put("byUser", false)
            })
        }

        return JSONObject().put("cleared", existed)
    }

    fun getAll(sender: ExtensionSender): JSONObject {
        val ext = validate(sender)
        val result = JSONObject()
        val prefix = "${ext.id}_"
        for ((k, notif) in activeNotifications) {
            if (k.startsWith(prefix)) {
                val notifId = k.removePrefix(prefix)
                result.put(notifId, notif)
            }
        }
        return result
    }

    fun triggerClick(extensionId: String, notificationId: String, buttonIndex: Int? = null) {
        val ext = registry.getExtension(extensionId) ?: return
        if (!registry.isExtensionEnabled(extensionId)) return

        if (buttonIndex != null) {
            eventManager.triggerEvent("notifications.onButtonClicked", JSONObject().apply {
                put("notificationId", notificationId)
                put("buttonIndex", buttonIndex)
            })
        } else {
            eventManager.triggerEvent("notifications.onClicked", JSONObject().put("notificationId", notificationId))
        }
    }

    fun getPermissionLevel(sender: ExtensionSender): String {
        validate(sender)
        val ctx = context ?: throw IllegalStateException("NOTIFICATIONS_ANDROID_HOST_UNAVAILABLE")
        val manager = androidx.core.app.NotificationManagerCompat.from(ctx)
        return if (manager.areNotificationsEnabled()) "granted" else "denied"
    }
}
