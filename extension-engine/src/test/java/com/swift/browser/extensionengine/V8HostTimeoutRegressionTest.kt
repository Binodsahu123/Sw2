package com.swift.browser.extensionengine

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class V8HostTimeoutRegressionTest {

    @Test
    fun requestTimeoutReportsNonZeroElapsedLatency() {
        val registry = ServiceWorkerRegistry()
        val extId = "timeout_latency_ext"
        val worker = registry.register(extId, "sw.js", isMV3 = true)
        val latch = CountDownLatch(1)
        val recordedReason = AtomicReference<String?>(null)
        val recordedElapsedMs = AtomicLong(-1L)

        registry.onRequestTerminated = { record, reason ->
            recordedReason.set(reason)
            recordedElapsedMs.set((System.currentTimeMillis() - record.createdAt).coerceAtLeast(0L))
            latch.countDown()
        }

        val registered = registry.registerRequest(
            id = extId,
            requestId = "v8_req_latency_1",
            generation = worker.workerGenerationId,
            timeoutMs = 60L,
            owner = "runtime.fetch"
        )
        assertTrue(registered)
        assertTrue("onRequestTerminated should fire on timeout", latch.await(2, TimeUnit.SECONDS))
        assertEquals("REQUEST_TIMEOUT", recordedReason.get())
        assertTrue("Elapsed latency should reflect actual wait (>= 40ms), was ${recordedElapsedMs.get()}", recordedElapsedMs.get() >= 40L)

        registry.clear()
    }

    @Test
    fun bootstrapIncludesStructuredCloneTransactionLifecycleAndFetchAbort() {
        val js = com.swift.browser.extensionv8.V8WorkerBootstrap.buildDefaultBootstrapScript("test_ext_sc")
        assertTrue(js.contains("__orionScEncode"))
        assertTrue(js.contains("__orionScDecode"))
        assertTrue(js.contains("__orionNativeCryptoRandom"))
        assertTrue(js.contains("TransactionInactiveError"))
        assertTrue(js.contains("runtime.fetchAbort"))
    }
}
