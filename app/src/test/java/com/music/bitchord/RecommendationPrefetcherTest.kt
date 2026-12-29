package com.music.bitchord

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.TopPickMood
import com.music.bitchord.data.netease.NeteaseException
import com.music.bitchord.data.netease.NeteaseRateLimitMonitor
import com.music.bitchord.data.recommend.PlaybackFeedbackStore
import com.music.bitchord.data.recommend.RecommendationPrefetcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class RecommendationPrefetcherTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private var nowMs = 1_800_000_000_000L

    @After
    fun tearDown() {
        PlaybackFeedbackStore.current()?.onEngagement = null
    }

    private fun song(id: String, artistNum: Int) = Song(
        videoId = id,
        title = "Track $id",
        artist = "Artist $artistNum",
        thumbnailUrl = null,
        artistId = "ncmart:$artistNum",
        durationText = "3:00",
    )

    private fun batch(prefix: String, count: Int = 30, artistOffset: Int = 0) =
        (0 until count).map { song("$prefix-$it", artistOffset + it) }

    private fun cacheFile(): File = File(tempFolder.root, "recommendation_cache.json")

    private fun newPrefetcher(
        accountProvider: () -> String = { "42:1" },
        generator: suspend (String) -> Pair<List<Song>, Map<String, String>>,
        isDataSaver: () -> Boolean = { false },
    ) = RecommendationPrefetcher(
        cacheFile = cacheFile(),
        accountKeyProvider = accountProvider,
        generator = generator,
        clock = { nowMs },
        isDataSaver = isDataSaver,
        topMoodsProvider = { listOf(TopPickMood.FOCUS, TopPickMood.RELAX, TopPickMood.ENERGY) },
    )

    @Test
    fun freshCacheHitStartsImmediatelyWithoutCallingGeneratorAgain() = runBlocking {
        val calls = AtomicInteger(0)
        val data = batch("p")
        val pf = newPrefetcher(generator = { key ->
            calls.incrementAndGet()
            data to mapOf("p-0" to "daily_mix")
        })
        assertTrue(pf.refreshSlot("personal", force = true))
        assertEquals(1, calls.get())

        nowMs += 30 * 60 * 1000L // +30min, inside 2h fresh TTL
        val hit = pf.immediateQueueForSWR("personal")
        assertNotNull(hit)
        assertEquals(data.map { it.videoId }, hit!!.map { it.videoId })
        assertEquals("fresh cache hit must not make network requests", 1, calls.get())

        val resolved = pf.resolveQueue("personal") { error("must not fall back when fresh cache exists") }
        assertEquals(data.size, resolved.size)
        assertEquals(1, calls.get())
    }

    @Test
    fun staleUsableCachePlaysOldQueueImmediatelyAndRevalidatesInBackground() = runBlocking {
        val old = batch("old")
        val freshNew = batch("new")
        val calls = AtomicInteger(0)
        val revalidateStarted = CompletableDeferred<Unit>()
        val releaseRevalidate = CompletableDeferred<Unit>()

        val pf = newPrefetcher(generator = { _ ->
            val c = calls.incrementAndGet()
            if (c == 1) {
                old to emptyMap()
            } else {
                revalidateStarted.complete(Unit)
                releaseRevalidate.await()
                freshNew to mapOf("new-0" to "explore")
            }
        })

        assertTrue(pf.refreshSlot("personal", force = true))
        nowMs += 5L * 3_600_000L // +5h: beyond 2h fresh, within 24h maxStale

        val immediate = pf.immediateQueueForSWR("personal")
        assertEquals("stale cache must return the old queue at 0ms without waiting for network",
            old.map { it.videoId }, immediate?.map { it.videoId })

        withTimeout(5_000) { revalidateStarted.await() }
        assertEquals("old-0", pf.getCachedQueue("personal")!!.songs.first().videoId)
        releaseRevalidate.complete(Unit)

        withTimeout(5_000) {
            while (pf.getCachedQueue("personal")?.songs?.firstOrNull()?.videoId != "new-0") {
                kotlinx.coroutines.delay(20)
            }
        }
        assertEquals(2, calls.get())
    }

    @Test
    fun missingCacheFallsBackToLiveGenerationAndPersistsToDiskAcrossInstances() = runBlocking {
        val live = batch("live")
        var liveCalls = 0
        val pf1 = newPrefetcher(generator = { _ -> live to mapOf("live-0" to "taste_rank") })

        assertNull(pf1.immediateQueueForSWR("personal"))
        val out = pf1.resolveQueue("personal") {
            liveCalls++
            live
        }
        assertEquals(live.map { it.videoId }, out.map { it.videoId })
        assertEquals(1, liveCalls)
        assertTrue(cacheFile().isFile && cacheFile().length() > 0L)
        assertTrue(pf1.refreshSlot("discovery", force = true))

        // Simulate process restart: fresh instance reads same disk file.
        val pf2 = newPrefetcher(generator = { _ -> error("must be served from disk after restart") })
        val restored = pf2.getCachedQueue("personal")
        assertNotNull(restored)
        assertEquals("live-0", restored!!.songs.first().videoId)
        assertEquals("taste_rank", pf2.getCachedQueue("discovery")?.reasons?.get("live-0"))
    }

    @Test
    fun accountSwitchImmediatelyInvalidatesMemoryAndDiskEntries() = runBlocking {
        var accountKey = "100:1"
        val pf = newPrefetcher(accountProvider = { accountKey }, generator = { _ -> batch("u100") to emptyMap() })
        assertTrue(pf.refreshSlot("personal", force = true))
        assertNotNull(pf.getCachedQueue("personal"))

        accountKey = "200:2"
        assertNull("old account entries must not be served after switch", pf.getCachedQueue("personal"))
        pf.flushNow()

        val reloaded = newPrefetcher(accountProvider = { accountKey }, generator = { _ -> emptyList<Song>() to emptyMap() })
        assertNull(reloaded.getCachedQueue("personal"))

        accountKey = "100:1"
        assertNull("switching back must not resurrect discarded old-account cache", pf.getCachedQueue("personal"))
    }

    @Test
    fun rateLimitExceptionAndSwallowed429EnterThirtyMinuteBackoffAndKeepOldCache() = runBlocking {
        val old = batch("keep")
        var failMode = 0 // 0 ok, 1 throw 429, 2 swallow 429 into fallback list
        val calls = AtomicInteger(0)
        val pf = newPrefetcher(generator = { _ ->
            calls.incrementAndGet()
            when (failMode) {
                1 -> throw NeteaseException("rate limited", 429, NeteaseException.Kind.RATE_LIMITED)
                2 -> {
                    NeteaseRateLimitMonitor.record()
                    batch("fallback") to emptyMap()
                }
                else -> old to emptyMap()
            }
        })

        assertTrue(pf.refreshSlot("personal", force = true))
        val beforeBackoffCalls = calls.get()

        failMode = 1
        assertFalse(pf.refreshSlot("personal", force = true))
        assertTrue(pf.isInRateLimitBackoff())
        assertEquals(old.map { it.videoId }, pf.getCachedQueue("personal")?.songs?.map { it.videoId })
        assertEquals(beforeBackoffCalls + 1, calls.get())

        // Further calls during backoff make zero requests and keep old cache.
        pf.refreshSlot("personal", force = true)
        pf.prewarmStartup()
        assertEquals(beforeBackoffCalls + 1, calls.get())

        // After 31min backoff lifts, swallowed transport-level 429 also triggers backoff.
        nowMs += RecommendationPrefetcher.RATE_LIMIT_BACKOFF_MS + 60_000L
        assertFalse(pf.isInRateLimitBackoff())
        failMode = 2
        assertFalse(pf.refreshSlot("personal", force = true))
        assertTrue("transport-level 405/406/429 signal must trigger backoff even if swallowed", pf.isInRateLimitBackoff())
        assertEquals(old.map { it.videoId }, pf.getCachedQueue("personal")?.songs?.map { it.videoId })
    }

    @Test
    fun consumptionPastSixtyPercentTriggersRefillOnlyAfterTenMinutesGrace() = runBlocking {
        val calls = AtomicInteger(0)
        val pf = newPrefetcher(generator = { key ->
            calls.incrementAndGet()
            batch("gen${calls.get()}", artistOffset = calls.get() * 50) to emptyMap()
        })
        assertTrue(pf.refreshSlot("personal", force = true))
        assertEquals(1, calls.get())

        // 70% consumed right after generation: 10min guard blocks premature refill.
        assertNull(pf.onConsumptionProgress("personal", 0.70f))
        assertEquals(1, calls.get())

        // 50% after 20min: below threshold, updates ratio but no refill yet.
        nowMs += 20L * 60L * 1000L
        assertNull(pf.onConsumptionProgress("personal", 0.50f))
        assertEquals(1, calls.get())

        // >=60% after grace window: triggers silent background generation for next batch.
        val job = pf.onConsumptionProgress("personal", 0.65f)
        assertNotNull(job)
        job!!.join()
        assertEquals(2, calls.get())
        assertEquals("gen2-0", pf.getCachedQueue("personal")?.songs?.first()?.videoId)
        // New cache version starts with consumedRatio reset so future cycles can refill again.
        assertTrue(pf.getCachedQueue("personal")!!.consumedRatio < 0.6f)
    }

    @Test
    fun t3FeedbackThresholdAndCooldownRefreshOnlyPersonalAndDiscovery() = runBlocking {
        val requested = mutableListOf<String>()
        val pf = newPrefetcher(generator = { key ->
            synchronized(requested) { requested += key }
            batch("k", count = 20, artistOffset = Random.nextInt(500)) to emptyMap()
        })
        repeat(4) { pf.recordEngagementSignal(isLike = false) }
        assertFalse(pf.tryBehavioralRefresh())
        assertTrue(requested.isEmpty())

        pf.recordEngagementSignal(isLike = false) // 5th complete/earlySkip
        assertTrue(pf.tryBehavioralRefresh())
        assertEquals(setOf("personal", "discovery"), requested.toSet())
        assertFalse("new_release must not be refreshed by feedback trigger" in requested)

        requested.clear()
        repeat(5) { pf.recordEngagementSignal(isLike = false) }
        assertFalse("within 20min cooldown feedback trigger must not fire", pf.tryBehavioralRefresh())
        assertTrue(requested.isEmpty())

        nowMs += 21L * 60L * 1000L
        repeat(3) { pf.recordEngagementSignal(isLike = true) } // 3 like changes
        assertTrue(pf.tryBehavioralRefresh())
        assertEquals(setOf("personal", "discovery"), requested.toSet())
    }

    @Test
    fun t1SkipsP2MoodsInDataSaverAndT2RefreshesNearExpirySlots() = runBlocking {
        val dataSaver = true
        val keys = mutableListOf<String>()
        val pf = newPrefetcher(
            generator = { key ->
                keys += key
                batch(key.take(3), count = 10, artistOffset = keys.size * 100) to emptyMap()
            },
            isDataSaver = { dataSaver },
        )
        pf.prewarmStartup()
        assertTrue("personal" in keys && "discovery" in keys && "new_release" in keys)
        assertFalse(keys.any { it.startsWith("mood:") })

        // Fresh personal at age 30min: T2 periodic should NOT refetch personal (remaining fresh > 30min).
        keys.clear()
        nowMs += 30L * 60L * 1000L
        pf.prewarmPeriodic()
        assertFalse("fresh slots must be skipped by T2 periodic warmup", "personal" in keys)

        // Advance to age 1h40m (remaining fresh 20min < 30min): T2 periodic refreshes personal.
        nowMs += 70L * 60L * 1000L
        pf.prewarmPeriodic()
        assertTrue("near-expiry slots (<30min remaining) must be refreshed by T2", "personal" in keys)
    }
}
