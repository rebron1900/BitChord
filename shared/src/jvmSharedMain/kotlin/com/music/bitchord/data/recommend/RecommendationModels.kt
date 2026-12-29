package com.music.bitchord.data.recommend

import com.music.bitchord.data.model.Song
import kotlinx.serialization.Serializable

/**
 * Local, implicit-feedback aggregates for one track (Hu, Koren & Volinsky 2008).
 *
 * Everything here is computed on-device and never uploaded. Counters are plain
 * aggregates; [RecommendationEngine] applies real elapsed-time half-life decay
 * and Bayesian smoothing when scoring.
 */
@Serializable
data class TrackSignal(
    val playMs: Long = 0L,
    val completes: Int = 0,
    val earlySkips: Int = 0,
    val midSkips: Int = 0,
    val lastPlayedAtMs: Long = 0L,
    val lastSkippedAtMs: Long = 0L,
    val lastEarlySkipAtMs: Long = 0L,
    val lastRecommendedAtMs: Long = 0L,
    val recommendedCount: Int = 0,
    val artistKeys: Set<String> = emptySet(),
)

/**
 * Aggregated artist-level feedback with a Beta(a, b) posterior for Thompson Sampling.
 */
@Serializable
data class ArtistSignal(
    val completes: Double = 0.0,
    val earlySkips: Double = 0.0,
    val midSkips: Double = 0.0,
    val likedCount: Double = 0.0,
    val playMs: Double = 0.0,
    val alpha: Double = 1.0,
    val beta: Double = 1.0,
    val lastPlayedAtMs: Long = 0L,
)

/** Beta posterior over how well a mood's recommendations have been received. */
@Serializable
data class MoodBandit(
    val alpha: Double = 1.0,
    val beta: Double = 1.0,
    val updatedAtMs: Long = 0L,
)

/**
 * Immutable point-in-time read model consumed by the pure ranking engine.
 * Keeping it a plain snapshot means ranking loops never touch disk or locks.
 */
data class FeedbackSnapshot(
    val tracks: Map<String, TrackSignal> = emptyMap(),
    val artists: Map<String, ArtistSignal> = emptyMap(),
    val likedIds: Set<String> = emptySet(),
    val moodBandits: Map<String, MoodBandit> = emptyMap(),
)

/** Taste sets shared with NetEase's existing [TasteProfile] shape, without package cycles. */
data class TasteSets(
    val likedSongIds: Set<String> = emptySet(),
    val recentSongIds: Set<String> = emptySet(),
    val dailySongIds: Set<String> = emptySet(),
    val likedArtistKeys: Set<String> = emptySet(),
    val recentArtistKeys: Set<String> = emptySet(),
    val dailyArtistKeys: Set<String> = emptySet(),
)

enum class StationMode { PERSONAL, DISCOVERY, NEW_RELEASE, MOOD, QUICK_PICKS }

/** The four calibrated buckets of Personal Station (Steck, RecSys 2018). */
enum class PersonalBucket { DAILY, FOR_YOU_AND_SIMI, FAVORITES_REVISIT, EXPLORE }

/**
 * A candidate entering the ranking pipeline, with its provenance.
 *
 * [sources] carries tags such as `daily`, `forYou`, `liked`, `recent`,
 * `simi:<seedId>`, `radio:<seedId>`, `style:<tag>`, `playlist:<id>`,
 * `newRelease`, `artistNew`, `chart`.
 */
data class RankCandidate(
    val song: Song,
    val sources: Set<String> = emptySet(),
    val seedHits: Int = 0,
    val seeds: Set<String> = emptySet(),
    val bucket: PersonalBucket? = null,
    val preferredArtist: Boolean = false,
)

/**
 * A candidate with its computed relevance score and metadata for MMR / SWR.
 */
data class ScoredCandidate(
    val song: Song,
    val score: Double,
    val sources: Set<String> = emptySet(),
    val seeds: Set<String> = emptySet(),
    val confidence: Double = 0.0,
    val exposedWithin24h: Boolean = false,
    val bucket: PersonalBucket? = null,
    val reasonTag: String = "",
)

/**
 * A persisted pre-generated station queue (Spec §4.1).
 *
 * Serialized on disk by an explicit DTO codec in `RecommendationPrefetcher`
 * because [Song] itself intentionally is not `@Serializable`.
 */
data class CachedQueue(
    val accountKey: String,
    val stationKey: String,
    val generatedAtMs: Long,
    val freshTtlMs: Long,
    val maxStaleMs: Long,
    val algorithmVersion: Int = 2,
    val songs: List<Song>,
    val consumedRatio: Float = 0f,
    val reasons: Map<String, String> = emptyMap(),
)
