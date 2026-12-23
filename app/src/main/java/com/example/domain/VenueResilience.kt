package com.example.domain

import com.example.core.ChainConstants
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * Per-venue health, adaptive poll cadence, and circuit-breaker state.
 * Eliminates global 900s blind spots where one dry or failing venue stalls all others.
 */
data class VenueCircuitEntry(
    val consecutiveErrors: Int = 0,
    val emptyPolls: Int = 0,
    val openUntilMs: Long = 0L,
    val nextPollAtMs: Long = 0L,
    val lastActiveAtMs: Long = 0L,
    val lastHttpCode: Int = 0,
    val lastLatencyMs: Long = 0L
)

class VenueCircuitState(
    private val activeIntervalSec: Int = ChainConstants.POLL_ACTIVE_INTERVAL_SEC,
    private val steadyIntervalSec: Int = ChainConstants.POLL_STEADY_INTERVAL_SEC,
    private val maxQuietIntervalSec: Int = ChainConstants.POLL_MAX_QUIET_INTERVAL_SEC,
    private val hotWindowMs: Long = ChainConstants.POLL_HOT_WINDOW_MS,
    private val breakerThreshold: Int = ChainConstants.VENUE_BREAKER_THRESHOLD
) {
    private val entries = ConcurrentHashMap<String, VenueCircuitEntry>()

    fun get(sourceId: String): VenueCircuitEntry = entries[sourceId] ?: VenueCircuitEntry()

    fun shouldPollNow(sourceId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val e = entries[sourceId] ?: return true
        val gate = max(e.nextPollAtMs, e.openUntilMs)
        return nowMs >= gate
    }

    fun isBreakerOpen(sourceId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val e = entries[sourceId] ?: return false
        return e.openUntilMs > nowMs
    }

    fun recordSuccess(
        sourceId: String,
        foundTasks: Int,
        latencyMs: Long,
        httpCode: Int = 200,
        nowMs: Long = System.currentTimeMillis(),
        jitterFactor: Double = defaultJitter()
    ): VenueCircuitEntry {
        val prev = entries[sourceId] ?: VenueCircuitEntry()
        val lastActive = if (foundTasks > 0) nowMs else prev.lastActiveAtMs
        val emptyPolls = if (foundTasks > 0) 0 else (prev.emptyPolls + 1).coerceAtMost(50)
        val isHot = foundTasks > 0 || (lastActive > 0L && (nowMs - lastActive) <= hotWindowMs)
        val baseSec = when {
            isHot -> activeIntervalSec
            emptyPolls < 3 -> steadyIntervalSec
            emptyPolls < 6 -> ((steadyIntervalSec + maxQuietIntervalSec) / 2)
            else -> maxQuietIntervalSec
        }
        val delayMs = (baseSec * 1000.0 * jitterFactor.coerceIn(0.85, 1.15)).roundToLong()
        val updated = VenueCircuitEntry(
            consecutiveErrors = 0,
            emptyPolls = emptyPolls,
            openUntilMs = 0L,
            nextPollAtMs = nowMs + delayMs,
            lastActiveAtMs = lastActive,
            lastHttpCode = httpCode,
            lastLatencyMs = latencyMs
        )
        entries[sourceId] = updated
        return updated
    }

    fun recordError(
        sourceId: String,
        httpCode: Int = 0,
        retryAfterSec: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
        jitterFactor: Double = defaultJitter()
    ): VenueCircuitEntry {
        val prev = entries[sourceId] ?: VenueCircuitEntry()
        val errs = prev.consecutiveErrors + 1
        val cooldownSec = when {
            httpCode == 429 && retryAfterSec != null -> retryAfterSec.coerceIn(30L, 300L)
            errs < breakerThreshold -> 30L * errs
            errs == breakerThreshold -> 60L
            errs == breakerThreshold + 1 -> 180L
            else -> 300L
        }
        val delayMs = (cooldownSec * 1000.0 * jitterFactor.coerceIn(0.8, 1.2)).roundToLong()
        val openUntil = if (errs >= breakerThreshold || httpCode == 429) nowMs + delayMs else 0L
        val updated = prev.copy(
            consecutiveErrors = errs,
            openUntilMs = openUntil,
            nextPollAtMs = nowMs + delayMs,
            lastHttpCode = httpCode
        )
        entries[sourceId] = updated
        return updated
    }

    fun earliestNextWakeupMs(
        sourceIds: Collection<String>,
        nowMs: Long = System.currentTimeMillis(),
        minWaitMs: Long = 5_000L,
        maxWaitMs: Long = 60_000L
    ): Long {
        if (sourceIds.isEmpty()) return maxWaitMs
        var earliest = Long.MAX_VALUE
        for (id in sourceIds) {
            val e = entries[id] ?: return minWaitMs
            val gate = max(e.nextPollAtMs, e.openUntilMs)
            if (gate < earliest) earliest = gate
        }
        if (earliest == Long.MAX_VALUE) return maxWaitMs
        return (earliest - nowMs).coerceIn(minWaitMs, maxWaitMs)
    }

    fun reset(sourceId: String? = null) {
        if (sourceId == null) entries.clear() else entries.remove(sourceId)
    }

    private fun defaultJitter(): Double = 0.9 + (Random.nextDouble() * 0.2)
}

