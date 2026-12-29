package com.music.bitchord.data.recommend

import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.TopPickMood
import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.random.Random

class RecommendationEngineTest {

    private val nowMs = 1_800_000_000_000L
    private val dayMs = 24L * 60L * 60L * 1000L

    private fun song(id: String, artistId: String = "ncmart:$id", album: String? = null) = Song(
        videoId = id,
        title = "Track $id",
        artist = "Artist $artistId",
        thumbnailUrl = null,
        artistId = artistId,
        artists = listOf(ArtistRef("Artist $artistId", artistId)),
        albumId = album?.let { "ncmal:$it" },
        albumName = album,
    )

    private fun scored(id: String, artistId: String, score: Double, confidence: Double = 0.0, exposed24h: Boolean = false, bucket: PersonalBucket? = null) =
        ScoredCandidate(
            song = song(id, artistId),
            score = score,
            confidence = confidence,
            exposedWithin24h = exposed24h,
            bucket = bucket,
        )

    @Test
    fun halfLifeDecayMatchesTrueElapsedTimeAndHandlesNonPositiveDelta() {
        assertEquals(0.5, RecommendationEngine.halfLifeWeight(dayMs, RecommendationEngine.FATIGUE_HALF_LIFE_MS), 1e-9)
        assertEquals(0.5, RecommendationEngine.halfLifeWeight(3 * dayMs, RecommendationEngine.SHORT_HALF_LIFE_MS), 1e-9)
        assertEquals(0.5, RecommendationEngine.halfLifeWeight(30 * dayMs, RecommendationEngine.LONG_HALF_LIFE_MS), 1e-9)
        assertEquals(1.0, RecommendationEngine.halfLifeWeight(0L, RecommendationEngine.SHORT_HALF_LIFE_MS), 0.0)
        assertEquals(1.0, RecommendationEngine.halfLifeWeight(-5_000L, RecommendationEngine.LONG_HALF_LIFE_MS), 0.0)
        // 1 day elapsed on a 30-day half-life barely decays (unlike fixed 0.6 per build).
        assertEquals(Math.pow(2.0, -1.0 / 30.0), RecommendationEngine.halfLifeWeight(dayMs, RecommendationEngine.LONG_HALF_LIFE_MS), 1e-9)
    }

    @Test
    fun implicitRateSmoothsFeedbackAndSkipSuppressionRespectsWindowAndLikes() {
        assertEquals(0.5, RecommendationEngine.implicitRate(null, liked = false), 1e-9)
        val good = TrackSignal(completes = 5, playMs = 900_000L)
        val bad = TrackSignal(earlySkips = 4, playMs = 20_000L)
        assertTrue(RecommendationEngine.implicitRate(good, false) > 0.5)
        assertTrue(RecommendationEngine.implicitRate(bad, false) < 0.5)

        val suppressed = TrackSignal(earlySkips = 2, completes = 0, lastEarlySkipAtMs = nowMs - 3600_000L)
        assertTrue(RecommendationEngine.isSkipSuppressed(suppressed, liked = false, nowMs = nowMs))
        assertFalse(RecommendationEngine.isSkipSuppressed(suppressed, liked = true, nowMs = nowMs))
        assertFalse(RecommendationEngine.isSkipSuppressed(suppressed.copy(completes = 1), liked = false, nowMs = nowMs))
        assertFalse(RecommendationEngine.isSkipSuppressed(suppressed.copy(earlySkips = 1), liked = false, nowMs = nowMs))
        assertFalse(
            RecommendationEngine.isSkipSuppressed(
                suppressed.copy(lastEarlySkipAtMs = nowMs - 8 * dayMs),
                liked = false,
                nowMs = nowMs,
            ),
        )
    }

