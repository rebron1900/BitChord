package com.music.bitchord.data.recommend

import android.content.Context
import com.music.bitchord.data.LikeState
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Atomic file replacement helpers shared by local recommendation stores. */
internal object RecommendationDiskIo {
    fun writeAtomic(target: File, text: String) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent, target.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        }
    }

    fun readOrNull(file: File): String? = try {
        if (file.isFile) file.readText(Charsets.UTF_8) else null
    } catch (_: Throwable) {
        null
    }
}

/**
 * Local-only implicit listening feedback (Spec §3.2, §5.2).
 *
 * Keeps per-track play/complete/early-skip/mid-skip counts, exposure timestamps,
 * per-artist Beta posteriors and mood bandits in a small JSON file with atomic
 * writes and a hard capacity cap. Nothing is ever uploaded and it is excluded
 * from Android cloud backup / device transfer.
 *
 * `ListeningRecorder` only calls the skip/complete methods on real track switches
 * and true listening thresholds — never on pause/stop/app kill.
 */
class PlaybackFeedbackStore internal constructor(
    private val file: File?,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    @Serializable
    private data class StoredFeedback(
        val tracks: Map<String, TrackSignal> = emptyMap(),
        val artists: Map<String, ArtistSignal> = emptyMap(),
        val moodBandits: Map<String, MoodBandit> = emptyMap(),
    )

    private data class MemoryState(
        val tracks: Map<String, TrackSignal>,
        val artists: Map<String, ArtistSignal>,
        val moodBandits: Map<String, MoodBandit>,
    )

    @Volatile
    private var state: MemoryState = loadFromDisk()

    private val lock = Any()
    private val ioLock = Any()
    private val lastAsyncWriteMs = AtomicLong(0L)
    private val writeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "playback-feedback-store").apply { isDaemon = true }
    }

    /** Set by RecommendationPrefetcher to observe play-completion/skip and like signals. */
    @Volatile
    var onEngagement: ((isLikeEvent: Boolean) -> Unit)? = null

    /** Currently active mood station name (if playback came from a mood queue), for mood bandit feedback. */
    @Volatile
    var activeMoodName: String? = null

    fun snapshot(): FeedbackSnapshot {
        val s = state
        val likedIds = runCatching {
            LikeState.overrides.value.filterValues { it == LikeStatus.LIKE }.keys
        }.getOrDefault(emptySet())
        return FeedbackSnapshot(
            tracks = s.tracks,
            artists = s.artists,
            likedIds = likedIds,
            moodBandits = s.moodBandits,
        )
    }

    fun trackSignal(videoId: String): TrackSignal? = state.tracks[videoId]

    /** Accumulates actual audible milliseconds from the player's sampler. */
    fun recordPlayTime(song: Song, stepMs: Long, nowMs: Long = clock()) {
        if (stepMs <= 0L || song.videoId.isBlank()) return
        val keys = RecommendationEngine.artistKeys(song)
        synchronized(lock) {
            val cur = state.tracks[song.videoId] ?: TrackSignal(artistKeys = keys)
            val updated = cur.copy(
                playMs = cur.playMs + stepMs,
                lastPlayedAtMs = nowMs,
                artistKeys = if (cur.artistKeys.isEmpty()) keys else cur.artistKeys,
            )
            val nextTracks = pruneTracks(state.tracks + (song.videoId to updated), song.videoId)
            state = MemoryState(nextTracks, state.artists, state.moodBandits)
        }
        scheduleAsyncPersist()
    }

    fun recordComplete(song: Song, playedMs: Long, nowMs: Long = clock()) {
        if (song.videoId.isBlank()) return
        mutateTrackAndArtist(song, nowMs, isComplete = true, isEarlySkip = false, isMidSkip = false)
        updateMoodBandit(positive = true, nowMs = nowMs)
        scheduleAsyncPersist(force = true)
        onEngagement?.invoke(false)
    }

    fun recordEarlySkip(song: Song, playedMs: Long, nowMs: Long = clock()) {
        if (song.videoId.isBlank()) return
        mutateTrackAndArtist(song, nowMs, isComplete = false, isEarlySkip = true, isMidSkip = false)
        updateMoodBandit(positive = false, nowMs = nowMs)
        scheduleAsyncPersist(force = true)
        onEngagement?.invoke(false)
    }

    fun recordMidSkip(song: Song, playedMs: Long, nowMs: Long = clock()) {
        if (song.videoId.isBlank()) return
        mutateTrackAndArtist(song, nowMs, isComplete = false, isEarlySkip = false, isMidSkip = true)
        scheduleAsyncPersist(force = true)
    }

    /** Notification from UI like/unlike path (Spec T3: >=3 like changes trigger P0 refresh). */
    fun recordLikeChange() {
        scheduleAsyncPersist()
        onEngagement?.invoke(true)
    }

    /** Marks a batch of tracks as just recommended (exposure cooldown input). */
    fun recordRecommended(songIds: Collection<String>, nowMs: Long = clock()) {
        if (songIds.isEmpty()) return
        val ids = songIds.toSet()
        synchronized(lock) {
            val next = HashMap(state.tracks)
            for (id in ids) {
                if (id.isBlank()) continue
                val cur = next[id] ?: TrackSignal()
                next[id] = cur.copy(
                    lastRecommendedAtMs = nowMs,
                    recommendedCount = cur.recommendedCount + 1,
                )
            }
            state = MemoryState(pruneTracks(next, ids.firstOrNull()), state.artists, state.moodBandits)
        }
        scheduleAsyncPersist()
    }

    /** Blocks until all queued disk writes finish; used on lifecycle flush and tests. */
    fun flushNow() {
        try {
            writeExecutor.submit { persistSnapshot() }.get(10, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            persistSnapshot()
        }
    }

    private fun mutateTrackAndArtist(
        song: Song,
        nowMs: Long,
        isComplete: Boolean,
        isEarlySkip: Boolean,
        isMidSkip: Boolean,
    ) {
        val keys = RecommendationEngine.artistKeys(song)
        synchronized(lock) {
            val cur = state.tracks[song.videoId] ?: TrackSignal(artistKeys = keys)
            val updated = cur.copy(
                completes = cur.completes + if (isComplete) 1 else 0,
                earlySkips = cur.earlySkips + if (isEarlySkip) 1 else 0,
                midSkips = cur.midSkips + if (isMidSkip) 1 else 0,
                lastPlayedAtMs = nowMs,
                lastSkippedAtMs = if (isEarlySkip || isMidSkip) nowMs else cur.lastSkippedAtMs,
                lastEarlySkipAtMs = if (isEarlySkip) nowMs else cur.lastEarlySkipAtMs,
                artistKeys = if (cur.artistKeys.isEmpty()) keys else cur.artistKeys,
            )
            val nextArtists = HashMap(state.artists)
            val targetArtist = keys.firstOrNull()
            if (targetArtist != null) {
                nextArtists[targetArtist] = bumpArtist(
                    nextArtists[targetArtist],
                    completeDelta = if (isComplete) 1.0 else 0.0,
                    earlyDelta = if (isEarlySkip) 1.0 else 0.0,
                    midDelta = if (isMidSkip) 1.0 else 0.0,
                    nowMs = nowMs,
                )
            }
            val nextTracks = pruneTracks(state.tracks + (song.videoId to updated), song.videoId)
            state = MemoryState(nextTracks, pruneArtists(nextArtists), state.moodBandits)
        }
    }

    private fun bumpArtist(
        prev: ArtistSignal?,
        completeDelta: Double,
        earlyDelta: Double,
        midDelta: Double,
        nowMs: Long,
    ): ArtistSignal {
        val base = prev ?: ArtistSignal()
        val decay = if (base.lastPlayedAtMs > 0L) {
            RecommendationEngine.halfLifeWeight(nowMs - base.lastPlayedAtMs, RecommendationEngine.LONG_HALF_LIFE_MS)
        } else {
            1.0
        }
        val posPrior = (base.alpha - 1.0).coerceAtLeast(0.0) * decay
        val negPrior = (base.beta - 1.0).coerceAtLeast(0.0) * decay
        val alpha = (1.0 + posPrior + completeDelta * 1.2).coerceAtMost(60.0)
        val beta = (1.0 + negPrior + earlyDelta * 1.6 + midDelta * 0.6).coerceAtMost(60.0)
        return ArtistSignal(
            completes = base.completes + completeDelta,
            earlySkips = base.earlySkips + earlyDelta,
            midSkips = base.midSkips + midDelta,
            likedCount = base.likedCount,
            playMs = base.playMs,
            alpha = alpha,
            beta = beta,
            lastPlayedAtMs = nowMs,
        )
    }

    private fun updateMoodBandit(positive: Boolean, nowMs: Long) {
        val mood = activeMoodName ?: return
        synchronized(lock) {
            val prev = state.moodBandits[mood] ?: MoodBandit(updatedAtMs = nowMs)
            val decay = if (prev.updatedAtMs > 0L) {
                RecommendationEngine.halfLifeWeight(nowMs - prev.updatedAtMs, RecommendationEngine.LONG_HALF_LIFE_MS)
            } else {
                1.0
            }
            val a = (1.0 + (prev.alpha - 1.0) * decay + (if (positive) 1.0 else 0.0)).coerceAtMost(50.0)
            val b = (1.0 + (prev.beta - 1.0) * decay + (if (positive) 0.0 else 1.0)).coerceAtMost(50.0)
            state = MemoryState(
                state.tracks,
                state.artists,
                state.moodBandits + (mood to MoodBandit(a, b, nowMs)),
            )
        }
    }

    private fun pruneTracks(map: Map<String, TrackSignal>, protectedId: String?): Map<String, TrackSignal> {
        if (map.size <= MAX_TRACKS) return map
        val keep = map.entries
            .sortedByDescending { entry ->
                if (entry.key == protectedId) Long.MAX_VALUE
                else maxOf(entry.value.lastPlayedAtMs, entry.value.lastSkippedAtMs, entry.value.lastRecommendedAtMs)
            }
            .take(MAX_TRACKS)
            .associate { it.key to it.value }
        return keep
    }

    private fun pruneArtists(map: Map<String, ArtistSignal>): Map<String, ArtistSignal> {
        if (map.size <= MAX_ARTISTS) return map
        return map.entries.sortedByDescending { it.value.lastPlayedAtMs }.take(MAX_ARTISTS).associate { it.key to it.value }
    }

    private fun loadFromDisk(): MemoryState {
        val f = file ?: return MemoryState(emptyMap(), emptyMap(), emptyMap())
        val text = RecommendationDiskIo.readOrNull(f) ?: return MemoryState(emptyMap(), emptyMap(), emptyMap())
        val stored = runCatching { json.decodeFromString(StoredFeedback.serializer(), text) }.getOrNull()
            ?: return MemoryState(emptyMap(), emptyMap(), emptyMap())
        return MemoryState(stored.tracks, stored.artists, stored.moodBandits)
    }

    private fun persistSnapshot() {
        val f = file ?: return
        val snap = state
        val payload = StoredFeedback(snap.tracks, snap.artists, snap.moodBandits)
        synchronized(ioLock) {
            runCatching {
                RecommendationDiskIo.writeAtomic(f, json.encodeToString(StoredFeedback.serializer(), payload))
            }
        }
    }

    private fun scheduleAsyncPersist(force: Boolean = false) {
        if (file == null) return
        val now = System.currentTimeMillis()
        if (!force && now - lastAsyncWriteMs.get() < MIN_WRITE_INTERVAL_MS) return
        lastAsyncWriteMs.set(now)
        writeExecutor.execute { persistSnapshot() }
    }

    companion object {
        private const val MAX_TRACKS = 4_000
        private const val MAX_ARTISTS = 2_000
        private const val MIN_WRITE_INTERVAL_MS = 10_000L
        private const val FILE_NAME = "playback_feedback.json"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        @Volatile
        private var instance: PlaybackFeedbackStore? = null

        @JvmStatic
        fun init(context: Context): PlaybackFeedbackStore {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: PlaybackFeedbackStore(File(context.applicationContext.filesDir, FILE_NAME))
                    .also { instance = it }
            }
        }

        @JvmStatic
        fun current(): PlaybackFeedbackStore? = instance

        /** Test hook for attaching an isolated store to `ListeningRecorder`. */
        internal fun installInstanceForTest(store: PlaybackFeedbackStore?) {
            instance = store
        }
    }
}
