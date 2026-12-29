package com.music.bitchord

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.recommend.PlaybackFeedbackStore
import com.music.bitchord.data.stats.ListeningRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class ListeningRecorderFeedbackTest {

    private var nowMs = 1_000_000L
    private lateinit var store: PlaybackFeedbackStore

    private fun song(id: String) = Song(
        videoId = id, // short non-YouTube id so enriched() never launches lookups
        title = "Song $id",
        artist = "Artist $id",
        thumbnailUrl = null,
        artistId = "ncmart:a-$id",
    )

    private fun advanceMs(deltaMs: Long, target: Song, durationMs: Long) {
        val end = nowMs + deltaMs
        while (nowMs < end) {
            nowMs = minOf(end, nowMs + 5_000L) // 5s ticks stay under MAX_STEP_MS (8s)
            ListeningRecorder.onSample(target, durationMs)
        }
    }

    @Before
    fun setUp() {
        store = PlaybackFeedbackStore(file = null)
        PlaybackFeedbackStore.installInstanceForTest(store)
        ListeningRecorder.resetForTest()
        ListeningRecorder.nowProvider = { nowMs }
    }

    @After
    fun tearDown() {
        ListeningRecorder.resetForTest()
        PlaybackFeedbackStore.installInstanceForTest(null)
    }

    @Test
    fun skipBetween25sFloorAndThresholdBucketsEarlyVsMidCorrectly() {
        val a = song("nc-a1")
        val b = song("nc-b1")
        // <1.5s instant pass / buffer: never a skip.
        ListeningRecorder.onSample(a, 180_000L)
        nowMs += 1_000L
        ListeningRecorder.onSample(b, 180_000L)
        assertEquals(0, store.trackSignal("nc-a1")?.earlySkips ?: 0)
        assertEquals(0, store.trackSignal("nc-a1")?.midSkips ?: 0)

        // Early skip at 12s (<25s and >=1.5s).
        advanceMs(12_000L, b, 180_000L)
        val c = song("nc-c1")
        ListeningRecorder.onSample(c, 180_000L)
        assertEquals(1, store.trackSignal("nc-b1")?.earlySkips)
        assertEquals(0, store.trackSignal("nc-b1")?.midSkips ?: 0)

        // Mid skip at 40s (>=25s and < half-length 90s threshold).
        advanceMs(40_000L, c, 180_000L)
        val d = song("nc-d1")
        ListeningRecorder.onSample(d, 180_000L)
        assertEquals(1, store.trackSignal("nc-c1")?.midSkips)
        assertEquals(0, store.trackSignal("nc-c1")?.earlySkips ?: 0)
    }

    @Test
    fun pauseStopNeverRecordsSkipAndNextResumeDoesNotCountPausedTime() {
        val a = song("nc-pause")
        ListeningRecorder.onSample(a, 180_000L)
        advanceMs(10_000L, a, 180_000L)
        ListeningRecorder.onStopped()
        nowMs += 3_600_000L // paused for an hour
        ListeningRecorder.onSample(a, 180_000L) // anchor tick, contributes nothing

        assertEquals(0, store.trackSignal("nc-pause")?.earlySkips ?: 0)
        assertEquals(0, store.trackSignal("nc-pause")?.midSkips ?: 0)
        assertEquals(10_000L, store.trackSignal("nc-pause")?.playMs ?: 0L)
    }

    @Test
    fun completionThresholdAndEightyPercentRuleRecordCompleteOncePerTrackPlay() {
        // 180s song: countsAsPlay threshold = min(90s, 240s) = 90s -> complete at ~95s.
        val a = song("nc-full1")
        ListeningRecorder.onSample(a, 180_000L)
        advanceMs(95_000L, a, 180_000L)
        assertEquals(1, store.trackSignal("nc-full1")?.completes)
        advanceMs(30_000L, a, 180_000L)
        assertEquals("completes must not increment on subsequent ticks", 1, store.trackSignal("nc-full1")?.completes)

        // 400s song: play threshold = 200s, 80% capped at 180s -> completes at 180s via 80% rule.
        val longSong = song("nc-long")
        ListeningRecorder.onSample(longSong, 400_000L)
        advanceMs(180_000L, longSong, 400_000L)
        assertEquals(1, store.trackSignal("nc-long")?.completes)

        // Completed track later auto-advances without being misclassified as a skip.
        ListeningRecorder.onSample(song("nc-next"), 180_000L)
        assertEquals(0, store.trackSignal("nc-long")?.midSkips ?: 0)
        assertEquals(0, store.trackSignal("nc-long")?.earlySkips ?: 0)
    }
}
