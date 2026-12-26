package com.swift.browser.extensionv8

import android.content.Context
import android.util.Log
import java.io.File
import java.util.UUID

/**
 * Transfers arbitrarily large JS scripts, module blobs, and host-API JSON payloads across
 * Binder IPC without ever hitting Android's 1 MiB Binder transaction buffer limit.
 * Payloads <= INLINE_THRESHOLD_CHARS travel inline; larger payloads spill to a private
 * app-cache file shared by UID between the main process and :v8worker, then get deleted on read.
 */
internal object V8IpcPayloadCodec {
    private const val TAG = "V8IpcPayloadCodec"
    private const val INLINE_THRESHOLD_CHARS = 96 * 1024
    private const val SLOW_IO_WARN_MS = 100L
    private const val IPC_DIR_NAME = "orion_v8_ipc"

    data class EncodedPayload(
        val value: String,
        val isFilePath: Boolean,
        val payloadChars: Int = value.length,
        val encodeMs: Long = 0L,
        val spillFileBytes: Long = 0L
    )

    private fun ipcDir(context: Context): File {
        val dir = File(context.applicationContext.cacheDir, IPC_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun encode(context: Context, raw: String, tag: String): EncodedPayload {
        if (raw.length <= INLINE_THRESHOLD_CHARS) {
            return EncodedPayload(raw, false, payloadChars = raw.length, encodeMs = 0L, spillFileBytes = 0L)
        }
        val startedAt = System.nanoTime()
        val dir = ipcDir(context)
        val uniqueName = "${tag}_${System.nanoTime()}_${UUID.randomUUID()}"
        val tempFile = File(dir, "$uniqueName.tmp")
        val targetFile = File(dir, "$uniqueName.dat")
        try {
            tempFile.bufferedWriter(Charsets.UTF_8, 32 * 1024).use { writer ->
                writer.write(raw)
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                runCatching { tempFile.delete() }
            }
        } catch (err: Throwable) {
            runCatching { tempFile.delete() }
            runCatching { targetFile.delete() }
            throw err
        }
        val encodeMs = (System.nanoTime() - startedAt) / 1_000_000L
        val fileBytes = targetFile.length()
        if (encodeMs >= SLOW_IO_WARN_MS) {
            Log.w(TAG, "IPC_SPILL_SLOW tag=$tag chars=${raw.length} fileBytes=$fileBytes encodeMs=$encodeMs")
        } else {
            Log.d(TAG, "IPC_SPILL tag=$tag chars=${raw.length} fileBytes=$fileBytes encodeMs=$encodeMs")
        }
        return EncodedPayload(
            value = targetFile.absolutePath,
            isFilePath = true,
            payloadChars = raw.length,
            encodeMs = encodeMs,
            spillFileBytes = fileBytes
        )
    }

    fun decode(context: Context, value: String?, isFilePath: Boolean): String {
        val raw = value.orEmpty()
        if (!isFilePath || raw.isBlank()) return raw
        val startedAt = System.nanoTime()
        val file = File(raw)
        val allowedRoot = ipcDir(context).canonicalFile.path.trimEnd(File.separatorChar) + File.separator
        val targetPath = runCatching { file.canonicalFile.path }.getOrDefault("")
        if (!targetPath.startsWith(allowedRoot)) {
            Log.w(TAG, "IPC_DECODE_REJECTED_PATH path=$raw")
            return ""
        }
        val fileBytes = if (file.isFile) file.length() else 0L
        return try {
            val content = if (file.isFile) {
                file.bufferedReader(Charsets.UTF_8, 32 * 1024).use { it.readText() }
            } else {
                ""
            }
            val decodeMs = (System.nanoTime() - startedAt) / 1_000_000L
            if (decodeMs >= SLOW_IO_WARN_MS) {
                Log.w(TAG, "IPC_READ_SLOW fileBytes=$fileBytes chars=${content.length} decodeMs=$decodeMs")
            }
            content
        } finally {
            runCatching { file.delete() }
        }
    }

    fun cleanupStaleFiles(context: Context, maxAgeMs: Long = 10 * 60 * 1000L) {
        val dir = File(context.applicationContext.cacheDir, IPC_DIR_NAME)
        if (!dir.isDirectory) return
        val cutoff = System.currentTimeMillis() - maxAgeMs
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.lastModified() < cutoff) {
                runCatching { f.delete() }
            }
        }
    }
}