    @Test
    fun multiSeedConsensusOutranksIsolatedCandidates() {
        assertEquals(0.0, RecommendationEngine.consensusScore(0), 0.0)
        val oneHit = RecommendationEngine.consensusScore(1, maxSeeds = 4)
        val twoHits = RecommendationEngine.consensusScore(2, maxSeeds = 4)
        val threeHits = RecommendationEngine.consensusScore(3, maxSeeds = 4)
        assertTrue(twoHits > oneHit + 0.15, "2+ seed consensus must clearly beat isolated hits")
        assertTrue(threeHits > twoHits)

        val s = song("c1")
        val consensus = RecommendationEngine.scoreCandidate(
            RankCandidate(s, sources = setOf("simi:1", "radio:2", "simi:3"), seedHits = 3),
            FeedbackSnapshot(), nowMs, StationMode.DISCOVERY,
        )
        val isolated = RecommendationEngine.scoreCandidate(
            RankCandidate(s, sources = setOf("simi:9"), seedHits = 1),
            FeedbackSnapshot(), nowMs, StationMode.DISCOVERY,
        )
        assertTrue(consensus > isolated, "multi-source consensus candidate must outscore isolated one")
    }

    @Test
    fun discoverySeedSelectionExcludesEarlySkippedTracksAndDiversifiesArtists() {
        val skippedSeed = song("skip1", "ncmart:bad")
        val recent = listOf(skippedSeed) + (1..12).map { song("r$it", "ncmart:$it") }
        val snapshot = FeedbackSnapshot(
            tracks = mapOf("skip1" to TrackSignal(earlySkips = 4, completes = 0, lastEarlySkipAtMs = nowMs)),
        )
        for (seed in 1L..20L) {
            val picked = RecommendationEngine.selectDiscoverySeeds(
                liked = emptyList(),
                recent = recent,
                snapshot = snapshot,
                nowMs = nowMs,
                count = 4,
                random = Random(seed),
            )
            assertEquals(4, picked.size)
            assertFalse(picked.any { it.videoId == "skip1" }, "skip-suppressed track must never be a Discovery seed")
            assertEquals(picked.size, picked.map { RecommendationEngine.artistKey(it) }.distinct().size)
        }
    }

    @Test
    fun mmrRerankKeepsSpacingAndNeverDropsTracksWhenPoolIsAmple() {
        val pool = (0 until 30).map { i ->
            scored("s$i", artistId = "ncmart:${i % 10}", score = 0.5 + (i % 5) * 0.01)
        }
        val ranked = RecommendationEngine.mmrRerank(
            candidates = pool,
            limit = 30,
            lambda = RecommendationEngine.LAMBDA_PERSONAL,
            artistGap = 3,
            albumGap = 4,
        )
        assertEquals(30, ranked.size)
        assertEquals(30, ranked.map { it.song.videoId }.distinct().size)
        // With 10 artists x 3 tracks the hard gap is satisfiable everywhere, or only relaxed at tail.
        for (i in 1 until ranked.size) {
            assertTrue(
                RecommendationEngine.artistKey(ranked[i - 1].song) != RecommendationEngine.artistKey(ranked[i].song),
                "adjacent tracks must not share an artist when pool has 10 artists (index $i)",
            )
        }
        val spacedPairs = (0 until ranked.size).sumOf { i ->
            ((i + 1) until minOf(ranked.size, i + 4)).count { j ->
                RecommendationEngine.artistKey(ranked[i].song) != RecommendationEngine.artistKey(ranked[j].song)
            }
        }
        assertTrue(spacedPairs >= 78, "artistGap=3 should hold for the overwhelming majority of windows: $spacedPairs")
    }

    @Test
    fun mmrRerankRelaxesGapsInsteadOfReturningEmptyOnTinyOrSingleArtistPools() {
        val oneArtist = listOf(scored("a1", "ncmart:x", 0.9), scored("a2", "ncmart:x", 0.8), scored("a3", "ncmart:x", 0.7))
        val ranked = RecommendationEngine.mmrRerank(oneArtist, limit = 10, lambda = 0.7, artistGap = 4, albumGap = 4)
        assertEquals(setOf("a1", "a2", "a3"), ranked.map { it.song.videoId }.toSet())

        val repeatedPool = (1..20).map { scored("dup$it", "ncmart:1", 0.5) }
        val all = RecommendationEngine.mmrRerank(repeatedPool, limit = 60, lambda = 0.7, strictCap = false)
        assertEquals(20, all.size, "limit > pool size must return every distinct candidate once")
    }