data class NegativeCacheEntry(
    val reason: String,
    val expiresAtMs: Long
)

/**
 * 7-day O(1) negative memory cache for structurally unexecutable task templates.
 * Prevents repeated LLM capability-gate calls or re-claims on recurring spam templates.
 */
class NegativeMemoryCache(
    private val defaultTtlMs: Long = ChainConstants.NEGATIVE_CACHE_TTL_MS
) {
    private val entries = ConcurrentHashMap<String, NegativeCacheEntry>()

    fun recordIfStructural(
        source: String,
        posterId: String,
        title: String,
        reason: String?,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = defaultTtlMs
    ): Boolean {
        if (reason.isNullOrBlank() || !isCacheableReason(reason)) return false
        val fp = fingerprint(source, posterId, title)
        entries[fp] = NegativeCacheEntry(reason = reason, expiresAtMs = nowMs + ttlMs)
        pruneIfLarge(nowMs)
        return true
    }

    fun lookup(
        source: String,
        posterId: String,
        title: String,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        val fp = fingerprint(source, posterId, title)
        val entry = entries[fp] ?: return null
        if (entry.expiresAtMs <= nowMs) {
            entries.remove(fp)
            return null
        }
        return entry.reason
    }

    fun size(nowMs: Long = System.currentTimeMillis()): Int {
        entries.entries.removeIf { it.value.expiresAtMs <= nowMs }
        return entries.size
    }

    fun clear() {
        entries.clear()
    }

    fun removeByReasonPrefixes(vararg prefixes: String): Int {
        if (prefixes.isEmpty()) return 0
        var removed = 0
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val reason = entry.value.reason
            if (prefixes.any { reason.startsWith(it, ignoreCase = true) }) {
                it.remove()
                removed++
            }
        }
        return removed
    }

    fun exportJson(nowMs: Long = System.currentTimeMillis()): String {
        val arr = JSONArray()
        entries.forEach { (k, v) ->
            if (v.expiresAtMs > nowMs) {
                arr.put(
                    JSONObject().apply {
                        put("k", k)
                        put("r", v.reason)
                        put("e", v.expiresAtMs)
                    }
                )
            }
        }
        return arr.toString()
    }

    fun importJson(json: String?, nowMs: Long = System.currentTimeMillis()) {
        if (json.isNullOrBlank()) return
        runCatching {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val k = obj.optString("k").takeIf { it.isNotBlank() } ?: continue
                val r = obj.optString("r").takeIf { it.isNotBlank() } ?: continue
                val e = obj.optLong("e", 0L)
                if (e > nowMs) {
                    entries[k] = NegativeCacheEntry(r, e)
                }
            }
        }
    }

    private fun pruneIfLarge(nowMs: Long) {
        if (entries.size <= 500) return
        entries.entries.removeIf { it.value.expiresAtMs <= nowMs }
        while (entries.size > 500) {
            val firstKey = entries.keys.firstOrNull() ?: break
            entries.remove(firstKey)
        }
    }

    companion object {
        private val NON_ALNUM = Regex("[^a-z0-9\\s]+")
        private val WHITESPACE = Regex("\\s+")
        private val STOP_WORDS = setOf(
            "the", "and", "for", "with", "that", "this", "from", "into", "your", "are", "you", "task", "bounty"
        )
        private val CACHEABLE_PREFIXES = listOf(
            "requires_external_runtime",
            "requires_external_social",
            "requires_manual_external_action",
            "requires_physical_action",
            "gated_whitelist",
            "unsupported_token",
            "requires_aged_account",
            "requires_external_platform",
            "capability_gate_rejected"
        )

        fun isCacheableReason(reason: String): Boolean =
            CACHEABLE_PREFIXES.any { reason.startsWith(it, ignoreCase = true) }

        fun fingerprint(source: String, posterId: String, title: String): String {
            val cleanSource = source.trim().lowercase(Locale.US)
            val cleanPoster = posterId.trim().lowercase(Locale.US).ifBlank { "anon" }
            val stem = title.lowercase(Locale.US)
                .replace(NON_ALNUM, " ")
                .split(WHITESPACE)
                .filter { it.length >= 3 && it !in STOP_WORDS && !it.all(Char::isDigit) }
                .take(6)
                .joinToString("_")
                .ifBlank { "untitled" }
            return "$cleanSource:$cleanPoster:$stem"
        }
    }
}

/**
 * Shared process-level runtime resilience state shared between AgentScannerService and AgentRepository.
 */
object VenueResilienceRuntime {
    val circuit = VenueCircuitState()
    val negativeMemory = NegativeMemoryCache()
}
