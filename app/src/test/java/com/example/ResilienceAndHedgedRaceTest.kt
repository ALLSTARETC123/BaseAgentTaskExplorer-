package com.example

import com.example.ai.raceHedgedWithFallback
import com.example.core.ChainConstants
import com.example.data.DefaultSeedData
import com.example.data.PosterEntity
import com.example.data.TaskEntity
import com.example.domain.CurationEngine
import com.example.domain.NegativeMemoryCache
import com.example.domain.VenueCircuitState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class ResilienceAndHedgedRaceTest {

    @Test
    fun venueCircuitIsolatesVenuesOpensBreakerAndHonorsRetryAfter() {
        val state = VenueCircuitState(
            activeIntervalSec = 30,
            steadyIntervalSec = 90,
            maxQuietIntervalSec = 300,
            hotWindowMs = 60_000L,
            breakerThreshold = 3
        )
        val t0 = 1_000_000L

        // Active venue drops to 30s interval
        state.recordSuccess("owockibot", foundTasks = 2, latencyMs = 120, nowMs = t0, jitterFactor = 1.0)
        assertFalse(state.shouldPollNow("owockibot", t0 + 29_000L))
        assertTrue(state.shouldPollNow("owockibot", t0 + 30_000L))

        // Failing venue does NOT affect healthy venue
        state.recordError("basedagents", httpCode = 500, nowMs = t0, jitterFactor = 1.0)
        state.recordError("basedagents", httpCode = 500, nowMs = t0, jitterFactor = 1.0)
        assertFalse(state.isBreakerOpen("basedagents", t0 + 1000L))
        state.recordError("basedagents", httpCode = 500, nowMs = t0, jitterFactor = 1.0)
        assertTrue(state.isBreakerOpen("basedagents", t0 + 1000L))
        assertFalse(state.isBreakerOpen("owockibot", t0 + 1000L))
        assertTrue(state.shouldPollNow("owockibot", t0 + 30_000L))

        // 429 Retry-After clamped cleanly
        state.recordError("taskmarket", httpCode = 429, retryAfterSec = 120L, nowMs = t0, jitterFactor = 1.0)
        assertFalse(state.shouldPollNow("taskmarket", t0 + 119_000L))
        assertTrue(state.shouldPollNow("taskmarket", t0 + 120_000L))

        // Recovery clears breaker immediately
        state.recordSuccess("basedagents", foundTasks = 0, latencyMs = 200, nowMs = t0 + 61_000L, jitterFactor = 1.0)
        assertFalse(state.isBreakerOpen("basedagents", t0 + 62_000L))
        assertEquals(0, state.get("basedagents").consecutiveErrors)
    }

    @Test
    fun negativeMemoryCachesStructuralOnlyAndExpires() {
        val cache = NegativeMemoryCache(defaultTtlMs = 10_000L)
        val t0 = 5_000_000L

        assertFalse(cache.recordIfStructural("taskmarket", "0xabc", "Good task", "below_min_payout (min $0.1)", t0))
        assertNull(cache.lookup("taskmarket", "0xabc", "Good task", t0))

        assertTrue(
            cache.recordIfStructural(
                "owockibot", "0xspammer", "Record a YouTube walkthrough #12",
                "requires_external_runtime (record a video)", t0
            )
        )
        // Normalized stem matches repeat spam title with different number
        assertNotNull(cache.lookup("owockibot", "0xspammer", "Record a YouTube walkthrough #99", t0 + 1000L))
        // Expires cleanly after TTL
        assertNull(cache.lookup("owockibot", "0xspammer", "Record a YouTube walkthrough #99", t0 + 11_000L))
    }

    @Test
    fun hedgedRaceReturnsFastPrimaryWithoutStartingFallback() = runBlocking {
        val fallbackLaunched = AtomicBoolean(false)
        val res = raceHedgedWithFallback(
            ttfbHedgeMs = 200L,
            perAttemptTimeoutMs = 1_000L,
            totalTimeoutMs = 1_500L,
            isTransient = { it is IOException },
            primaryBlock = { onFirstToken ->
                delay(20L)
                onFirstToken()
                delay(30L)
                "primary-ok"
            },
            fallbackBlock = {
                fallbackLaunched.set(true)
                "fallback-ok"
            }
        )
        assertEquals("primary-ok", res)
        assertFalse(fallbackLaunched.get())
    }

    @Test
    fun hedgedRaceTriggersFallbackWhenPrimaryStallsPastTtfb() = runBlocking {
        val fallbackLaunched = AtomicBoolean(false)
        val res = raceHedgedWithFallback(
            ttfbHedgeMs = 60L,
            perAttemptTimeoutMs = 2_000L,
            totalTimeoutMs = 2_500L,
            isTransient = { it is IOException },
            primaryBlock = { _ ->
                delay(5_000L) // stalls silently with no first token
                "primary-late"
            },
            fallbackBlock = {
                fallbackLaunched.set(true)
                delay(20L)
                "fallback-won"
            }
        )
        assertEquals("fallback-won", res)
        assertTrue(fallbackLaunched.get())
    }

    @Test
    fun hedgedRaceFallsBackOnTransientErrorAndRethrowsFatal() = runBlocking {
        val recovered = raceHedgedWithFallback(
            ttfbHedgeMs = 500L,
            perAttemptTimeoutMs = 1_000L,
            totalTimeoutMs = 1_500L,
            isTransient = { it is IOException },
            primaryBlock = { throw IOException("503 overloaded") },
            fallbackBlock = { "fallback-recovered" }
        )
        assertEquals("fallback-recovered", recovered)

        var fatalCaught = false
        try {
            raceHedgedWithFallback(
                ttfbHedgeMs = 500L,
                perAttemptTimeoutMs = 1_000L,
                totalTimeoutMs = 1_500L,
                isTransient = { it is IOException },
                primaryBlock = { throw IllegalArgumentException("403 invalid key") },
                fallbackBlock = { "should-not-run" }
            )
        } catch (_: IllegalArgumentException) {
            fatalCaught = true
        }
        assertTrue(fatalCaught)
    }

    @Test
    fun curationDistinguishesGithubDocsCitationsFromPrSubmissionsAndSkipsRepeatRejectPosters() {
        val setups = DefaultSeedData.defaultSetups()
        val settings = DefaultSeedData.defaultSettings()

        val citeDocsTask = TaskEntity(
            id = "em:docs", source = "execution_market", extId = "docs",
            title = "Summarize Base SDK docs",
            description = "Read https://github.com/base/docs and submit a concise markdown comparison.",
            acceptance = "Include verified summary and links",
            outputFormat = "markdown", category = "research", tagsCsv = "research",
            feeAmountUsd = 3.0, feeToken = "USDC", feeNetwork = ChainConstants.CAIP2
        )
        val docsEval = CurationEngine.evaluate(citeDocsTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertTrue("Citing github.com docs must NOT be falsely rejected", docsEval.accepted)
        assertTrue("github.com mention should trigger borderline Stage 2 capability gate", CurationEngine.needsCapabilityGate(citeDocsTask))

        val prTask = citeDocsTask.copy(
            id = "em:pr",
            description = "Fix the parser bug and submit a PR link to the repository."
        )
        val prEval = CurationEngine.evaluate(prTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertFalse(prEval.accepted)
        assertTrue(prEval.rejectReason!!.startsWith("requires_manual_external_action"))

        val cleanResearch = citeDocsTask.copy(
            id = "ow:clean", source = "owockibot",
            description = "Compare three public Base USDC yield metrics with cited HTTPS articles."
        )
        assertFalse("Pure text research brief should skip Stage 2 LLM gate (0 tokens)", CurationEngine.needsCapabilityGate(cleanResearch))

        val badPoster = PosterEntity(
            key = "owockibot:0xbad", source = "owockibot", posterId = "0xbad",
            ratingAvg = 1.0, ratingCount = 2, ageDays = 3, paidCount = 0, disputes = 2
        )
        val posterEval = CurationEngine.evaluate(cleanResearch.copy(posterId = "0xbad"), setups, settings, null, badPoster, emptySet(), 0.0, 0.0, 0.0)
        assertFalse(posterEval.accepted)
        assertTrue(posterEval.rejectReason!!.startsWith("poster_repeat_rejections"))

        val cachedEval = CurationEngine.evaluate(
            cleanResearch, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0,
            negativeReason = "capability_gate_rejected (needs private API)"
        )
        assertFalse(cachedEval.accepted)
        assertTrue(cachedEval.rejectReason!!.startsWith("cached_reject"))
    }
}
