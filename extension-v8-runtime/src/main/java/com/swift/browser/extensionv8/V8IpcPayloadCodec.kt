package com.swift.browser.extensionv8

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SharedMemory
import android.system.OsConstants
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Transfers arbitrarily large JS scripts, module blobs, and host-API JSON payloads across
 * Binder IPC without ever hitting Android's 1 MiB Binder transaction buffer limit.
 *
 * - Payloads <= INLINE_THRESHOLD_CHARS travel inline with zero Bundle/memory overhead.
 * - Larger host-API payloads prefer zero-disk SharedMemory (`ashmem`) wrapped inside a Bundle
 *   on Android 8.1+ (API 27+), with automatic fallback to atomic private cache-file spill.
 */
internal object V8IpcPayloadCodec {
    private const val TAG = "V8IpcPayloadCodec"
    internal const val INLINE_THRESHOLD_CHARS = 96 * 1024
    private const val SLOW_IO_WARN_MS = 100L
    private const val IPC_DIR_NAME = "orion_v8_ipc"

    private const val KEY_MODE = "mode"
    private const val KEY_VALUE = "value"
    private const val KEY_SHM = "shm"
    private const val KEY_BYTE_LEN = "byteLen"
    private const val KEY_CHARS = "chars"
    private const val MODE_INLINE = "inline"
    private const val MODE_SHM = "shm"
    private const val MODE_FILE = "file"

    data class EncodedPayload(
        val value: String,
        val isFilePath: Boolean,
        val payloadChars: Int = value.length,
        val encodeMs: Long = 0L,
        val spillFileBytes: Long = 0L
    )

    data class EncodedBundlePayload(
        val bundle: Bundle,
        val mode: String,
        val payloadChars: Int,
        val payloadBytes: Int,
        val encodeMs: Long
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

    /**
     * Encodes any payload into a Binder-safe [Bundle], using zero-disk [SharedMemory]
     * on Android 8.1+ when the payload exceeds [INLINE_THRESHOLD_CHARS] and falling back
     * seamlessly to atomic file spill if SharedMemory is unavailable.
     */
    fun encodeToBundle(context: Context, raw: String, tag: String): EncodedBundlePayload {
        if (raw.length <= INLINE_THRESHOLD_CHARS) {
            val bundle = Bundle().apply {
                putString(KEY_MODE, MODE_INLINE)
                putString(KEY_VALUE, raw)
                putInt(KEY_CHARS, raw.length)
            }
            return EncodedBundlePayload(bundle, MODE_INLINE, raw.length, raw.length, 0L)
        }
        val startedAt = System.nanoTime()
        val utf8Bytes = raw.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && utf8Bytes.isNotEmpty()) {
            val shmBundle = runCatching {
                SharedMemoryTransport.writeToBundle(tag, utf8Bytes, raw.length)
            }.getOrNull()
            if (shmBundle != null) {
                val encodeMs = (System.nanoTime() - startedAt) / 1_000_000L
                if (encodeMs >= SLOW_IO_WARN_MS) {
                    Log.w(TAG, "IPC_SHM_SLOW tag=$tag chars=${raw.length} bytes=${utf8Bytes.size} encodeMs=$encodeMs")
                }
                return EncodedBundlePayload(shmBundle, MODE_SHM, raw.length, utf8Bytes.size, encodeMs)
            }
        }
        val fallback = encode(context, raw, tag)
        val fileBundle = Bundle().apply {
            putString(KEY_MODE, if (fallback.isFilePath) MODE_FILE else MODE_INLINE)
            putString(KEY_VALUE, fallback.value)
            putInt(KEY_CHARS, fallback.payloadChars)
        }
        val mode = if (fallback.isFilePath) MODE_FILE else MODE_INLINE
        return EncodedBundlePayload(fileBundle, mode, fallback.payloadChars, fallback.spillFileBytes.toInt(), fallback.encodeMs)
    }

    fun decodeFromBundle(context: Context, bundle: Bundle?): Pair<String, String> {
        if (bundle == null) return "" to MODE_INLINE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            bundle.classLoader = SharedMemory::class.java.classLoader
        } else {
            bundle.classLoader = V8IpcPayloadCodec::class.java.classLoader
        }
        val mode = bundle.getString(KEY_MODE, MODE_INLINE)
        return when (mode) {
            MODE_SHM -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    val decoded = SharedMemoryTransport.readFromBundleAndClose(bundle)
                    decoded to MODE_SHM
                } else {
                    "" to MODE_SHM
                }
            }
            MODE_FILE -> decode(context, bundle.getString(KEY_VALUE), isFilePath = true) to MODE_FILE
            else -> bundle.getString(KEY_VALUE).orEmpty() to MODE_INLINE
        }
    }

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    private object SharedMemoryTransport {
        fun writeToBundle(tag: String, bytes: ByteArray, chars: Int): Bundle {
            val safeName = "orion_${tag}_${System.nanoTime()}"
            val shm = SharedMemory.create(safeName, bytes.size)
            var mapping: ByteBuffer? = null
            try {
                mapping = shm.mapReadWrite()
                mapping.put(bytes)
                shm.setProtect(OsConstants.PROT_READ)
            } catch (err: Throwable) {
                if (mapping != null) runCatching { SharedMemory.unmap(mapping) }
                runCatching { shm.close() }
                throw err
            }
            runCatching { SharedMemory.unmap(mapping) }
            return Bundle().apply {
                putString(KEY_MODE, MODE_SHM)
                putParcelable(KEY_SHM, shm)
                putInt(KEY_BYTE_LEN, bytes.size)
                putInt(KEY_CHARS, chars)
            }
        }

        fun readFromBundleAndClose(bundle: Bundle): String {
            @Suppress("DEPRECATION")
            val shm = bundle.getParcelable<SharedMemory>(KEY_SHM) ?: return ""
            val byteLen = bundle.getInt(KEY_BYTE_LEN, shm.size).coerceIn(0, shm.size)
            var mapping: ByteBuffer? = null
            return try {
                if (byteLen == 0) return ""
                mapping = shm.mapReadOnly()
                val bytes = ByteArray(byteLen)
                mapping.get(bytes)
                String(bytes, Charsets.UTF_8)
            } finally {
                if (mapping != null) runCatching { SharedMemory.unmap(mapping) }
                runCatching { shm.close() }
            }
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
