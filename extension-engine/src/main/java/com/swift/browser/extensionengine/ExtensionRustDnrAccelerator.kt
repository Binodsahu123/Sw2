package com.swift.browser.extensionengine

import com.swift.browser.adblockrustengine.nativebridge.BraveAdBlockNativeBridge
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Offloads eligible Chrome Declarative Net Request (DNR) `block` rules to Brave's
 * native Rust `adblock-rust` engine (`BraveAdBlockNativeBridge`) while preserving
 * 100% Chrome DNR semantics and host-JVM unit-test compatibility.
 *
 * When the Rust engine confirms NO offloaded block rule matches a request (`null` result),
 * `ExtensionDnrAdapter` skips evaluating tens of thousands of offloaded static `block` rules
 * in Kotlin and evaluates only non-offloaded rules (`allow`, `redirect`, `modifyHeaders`,
 * `regexFilter`, `domains`, `requestMethods`, etc.). Whenever Rust reports a potential block,
 * Kotlin runs exact priority/allow/host-permission/matchedRulesHistory resolution.
 */
class ExtensionRustDnrAccelerator(
    private val isNativeBridgeLoaded: () -> Boolean = { BraveAdBlockNativeBridge.isLoaded },
    private val createEngine: (Array<String>) -> Long = { lists ->
        BraveAdBlockNativeBridge.nativeCreateEngineFromLists(lists, null, true)
    },
    private val checkRequest: (Long, String, String, String, String) -> Array<String>? = { handle, url, sourceUrl, reqType, method ->
        BraveAdBlockNativeBridge.nativeCheckNetworkRequest(handle, url, sourceUrl, reqType, method)
    },
    private val destroyEngine: (Long) -> Unit = { handle ->
        BraveAdBlockNativeBridge.nativeDestroyEngine(handle)
    },
    private val isUnderSevereMemoryPressure: () -> Boolean = { defaultMemoryPressureCheck() },
    private val maxOffloadedPayloadBytes: Int = DEFAULT_MAX_OFFLOADED_PAYLOAD_BYTES,
    private val onEngineReady: (() -> Unit)? = null,
    private val createEngineFromDat: (ByteArray) -> Long = { datBytes ->
        BraveAdBlockNativeBridge.nativeCreateEngineFromDat(datBytes, null)
    },
    private val serializeEngine: (Long) -> ByteArray? = { handle ->
        BraveAdBlockNativeBridge.nativeSerializeEngine(handle)
    },
    private val datCacheDir: File? = null
) {
    private data class EngineState(
        val generationKey: Long,
        val handle: Long,
        val coveredExtensions: Set<String>
    )

    private val scope = CoroutineScope(
        Dispatchers.Default + SupervisorJob() + CoroutineExceptionHandler { _, t ->
            android.util.Log.e("ExtensionRustDnr", "Uncaught coroutine exception in DNR accelerator", t)
        }
    )
    private val rebuildLock = Any()
    /**
     * Guards dereferencing vs retiring/destroying native Rust `adblock-rust` handles.
     * WebView IO threads hold `handleLock.read` during `checkRequest(...)`, while rebuild/teardown
     * acquires `handleLock.write` only to swap `activeState`. Once `handleLock.write` completes,
     * no reader can hold or ever obtain the previous handle, preventing native Use-After-Free SIGSEGV.
     */
    private val handleLock = ReentrantReadWriteLock()
    private val pendingGeneration = AtomicLong(0L)

    @Volatile
    private var activeState: EngineState? = null
    private var activeRebuildJob: Job? = null

    fun rebuildAsync(snapshots: List<DnrRuleSnapshot>, aggregateGeneration: Long) {
        if (!isNativeBridgeLoaded() || isUnderSevereMemoryPressure()) {
            teardown()
            return
        }
        val snapshotCopy = snapshots.toList()
        val requestSeq = pendingGeneration.incrementAndGet()
        synchronized(rebuildLock) {
            activeRebuildJob?.cancel()
            activeRebuildJob = scope.launch {
                if (!isNativeBridgeLoaded() || isUnderSevereMemoryPressure()) {
                    clearActiveHandleForSequence(requestSeq)
                    return@launch
                }

                val covered = HashSet<String>()
                val digest = runCatching { MessageDigest.getInstance("SHA-256") }.getOrNull()
                val newlineByte = byteArrayOf('\n'.code.toByte())
                var projectedBytes = 0
                var offloadedCount = 0
                var budgetExceeded = false

                // Pass 1: Stream offloaded ABP filter lines into a SHA-256 cache digest and check
                // payload budget before allocating any multi-megabyte filter string on the JVM heap.
                for (snapshot in snapshotCopy) {
                    if (pendingGeneration.get() != requestSeq) return@launch
                    var hasAny = false
                    for (compiled in snapshot.compiledRules) {
                        if (!compiled.isRustOffloadableBlock) continue
                        val lines = toAbpBlockFilters(compiled.rule) ?: continue
                        for (line in lines) {
                            val addBytes = (if (offloadedCount > 0) 1 else 0) + line.length
                            if (projectedBytes + addBytes > maxOffloadedPayloadBytes) {
                                budgetExceeded = true
                                break
                            }
                            if (digest != null) {
                                if (offloadedCount > 0) digest.update(newlineByte)
                                digest.update(line.toByteArray(Charsets.UTF_8))
                            }
                            projectedBytes += addBytes
                            offloadedCount++
                            hasAny = true
                        }
                        if (budgetExceeded) break
                    }
                    if (budgetExceeded) break
                    if (hasAny) {
                        covered.add(snapshot.extensionId)
                    }
                }

                if (budgetExceeded) {
                    android.util.Log.w(
                        "ExtensionRustDnr",
                        "Rust DNR offload payload exceeded budget ($maxOffloadedPayloadBytes bytes); falling back to Kotlin DNR"
                    )
                    clearActiveHandleForSequence(requestSeq)
                    return@launch
                }

                if (offloadedCount == 0 || isUnderSevereMemoryPressure()) {
                    clearActiveHandleForSequence(requestSeq)
                    return@launch
                }

                val cacheHash = digest?.digest()?.joinToString("") { "%02x".format(it) }
                var handle = tryLoadCachedDatEngine(datCacheDir, cacheHash, requestSeq)
                if (pendingGeneration.get() != requestSeq) {
                    if (handle != 0L) runCatching { destroyEngine(handle) }
                    return@launch
                }

                if (handle == 0L) {
                    val builder = StringBuilder((projectedBytes + 32).coerceAtLeast(256))
                    for (snapshot in snapshotCopy) {
                        if (pendingGeneration.get() != requestSeq) return@launch
                        for (compiled in snapshot.compiledRules) {
                            if (!compiled.isRustOffloadableBlock) continue
                            val lines = toAbpBlockFilters(compiled.rule) ?: continue
                            for (line in lines) {
                                if (builder.isNotEmpty()) builder.append('\n')
                                builder.append(line)
                            }
                        }
                    }

                    val payloadText = builder.toString()
                    builder.setLength(0)

                    handle = try {
                        createEngine(arrayOf(payloadText))
                    } catch (err: Throwable) {
                        android.util.Log.e("ExtensionRustDnr", "Failed building native adblock-rust DNR engine", err)
                        0L
                    }
                    if (handle != 0L && pendingGeneration.get() == requestSeq) {
                        persistDatEngine(datCacheDir, cacheHash, handle)
                    }
                }

                if (handle == 0L) {
                    clearActiveHandleForSequence(requestSeq)
                    return@launch
                }
                if (pendingGeneration.get() != requestSeq) {
                    runCatching { destroyEngine(handle) }
                    return@launch
                }

                var installed = false
                val previous: EngineState? = handleLock.write {
                    if (pendingGeneration.get() != requestSeq) {
                        null
                    } else {
                        val old = activeState
                        activeState = EngineState(
                            generationKey = aggregateGeneration,
                            handle = handle,
                            coveredExtensions = covered
                        )
                        installed = true
                        old
                    }
                }
                if (!installed) {
                    runCatching { destroyEngine(handle) }
                    return@launch
                }
                if (previous != null && previous.handle != 0L && previous.handle != handle) {
                    runCatching { destroyEngine(previous.handle) }
                }
                onEngineReady?.invoke()
            }
        }
    }

    private fun tryLoadCachedDatEngine(cacheDir: File?, cacheHash: String?, requestSeq: Long): Long {
        if (cacheDir == null || cacheHash.isNullOrBlank()) return 0L
        val datFile = File(cacheDir, "$DAT_FILE_PREFIX$cacheHash$DAT_FILE_EXT")
        if (!datFile.isFile || datFile.length() <= 0L) return 0L
        val datBytes = runCatching { datFile.readBytes() }.getOrNull() ?: return 0L
        if (datBytes.isEmpty() || pendingGeneration.get() != requestSeq || isUnderSevereMemoryPressure()) {
            return 0L
        }
        val handle = try {
            createEngineFromDat(datBytes)
        } catch (err: Throwable) {
            android.util.Log.w("ExtensionRustDnr", "Failed loading cached .dat DNR engine; rebuilding from lists", err)
            0L
        }
        if (handle == 0L) {
            runCatching { datFile.delete() }
            return 0L
        }
        runCatching { datFile.setLastModified(System.currentTimeMillis()) }
        pruneOldDatFiles(cacheDir, keepName = datFile.name)
        return handle
    }

    private fun persistDatEngine(cacheDir: File?, cacheHash: String?, handle: Long) {
        if (cacheDir == null || cacheHash.isNullOrBlank() || handle == 0L) return
        val serialized = runCatching { serializeEngine(handle) }.getOrNull() ?: return
        if (serialized.isEmpty()) return
        try {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val target = File(cacheDir, "$DAT_FILE_PREFIX$cacheHash$DAT_FILE_EXT")
            val tmp = File(cacheDir, "${target.name}.tmp")
            tmp.writeBytes(serialized)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeBytes(serialized)
                tmp.delete()
            }
            pruneOldDatFiles(cacheDir, keepName = target.name)
        } catch (err: Throwable) {
            android.util.Log.w("ExtensionRustDnr", "Failed writing DNR .dat cache file", err)
        }
    }

    private fun pruneOldDatFiles(cacheDir: File, keepName: String) {
        runCatching {
            val files = cacheDir.listFiles { f ->
                f.isFile && f.name.startsWith(DAT_FILE_PREFIX) && f.name.endsWith(DAT_FILE_EXT)
            } ?: return
            if (files.size <= MAX_CACHED_DAT_FILES) return
            files.filter { it.name != keepName }
                .sortedBy { it.lastModified() }
                .take((files.size - MAX_CACHED_DAT_FILES).coerceAtLeast(0))
                .forEach { runCatching { it.delete() } }
        }
    }

    private fun clearActiveHandleForSequence(requestSeq: Long) {
        val old = handleLock.write {
            if (pendingGeneration.get() != requestSeq) {
                null
            } else {
                val prev = activeState
                activeState = null
                prev
            }
        }
        if (old != null && old.handle != 0L) {
            runCatching { destroyEngine(old.handle) }
        }
    }

    fun teardown() {
        pendingGeneration.incrementAndGet()
        synchronized(rebuildLock) {
            activeRebuildJob?.cancel()
            activeRebuildJob = null
        }
        val old = handleLock.write {
            val prev = activeState
            activeState = null
            prev
        }
        if (old != null && old.handle != 0L) {
            runCatching { destroyEngine(old.handle) }
        }
    }

    /**
     * Returns:
     * - `false` when the Rust engine for [aggregateGeneration] is active and confirms NO
     *   offloaded block rule matches this request.
     * - `true` when an offloaded block rule matched and Kotlin should resolve full priority/allow.
     * - `null` when the Rust engine is unavailable, disabled, under memory pressure, errored, or
     *   out of sync with [aggregateGeneration] (causing Kotlin fallback evaluation).
     */
    fun checkOffloadedBlockCandidate(
        aggregateGeneration: Long,
        url: String,
        resourceType: String,
        initiator: String?,
        method: String
    ): Boolean? {
        if (!isNativeBridgeLoaded()) return null
        val rustReqType = mapDnrResourceTypeToAdblock(resourceType)
        val normalizedInitiator = initiator.orEmpty()
        val normalizedMethod = method.lowercase()

        return handleLock.read {
            val state = activeState ?: return@read null
            if (state.generationKey != aggregateGeneration || state.handle == 0L) return@read null

            val result = try {
                checkRequest(
                    state.handle,
                    url,
                    normalizedInitiator,
                    rustReqType,
                    normalizedMethod
                )
            } catch (err: Throwable) {
                android.util.Log.w("ExtensionRustDnr", "Native adblock-rust check failed; falling back to Kotlin DNR", err)
                return@read null
            } ?: return@read false

            result.isNotEmpty() && result[0] == "1"
        }
    }

    fun isReadyForGeneration(aggregateGeneration: Long): Boolean {
        return handleLock.read {
            val state = activeState ?: return@read false
            state.generationKey == aggregateGeneration && state.handle != 0L
        }
    }

    companion object {
        private const val DEFAULT_MAX_OFFLOADED_PAYLOAD_BYTES = 12 * 1024 * 1024 // 12 MiB
        private const val DAT_FILE_PREFIX = "dnr_"
        private const val DAT_FILE_EXT = ".dat"
        private const val MAX_CACHED_DAT_FILES = 3

        private fun defaultMemoryPressureCheck(): Boolean {
            return try {
                val rt = Runtime.getRuntime()
                val maxMem = rt.maxMemory()
                if (maxMem <= 0L) return false
                val usedMem = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
                usedMem >= (maxMem * 82L) / 100L
            } catch (_: Throwable) {
                false
            }
        }
        private val CHROME_TO_ABP_RESOURCE_TYPES = mapOf(
            "main_frame" to "document",
            "sub_frame" to "subdocument",
            "stylesheet" to "stylesheet",
            "script" to "script",
            "image" to "image",
            "font" to "font",
            "object" to "object",
            "xmlhttprequest" to "xmlhttprequest",
            "ping" to "ping",
            "media" to "media",
            "websocket" to "websocket",
            "other" to "other"
        )

        fun mapDnrResourceTypeToAdblock(resourceType: String): String {
            return CHROME_TO_ABP_RESOURCE_TYPES[resourceType.lowercase()] ?: "other"
        }

        /**
         * Converts a subset of Chrome DNR `block` rules that have exact 1:1 ABP semantics into
         * one or more `adblock-rust` filter lines, or returns `null` so the rule stays in Kotlin.
         *
         * Notably preserves exact Chrome priority semantics by keeping `allow` rules, `regexFilter`,
         * HTTP-method rules, `domains`, and `excludedRequestDomains` in exact Kotlin evaluation,
         * while safely expanding simple `requestDomains` lists into `||domain^` ABP rules.
         */
        fun toAbpBlockFilters(rule: DnrRule): List<String>? {
            if (!rule.action.type.equals("block", ignoreCase = true)) return null
            val cond = rule.condition

            if (cond.regexFilter != null) return null
            if (cond.requestMethods.isNotEmpty() || cond.excludedRequestMethods.isNotEmpty()) return null
            if (cond.domains.isNotEmpty() || cond.excludedDomains.isNotEmpty()) return null
            if (cond.excludedRequestDomains.isNotEmpty()) return null

            val options = ArrayList<String>(4)
            if (cond.isUrlFilterCaseSensitive) {
                options.add("match-case")
            }

            when {
                cond.domainType.equals("thirdParty", ignoreCase = true) -> options.add("third-party")
                cond.domainType.equals("firstParty", ignoreCase = true) -> options.add("~third-party")
                cond.domainType != null -> return null
            }

            for (rt in cond.resourceTypes) {
                val mapped = CHROME_TO_ABP_RESOURCE_TYPES[rt.lowercase()] ?: return null
                options.add(mapped)
            }
            for (rt in cond.excludedResourceTypes) {
                val mapped = CHROME_TO_ABP_RESOURCE_TYPES[rt.lowercase()] ?: return null
                options.add("~$mapped")
            }

            if (cond.initiatorDomains.isNotEmpty() || cond.excludedInitiatorDomains.isNotEmpty()) {
                val domainEntries = ArrayList<String>(
                    cond.initiatorDomains.size + cond.excludedInitiatorDomains.size
                )
                for (d in cond.initiatorDomains) {
                    val clean = d.lowercase().trim().removePrefix(".")
                    if (clean.isEmpty() || clean.contains(',') || clean.contains('|') || clean.contains('$')) {
                        return null
                    }
                    domainEntries.add(clean)
                }
                for (d in cond.excludedInitiatorDomains) {
                    val clean = d.lowercase().trim().removePrefix(".")
                    if (clean.isEmpty() || clean.contains(',') || clean.contains('|') || clean.contains('$')) {
                        return null
                    }
                    domainEntries.add("~$clean")
                }
                options.add("domain=${domainEntries.joinToString("|")}")
            }

            val suffix = if (options.isEmpty()) "" else "$${options.joinToString(",")}"
            val rawPattern = cond.urlFilter?.takeIf { it.isNotEmpty() } ?: "*"

            // Safe exact 1:1 expansion for `requestDomains` when `urlFilter` is wildcard/omitted.
            if (cond.requestDomains.isNotEmpty()) {
                if (rawPattern != "*") return null
                val out = ArrayList<String>(cond.requestDomains.size)
                for (d in cond.requestDomains) {
                    val clean = d.lowercase().trim().removePrefix(".")
                    if (clean.isEmpty() || clean.contains('/') || clean.contains('*') ||
                        clean.contains('$') || clean.contains('#') || clean.contains('|') ||
                        clean.contains('^') || clean.contains('\n') || clean.contains('\r')
                    ) {
                        return null
                    }
                    out.add("||$clean^$suffix")
                }
                return out
            }

            // Reject characters/delimiters that could alter ABP filter parsing (regex, options, cosmetic).
            if (rawPattern.contains('$') || rawPattern.contains('#') ||
                rawPattern.contains('\n') || rawPattern.contains('\r')
            ) {
                return null
            }
            if (rawPattern.startsWith("/") && rawPattern.endsWith("/")) {
                return null
            }
            if (rawPattern.startsWith("@@") || rawPattern.startsWith("!")) return null

            return listOf("$rawPattern$suffix")
        }

        /**
         * Backwards-compatible single-line helper; returns `null` if the rule expands to multiple
         * ABP lines or must stay in Kotlin evaluation.
         */
        fun toAbpBlockFilterOrNull(rule: DnrRule): String? {
            return toAbpBlockFilters(rule)?.singleOrNull()
        }
    }
}
