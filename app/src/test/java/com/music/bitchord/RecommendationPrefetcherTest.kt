package com.music.bitchord

import com.music.bitchord.data.TopPicks
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.TopPick
import com.music.bitchord.data.model.TopPickKind
import com.music.bitchord.data.model.TopPickMood
import com.music.bitchord.data.model.WatchTarget
import com.music.bitchord.data.netease.NeteaseException
import com.music.bitchord.data.netease.NeteaseRateLimitMonitor
import com.music.bitchord.data.recommend.PlaybackFeedbackStore
import com.music.bitchord.data.recommend.RecommendationPrefetcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class RecommendationPrefetcherTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private var nowMs = 1_800_000_000_000L

    @After
    fun tearDown() {
        PlaybackFeedbackStore.current()?.onEngagement = null
        PlaybackFeedbackStore.installInstanceForTest(null)
        com.music.bitchord.data.LikeState.clear()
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

    @Test
    fun inFlightOldAccountGenerationNeverWritesToNewAccountMemoryOrDisk() = runBlocking {
        var accountKey = "100:1"
        val startedA = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>()
        val fromA = batch("fromA")
        val liveB = batch("fromB")

        val pf = newPrefetcher(
            accountProvider = { accountKey },
            generator = { _ ->
                startedA.complete(Unit)
                releaseA.await() // simulate slow network ignoring cancellation
                fromA to emptyMap()
            },
        )

        val deferred = async(kotlinx.coroutines.Dispatchers.Default) {
            pf.refreshSlot("personal", force = true)
        }
        withTimeout(5_000) { startedA.await() }

        // Switch account while A's request is still in flight.
        accountKey = "200:2"
        assertEquals("200:2", pf.currentAccountKey())
        assertNull(pf.getCachedQueue("personal"))

        releaseA.complete(Unit)
        assertFalse("stale account generation must be rejected by epoch/account guard", withTimeout(5_000) { deferred.await() })
        pf.flushNow()
        assertNull("B must never see A's queue under its own account key", pf.getCachedQueue("personal"))
        assertNull(pf.immediateQueueForSWR("personal"))
        assertFalse("disk cache must not contain A's tracks after account switch", cacheFile().readText().contains("fromA-0"))

        // Live fallback started under one account that finishes after switching is also discarded.
        accountKey = "300:3"
        pf.ensureAccountCurrent()
        var switchDuringLive = false
        val liveOut = pf.resolveQueue("personal") {
            accountKey = "400:4"
            switchDuringLive = true
            liveB
        }
        assertTrue(switchDuringLive)
        assertEquals(liveB.map { it.videoId }, liveOut.map { it.videoId })
        pf.flushNow()
        assertNull("live fallback must not be stored under a different account after mid-flight change", pf.getCachedQueue("personal"))
        assertFalse(cacheFile().readText().contains("fromB-0"))
    }

    @Test
    fun discoverySwrFiltersNewPlaysAndLikesAndFallsBackWhenDepleted() = runBlocking {
        val store = PlaybackFeedbackStore(file = null)
        PlaybackFeedbackStore.installInstanceForTest(store)
        val tracks = batch("disc", count = 30)
        val pf = newPrefetcher(generator = { key ->
            if (key == RecommendationPrefetcher.STATION_DISCOVERY) tracks to emptyMap() else batch("other") to emptyMap()
        })
        assertTrue(pf.refreshSlot(RecommendationPrefetcher.STATION_DISCOVERY, force = true))

        // Songs played after pre-generation and newly liked songs are excluded on cache read.
        nowMs += 1_000L
        store.recordPlayTime(tracks[0], 20_000L, nowMs)
        store.recordPlayTime(tracks[1], 5_000L, nowMs)
        com.music.bitchord.data.LikeState.set(tracks[2].videoId, com.music.bitchord.data.model.LikeStatus.LIKE)

        val filtered = pf.immediateQueueForSWR(RecommendationPrefetcher.STATION_DISCOVERY)
        assertNotNull(filtered)
        val ids = filtered!!.map { it.videoId }.toSet()
        assertEquals(27, ids.size)
        assertFalse(tracks[0].videoId in ids)
        assertFalse(tracks[1].videoId in ids)
        assertFalse(tracks[2].videoId in ids)

        // Deplete below minimum usable queue (leave only 5 of 30 unplayed): must not serve as hit.
        for (i in 3 until 25) store.recordPlayTime(tracks[i], 10_000L, nowMs)
        assertNull(pf.immediateQueueForSWR(RecommendationPrefetcher.STATION_DISCOVERY))

        val liveFresh = batch("live-disc", count = 30)
        val resolved = pf.resolveQueue(RecommendationPrefetcher.STATION_DISCOVERY) { liveFresh }
        assertEquals(liveFresh.map { it.videoId }, resolved.map { it.videoId })
    }

    @Test
    fun consumptionRefillFailureOrBackoffReleasesLatchAndRetriesAfterRecovery() = runBlocking {
        val calls = AtomicInteger(0)
        var failWithRateLimit = false
        val pf = newPrefetcher(generator = { _ ->
            val n = calls.incrementAndGet()
            if (failWithRateLimit) {
                throw NeteaseException("rate limited", 429, NeteaseException.Kind.RATE_LIMITED)
            }
            if (n == 1) batch("gen1") to emptyMap() else batch("gen$n") to emptyMap()
        })
        assertTrue(pf.refreshSlot("personal", force = true))
        nowMs += 20L * 60L * 1000L // past 10min grace

        failWithRateLimit = true
        val failedJob = pf.onConsumptionProgress("personal", 0.65f)
        assertNotNull(failedJob)
        failedJob!!.join()
        assertTrue("429 during refill must enter rate-limit backoff", pf.isInRateLimitBackoff())
        assertTrue("failed refill must not latch consumedRatio >= 0.6", pf.getCachedQueue("personal")!!.consumedRatio < 0.6f)
        assertEquals("gen1-0", pf.getCachedQueue("personal")?.songs?.first()?.videoId)

        // While still in backoff, subsequent ticks do not spam network.
        val callsAtBackoff = calls.get()
        pf.onConsumptionProgress("personal", 0.70f)?.join()
        assertEquals(callsAtBackoff, calls.get())

        // After backoff lifts, next consumption tick retries and succeeds.
        nowMs += RecommendationPrefetcher.RATE_LIMIT_BACKOFF_MS + 60_000L
        failWithRateLimit = false
        val retryJob = pf.onConsumptionProgress("personal", 0.70f)
        assertNotNull("retry after backoff/network recovery must trigger a new refill job", retryJob)
        retryJob!!.join()
        assertEquals(callsAtBackoff + 1, calls.get())
        assertEquals("gen3-0", pf.getCachedQueue("personal")?.songs?.first()?.videoId)
    }

    @Test
    fun topPicksLiveQueueCapturesTokenBeforeRequestAndRejectsLateOldAccountResult() = runBlocking {
        val prevCached = TopPicks.cachedQueueProvider
        val prevContext = TopPicks.liveQueueContextProvider
        val prevListener = TopPicks.liveQueueListener
        try {
            var accountKey = "100:1"
            val liveA = batch("liveA")
            val liveB = batch("liveB")
            val pf = newPrefetcher(
                accountProvider = { accountKey },
                generator = { _ -> error("prefetch generator must not run in live queue test") },
            )
            TopPicks.cachedQueueProvider = { pick -> pf.cachedQueueForPick(pick) }
            TopPicks.liveQueueContextProvider = { pf.captureAccountToken() }
            TopPicks.liveQueueListener = { pick, songs, token ->
                pf.cacheLiveQueueForPick(pick, songs, token)
            }

            val pick = TopPick(
                kind = TopPickKind.PERSONAL_STATION,
                title = "Personal",
                watch = WatchTarget(playlistId = "ncm-mix:supermix"),
            )
            val liveStarted = CompletableDeferred<Unit>()
            val releaseLiveA = CompletableDeferred<Unit>()
            val liveCallA = async(kotlinx.coroutines.Dispatchers.Default) {
                TopPicks.queue(pick, liveGenerator = { _ ->
                    liveStarted.complete(Unit)
                    releaseLiveA.await() // slow network: account switches while suspended
                    Result.success(liveA)
                })
            }

            withTimeout(5_000) { liveStarted.await() }
            // Do NOT call pf methods here: only change the account provider value so
            // cacheLiveQueueForPick itself is the first to observe the account change.
            accountKey = "200:2"
            releaseLiveA.complete(Unit)

            val returnedA = withTimeout(5_000) { liveCallA.await() }.getOrThrow()
            assertEquals("caller still receives the queue it requested", liveA.map { it.videoId }, returnedA.map { it.videoId })
            pf.flushNow()
            assertNull("B must never see A's late live queue in memory", pf.getCachedQueue(RecommendationPrefetcher.STATION_PERSONAL))
            assertNull(pf.immediateQueueForSWR(RecommendationPrefetcher.STATION_PERSONAL))
            assertTrue(cacheFile().isFile)
            assertFalse("disk cache must not contain A's late live tracks under B", cacheFile().readText().contains("liveA-0"))
            val reloadedB = newPrefetcher(accountProvider = { "200:2" }, generator = { _ -> emptyList<Song>() to emptyMap() })
            assertNull(reloadedB.getCachedQueue(RecommendationPrefetcher.STATION_PERSONAL))

            // Same-account live generation still populates both memory and disk cache.
            val returnedB = TopPicks.queue(pick, liveGenerator = { _ -> Result.success(liveB) }).getOrThrow()
            assertEquals(liveB.map { it.videoId }, returnedB.map { it.videoId })
            assertEquals(liveB.map { it.videoId }, pf.immediateQueueForSWR(RecommendationPrefetcher.STATION_PERSONAL)?.map { it.videoId })
            pf.flushNow()
            assertTrue(cacheFile().readText().contains("liveB-0"))
            val reloadedAfterB = newPrefetcher(accountProvider = { "200:2" }, generator = { _ -> emptyList<Song>() to emptyMap() })
            assertEquals(liveB.map { it.videoId }, reloadedAfterB.getCachedQueue(RecommendationPrefetcher.STATION_PERSONAL)?.songs?.map { it.videoId })

            // Missing/foreign token is rejected rather than falling back to current account.
            pf.cacheLiveQueueForPick(pick, liveA, null)
            assertEquals(liveB.map { it.videoId }, pf.getCachedQueue(RecommendationPrefetcher.STATION_PERSONAL)?.songs?.map { it.videoId })
        } finally {
            TopPicks.cachedQueueProvider = prevCached
            TopPicks.liveQueueContextProvider = prevContext
            TopPicks.liveQueueListener = prevListener
        }
    }

    @Test
    fun consumptionRefillNonRateLimitFailureCoolsDownFiveMinutesBeforeRetry() = runBlocking {
        val calls = AtomicInteger(0)
        var failNormal = false
        val pf = newPrefetcher(generator = { _ ->
            val n = calls.incrementAndGet()
            if (failNormal) throw IOException("network timeout")
            batch("gen$n") to emptyMap()
        })
        assertTrue(pf.refreshSlot("personal", force = true))
        assertEquals(1, calls.get())
        nowMs += 20L * 60L * 1000L // past 10min grace window

        failNormal = true
        val failedJob = pf.onConsumptionProgress("personal", 0.65f)
        assertNotNull(failedJob)
        failedJob!!.join()
        assertEquals(2, calls.get())
        assertFalse("plain IOException must not trigger 30min rate-limit backoff", pf.isInRateLimitBackoff())
        assertEquals("gen1-0", pf.getCachedQueue("personal")?.songs?.first()?.videoId)

        // Ticks inside 5min cooldown are suppressed (and do not push cooldown forward).
        nowMs += 60_000L // +1min since failure
        assertNull(pf.onConsumptionProgress("personal", 0.70f))
        nowMs += 3L * 60L * 1000L + 50_000L // +4m50s since failure
        assertNull(pf.onConsumptionProgress("personal", 0.80f))
        assertEquals("no refill retries during 5min failure cooldown", 2, calls.get())

        // After 5min cooldown expires, retry runs and succeeds.
        nowMs += 20_000L // +5m10s since failure
        failNormal = false
        val retryJob = pf.onConsumptionProgress("personal", 0.85f)
        assertNotNull("refill must retry once 5min failure cooldown expires", retryJob)
        retryJob!!.join()
        assertEquals(3, calls.get())
        assertEquals("gen3-0", pf.getCachedQueue("personal")?.songs?.first()?.videoId)
    }

    @Test
    fun quickPicksSlotIsNotWarmedByT1OrT2UntilConsumed() = runBlocking {
        val requested = mutableListOf<String>()
        val pf = newPrefetcher(generator = { key ->
            synchronized(requested) { requested += key }
            batch(key.take(4)) to emptyMap()
        })
        pf.prewarmStartup()
        nowMs += 3L * 3_600_000L
        pf.prewarmPeriodic()
        assertTrue(RecommendationPrefetcher.STATION_PERSONAL in requested)
        assertTrue(RecommendationPrefetcher.STATION_NEW_RELEASE in requested)
        assertFalse("dead quick_picks slot must not consume prewarm budget", RecommendationPrefetcher.STATION_QUICK_PICKS in requested)
    }

    @Test
    fun behavioralRefreshKeepsCountersOnFailureSoRetrySucceeds() = runBlocking {
        var failNow = true
        val refreshed = mutableListOf<String>()
        val pf = newPrefetcher(generator = { key ->
            if (failNow) emptyList<Song>() to emptyMap()
            else {
                refreshed += key
                batch("ok") to emptyMap()
            }
        })
        repeat(5) { pf.recordEngagementSignal(isLike = false) }
        assertFalse(pf.tryBehavioralRefresh())
        assertTrue(refreshed.isEmpty())

        // Immediately retry (no cooldown should have been recorded on failure).
        failNow = false
        assertTrue(pf.tryBehavioralRefresh())
        assertEquals(setOf("personal", "discovery"), refreshed.toSet())
    }
}