    @Test
    fun personalStationCalibratesBucketsAndRefillsShortfallElastically() {
        val scored = ArrayList<ScoredCandidate>()
        PersonalBucket.entries.forEach { b ->
            val prefix = b.name.take(3)
            repeat(40) { i ->
                scored += scored("$prefix$i", artistId = "ncmart:${prefix}_${i % 20}", score = 0.6 + i * 0.001, bucket = b)
            }
        }
        val calibrated = RecommendationEngine.calibratedPersonalRerank(scored, limit = 60, maxPerArtist = 3)
        assertEquals(60, calibrated.size)
        assertEquals(21, calibrated.count { it.bucket == PersonalBucket.DAILY })
        assertEquals(15, calibrated.count { it.bucket == PersonalBucket.FOR_YOU_AND_SIMI })
        assertEquals(15, calibrated.count { it.bucket == PersonalBucket.FAVORITES_REVISIT })
        assertEquals(9, calibrated.count { it.bucket == PersonalBucket.EXPLORE })

        // Starve DAILY down to 2 tracks: elastic refill keeps 60 total.
        val starved = scored.filter { it.bucket != PersonalBucket.DAILY } + scored.filter { it.bucket == PersonalBucket.DAILY }.take(2)
        val refilled = RecommendationEngine.calibratedPersonalRerank(starved, limit = 60, maxPerArtist = 3)
        assertEquals(60, refilled.size)
        assertEquals(2, refilled.count { it.bucket == PersonalBucket.DAILY })
        assertEquals(58, refilled.count { it.bucket != PersonalBucket.DAILY })
    }

    @Test
    fun thompsonSamplingBalancesExploitationAndExploration() {
        var highWins = 0
        var lowWins = 0
        for (seed in 1L..400L) {
            // Two plausible arms with overlapping posteriors (means 0.8 vs 0.6).
            val high = RecommendationEngine.sampleBeta(8.0, 2.0, Random(seed * 13 + 5))
            val low = RecommendationEngine.sampleBeta(6.0, 4.0, Random(seed * 31 + 9))
            if (high > low) highWins++ else lowWins++
        }
        assertTrue(highWins > lowWins, "arm with higher posterior mean should be exploited more often: high=$highWins low=$lowWins")
        assertTrue(lowWins >= 35, "exploration must still pull the runner-up arm regularly: low=$lowWins/400")
    }

    @Test
    fun firstThreeHookFavorsHighConfidenceUnexposedTracks() {
        val pool = listOf(
            scored("boring-high", "ncmart:1", score = 0.66, confidence = 0.05, exposed24h = true),
            scored("hook", "ncmart:2", score = 0.58, confidence = 0.92, exposed24h = false),
            scored("boring-mid", "ncmart:3", score = 0.64, confidence = 0.1, exposed24h = true),
        ) + (4..20).map { scored("f$it", "ncmart:$it", score = 0.4, confidence = 0.0) }
        val ranked = RecommendationEngine.mmrRerank(pool, limit = 10, lambda = RecommendationEngine.LAMBDA_PERSONAL)
        assertTrue("hook" in ranked.take(3).map { it.song.videoId }, "hook track must land in first 3: ${ranked.take(3).map { it.song.videoId }}")
        val hookIdx = ranked.indexOfFirst { it.song.videoId == "hook" }
        val boringIdx = ranked.indexOfFirst { it.song.videoId == "boring-high" }
        assertTrue(hookIdx < boringIdx, "confident unexposed hook should precede recently exposed track")
    }

