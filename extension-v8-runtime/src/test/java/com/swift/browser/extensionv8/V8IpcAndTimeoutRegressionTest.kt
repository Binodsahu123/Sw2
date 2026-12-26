package com.swift.browser.extensionv8

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class V8IpcAndTimeoutRegressionTest {

    @Test
    fun smallPayloadStaysInlineAndPreservesMetadata() {
        val context = RuntimeEnvironment.getApplication()
        val raw = "{\"args\":[{\"key\":\"k\",\"value\":\"v\"}]}"
        val encoded = V8IpcPayloadCodec.encode(context, raw, "unit_inline")
        assertFalse(encoded.isFilePath)
        assertEquals(raw, encoded.value)
        assertEquals(raw.length, encoded.payloadChars)
        assertEquals(0L, encoded.spillFileBytes)
        assertEquals(raw, V8IpcPayloadCodec.decode(context, encoded.value, false))
    }

    @Test
    fun largePayloadSpillsAtomicallyRoundTripsAndCleansUpFile() {
        val context = RuntimeEnvironment.getApplication()
        val largeBody = "A".repeat(120 * 1024)
        val raw = "{\"args\":[{\"value\":\"$largeBody\"}]}"
        val encoded = V8IpcPayloadCodec.encode(context, raw, "unit_spill")
        assertTrue(encoded.isFilePath)
        assertEquals(raw.length, encoded.payloadChars)
        assertTrue(encoded.spillFileBytes >= raw.length.toLong())

        val spillFile = File(encoded.value)
        assertTrue("Spill file should exist before decode", spillFile.isFile)
        assertFalse("Temp file should not linger after atomic rename", File(encoded.value.removeSuffix(".dat") + ".tmp").exists())

        val decoded = V8IpcPayloadCodec.decode(context, encoded.value, true)
        assertEquals(raw, decoded)
        assertFalse("Spill file must be deleted after decode", spillFile.exists())
    }

    @Test
    fun largeBundlePayloadRoundTripsCleanly() {
        val context = RuntimeEnvironment.getApplication()
        val largeBody = "B".repeat(130 * 1024)
        val raw = "{\"args\":[{\"value\":\"$largeBody\"}]}"
        val enc = V8IpcPayloadCodec.encodeToBundle(context, raw, "unit_bundle")
        assertTrue(enc.mode == "shm" || enc.mode == "file")
        assertEquals(raw.length, enc.payloadChars)
        val (decoded, mode) = V8IpcPayloadCodec.decodeFromBundle(context, enc.bundle)
        assertEquals(enc.mode, mode)
        assertEquals(raw, decoded)
    }

    @Test
    fun decodeRejectsPathOutsideIpcCacheDir() {
        val context = RuntimeEnvironment.getApplication()
        val externalFile = File(context.cacheDir, "outside_ipc_${System.nanoTime()}.txt")
        externalFile.writeText("secret", Charsets.UTF_8)
        try {
            val decoded = V8IpcPayloadCodec.decode(context, externalFile.absolutePath, true)
            assertEquals("", decoded)
        } finally {
            externalFile.delete()
        }
    }

    @Test
    fun hostApiPoolDoesNotHeadOfLineBlockIndexedDbBehindSlowCall() {
        val extId = "parallel_host_api_ext"
        val genId = 1
        val slowEntered = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)
        val fastCompleted = CountDownLatch(1)

        V8RuntimeBridge.setHostApiHandler(object : V8RuntimeBridge.HostApiHandler {
            override fun onHostApiCall(
                extensionId: String,
                generationId: Int,
                apiName: String,
                requestId: String,
                payloadJson: String
            ) {
                if (extensionId != extId) return
                if (apiName == "runtime.fetch") {
                    slowEntered.countDown()
                    releaseSlow.await(2, TimeUnit.SECONDS)
                } else if (apiName == "indexeddb.put") {
                    fastCompleted.countDown()
                }
            }
        })

        try {
            V8RuntimeBridge.onHostApiCallFromNative(extId, genId, "runtime.fetch", "req_slow_1", "{\"args\":[]}")
            assertTrue("Slow call should enter executor", slowEntered.await(2, TimeUnit.SECONDS))

            V8RuntimeBridge.onHostApiCallFromNative(extId, genId, "indexeddb.put", "req_idb_2", "{\"args\":[]}")
            assertTrue(
                "indexeddb.put must not be blocked behind a stalled runtime.fetch call",
                fastCompleted.await(2, TimeUnit.SECONDS)
            )
        } finally {
            releaseSlow.countDown()
            V8RuntimeBridge.setHostApiHandler(null)
        }
    }
}
