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

    @Test
    fun bootstrapSerializesPayloadBeforeArmingTimeoutAndEmitsStageBreadcrumbs() {
        val js = V8WorkerBootstrap.buildDefaultBootstrapScript("diag_test_ext")
        assertTrue(js.contains("var ancestorSet = (typeof Set === 'function') ? new Set() : null;"))
        assertTrue(js.contains("pending.serializeMs = Math.max(0, Date.now() - serStart);"))
        assertTrue(js.contains("PAYLOAD_TOO_LARGE"))
        assertTrue(js.contains("HOST_CALL_PREP_ERROR"))
        assertTrue(js.contains("HOST_SERIALIZE_SLOW"))
        val serIdx = js.indexOf("pending.payloadBytes = payloadStr.length;")
        val timeoutIdx = js.indexOf("pending.timeoutId = global.setTimeout(")
        assertTrue("payloadBytes must be assigned before setTimeout is armed", serIdx in 1 until timeoutIdx)
    }

    @Test
    fun workerManagerEmitsStructuredRuntimeDiagnosticOnExecutionTimeout() {
        val context = RuntimeEnvironment.getApplication()
        val manager = V8WorkerManager(
            context = context,
            config = V8RuntimeConfig(),
            startupWatchdogTimeoutMs = 2_000L,
            executionWatchdogTimeoutMs = 40L
        )
        val startupLatch = CountDownLatch(1)
        val diagLatch = CountDownLatch(1)
        var capturedStage = ""
        var capturedFile = ""
        var capturedCode = ""
        var capturedLine = -1
        val releaseEventLatch = CountDownLatch(1)
        manager.onRuntimeDiagnostic = { _, _, level, stage, sourceFile, lineNumber, code, _ ->
            if (level == "ERROR" && code == "V8_EXECUTION_TIMEOUT") {
                capturedStage = stage
                capturedFile = sourceFile
                capturedCode = code
                capturedLine = lineNumber
                diagLatch.countDown()
            }
        }
        manager.isBridgeAvailableFn = { true }
        manager.createWorkerFn = { _, _, _, _, _, _, _, _ -> true }
        manager.executeScriptFn = { _, _, _ -> true }
        manager.dispatchEventFn = { _, _, _, _ ->
            releaseEventLatch.await(2, TimeUnit.SECONDS)
            false
        }
        manager.terminateWorkerFn = { _, _ ->
            releaseEventLatch.countDown()
            true
        }
        manager.stopWorkerFn = { _, _ -> true }
        try {
            manager.startWorker(
                extensionId = "ext_diag",
                scriptPath = "sw.js",
                generationId = 1,
                bootstrapScript = "",
                scriptContent = "console.log('ok');",
                onStartupResult = { ok, _ ->
                    if (ok) startupLatch.countDown()
                }
            )
            assertTrue("Worker should start cleanly", startupLatch.await(2, TimeUnit.SECONDS))
            manager.evaluateEvent("ext_diag", 1, "runtime.onMessage", "{}")
            assertTrue("Expected V8_EXECUTION_TIMEOUT runtime diagnostic", diagLatch.await(2, TimeUnit.SECONDS))
            assertEquals("V8_EXECUTION_TIMEOUT", capturedCode)
            assertEquals("V8WorkerManager.kt", capturedFile)
            assertTrue(capturedLine > 0)
            assertTrue(capturedStage.contains("V8_EXECUTION_WATCHDOG"))
        } finally {
            releaseEventLatch.countDown()
            manager.stopWorker("ext_diag")
        }
    }

    @Test
    fun bootstrapPortApiHandlesExternalConnectAndOmitsCallerSender() {
        val script = V8Worker.buildDefaultBootstrapScript(
            extensionId = "ext_port_bootstrap",
            manifestJson = """{"manifest_version":3}"""
        )
        assertTrue(script.contains("function Port(channelId, name, sender)"))
        assertTrue(script.contains("var port = new Port(channelId, name, undefined);"))
        assertTrue(script.contains("var port = new Port(channelId, portName, sender);"))
        assertTrue(script.contains("eventName === 'runtime.onConnectExternal'"))
        assertTrue(script.contains("eventName === 'runtime.onUserScriptConnect'"))
        assertTrue(script.contains("eventName === 'runtime.onMessageExternal'"))
        assertTrue(script.contains("eventName === 'runtime.onUserScriptMessage'"))
        assertTrue(script.contains("eventName === 'port.onMessage' || eventName === 'runtime.portMessage'"))
        assertTrue(script.contains("eventName === 'port.onDisconnect' || eventName === 'runtime.portDisconnect'"))
        assertTrue(script.contains("payload.activeInfo && typeof payload.activeInfo === 'object'"))
        assertTrue(script.contains("new global.DOMException('The operation was aborted.', 'AbortError')"))
        assertTrue(script.contains("this.code = __domExceptionCodes[this.name] || 0;"))
        assertTrue(script.contains("Error.captureStackTrace(this, global.DOMException)"))
        assertTrue(script.contains("global.DOMException.ABORT_ERR = 20;"))
        assertTrue(script.contains("this.onabort = null;"))
        assertTrue(script.contains("if (typeof sig.onabort === 'function')"))
        assertTrue(script.contains("redirect: redirect"))
        assertTrue(script.contains("__callHost('runtime.fetchAbort', [fetchReqId]).catch(function() {});"))
        assertTrue(script.contains("Object.defineProperty(this, '_entries'"))
        assertTrue(script.contains("else if (init instanceof global.URLSearchParams)"))
        assertTrue(script.contains("global.URLSearchParams.prototype[Symbol.iterator]"))
        assertTrue(script.contains("this._searchParams._onChange = function(serialized)"))
        assertTrue(script.contains("function __normalizeUrlPath(pathStr)"))
        assertTrue(script.contains("global.URL.canParse = function(url, base)"))
        assertTrue(script.contains("global.URL.parse = function(url, base)"))
        assertTrue(script.contains("global.URL.prototype.toJSON = function()"))
        assertTrue(script.contains("if (!(this instanceof __PatchedRegExp) && pattern instanceof __OrigRegExp && flags === undefined)"))
        assertTrue(script.contains("__callHost('contextMenus.create', [createProps], cb)"))
    }
}