    @Test
    fun fatiguePenaltySuppressesRecentPlaysAndRecoversAfter72Hours() {
        val s = song("f")
        val freshCand = RankCandidate(s)
        val baseScore = RecommendationEngine.scoreCandidate(freshCand, FeedbackSnapshot(), nowMs, StationMode.PERSONAL)
        val justPlayed = FeedbackSnapshot(tracks = mapOf("f" to TrackSignal(lastPlayedAtMs = nowMs - 2 * 3600_000L, playMs = 180_000L, completes = 1)))
        val after72h = FeedbackSnapshot(tracks = mapOf("f" to TrackSignal(lastPlayedAtMs = nowMs - 72 * 3600_000L, playMs = 180_000L, completes = 1)))
        val recentScore = RecommendationEngine.scoreCandidate(freshCand, justPlayed, nowMs, StationMode.PERSONAL)
        val laterScore = RecommendationEngine.scoreCandidate(freshCand, after72h, nowMs, StationMode.PERSONAL)
        assertTrue(recentScore < baseScore, "recent play must reduce score")
        assertTrue(laterScore > recentScore, "72h cooldown should substantially recover score: later=$laterScore recent=$recentScore")
        assertTrue(abs(RecommendationEngine.playFatigue(after72h.tracks["f"], nowMs) - 0.125) < 0.01)
    }

    @Test
    fun moodSelectionCombinesHourHistogramAndBanditPosteriors() {
        val now = LocalDateTime.of(2026, 12, 28, 10, 0) // 10:00 -> FOCUS suited
        val bandits = mapOf(TopPickMood.FOCUS.name to MoodBandit(alpha = 30.0, beta = 1.0, updatedAtMs = nowMs))
        val histogram = MutableList(24) { 10_000L }.apply { this[10] = 200_000L }
        var focusCount = 0
        val draws = 400
        for (seed in 1L..draws) {
            val mood = RecommendationEngine.moodFor(now, histogram, bandits, Random(seed), nowMs)
            assertTrue(mood.isCoreMood)
            if (mood == TopPickMood.FOCUS) focusCount++
        }
        assertTrue(focusCount > draws * 0.3, "strong FOCUS bandit + high hour activity should lead often: $focusCount/$draws")

        // Legacy overload without histogram/bandit keeps prior behavior and returns a core mood.
        val legacy = RecommendationEngine.moodFor(now, emptyList(), emptyMap(), Random(1), nowMs)
        assertTrue(legacy.isCoreMood)
    }

    @Test
    fun moodSelectionHourHistogramChangesDistributionBetweenHighAndLowActivity() {
        val now = LocalDateTime.of(2026, 12, 28, 10, 0) // 10:00 -> FOCUS / FEEL_GOOD / ENERGY suited
        val suitedNames = RecommendationEngine.suitedMoodsForHour(now.hour).map { it.name }.toSet()
        val highActivity = MutableList(24) { 10_000L }.apply { this[10] = 400_000L }
        val lowActivity = MutableList(24) { 10_000L }.apply { this[10] = 100L }
        val draws = 4_000

        val highSuited = (1L..draws).count { seed ->
            RecommendationEngine.moodFor(now, highActivity, emptyMap(), Random(seed), nowMs).name in suitedNames
        }
        val lowSuited = (1L..draws).count { seed ->
            RecommendationEngine.moodFor(now, lowActivity, emptyMap(), Random(seed), nowMs).name in suitedNames
        }
        val highShare = highSuited.toDouble() / draws
        val lowShare = lowSuited.toDouble() / draws
        assertTrue(
            highShare - lowShare > 0.2,
            "hour histogram must modulate suited-vs-other distribution, not cancel out: high=$highShare low=$lowShare",
        )
    }

    @Test
    fun skipPenaltyUsesProvidedNowMsForSuppressionWindow() {
        val signal = TrackSignal(earlySkips = 2, completes = 0, lastEarlySkipAtMs = nowMs)
        val activeWindow = RecommendationEngine.skipPenalty(signal, false, FeedbackSnapshot(), nowMs = nowMs)
        val expiredWindow = RecommendationEngine.skipPenalty(
            signal,
            false,
            FeedbackSnapshot(),
            nowMs = nowMs + RecommendationEngine.SKIP_SUPPRESSION_WINDOW_MS + 60_000L,
        )
        assertTrue(activeWindow > expiredWindow, "suppressedBoost must follow passed nowMs: active=$activeWindow expired=$expiredWindow")
    }
}
