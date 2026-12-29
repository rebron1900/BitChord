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

    @Test
    fun pauseResumeThenSwitchKeepsCumulativeSessionAndDoesNotMisclassifyEarlySkip() {
        // Reviewer case 1: 180s track, 80s played -> pause -> resume -> 20s more -> switch.
        val a = song("nc-pr-1")
        ListeningRecorder.onSample(a, 180_000L)
        advanceMs(80_000L, a, 180_000L)
        ListeningRecorder.onStopped()
        nowMs += 3_600_000L // paused for an hour
        ListeningRecorder.onSample(a, 180_000L) // resume anchor, adds 0ms
        advanceMs(20_000L, a, 180_000L) // total audible = 100s (reaches 90s threshold)
        ListeningRecorder.onSample(song("nc-pr-2"), 180_000L)

        assertEquals(0, store.trackSignal("nc-pr-1")?.earlySkips ?: 0)
        assertEquals(0, store.trackSignal("nc-pr-1")?.midSkips ?: 0)
        assertEquals(100_000L, store.trackSignal("nc-pr-1")?.playMs)

        // Also verify sub-threshold case: 40s + 20s on a 400s track (threshold 200s) ->
        // cumulative 60s is a midSkip (not earlySkip) and pause hour adds nothing.
        val longA = song("nc-pr-long")
        ListeningRecorder.onSample(longA, 400_000L)
        advanceMs(40_000L, longA, 400_000L)
        ListeningRecorder.onStopped()
        nowMs += 3_600_000L
        ListeningRecorder.onSample(longA, 400_000L)
        advanceMs(20_000L, longA, 400_000L)
        ListeningRecorder.onSample(song("nc-pr-3"), 180_000L)
        assertEquals(0, store.trackSignal("nc-pr-long")?.earlySkips ?: 0)
        assertEquals(1, store.trackSignal("nc-pr-long")?.midSkips)
        assertEquals(60_000L, store.trackSignal("nc-pr-long")?.playMs)
    }

    @Test
    fun longTrackCompleteThenPauseAndResumeDoesNotRecordSecondComplete() {
        val longSong = song("nc-pc-long")
        ListeningRecorder.onSample(longSong, 400_000L)
        advanceMs(180_000L, longSong, 400_000L) // 80% of 400s capped at 180s -> complete #1
        assertEquals(1, store.trackSignal("nc-pc-long")?.completes)
        advanceMs(20_000L, longSong, 400_000L) // 200s total
        ListeningRecorder.onStopped()
        nowMs += 3_600_000L
        ListeningRecorder.onSample(longSong, 400_000L) // resume anchor
        advanceMs(180_000L, longSong, 400_000L) // another 180s after resume (380s total)

        assertEquals("complete must be recorded at most once per track session", 1, store.trackSignal("nc-pc-long")?.completes)
        assertEquals(380_000L, store.trackSignal("nc-pc-long")?.playMs)
    }

    @Test
    fun exactInstantSkipAndEarlySkipBoundaryTimestamps() {
        // 1.499s -> instant pass (excluded); 1.500s -> earlySkip.
        val a = song("nc-bnd-a")
        val b = song("nc-bnd-b")
        ListeningRecorder.onSample(a, 180_000L)
        nowMs += 1_499L
        ListeningRecorder.onSample(a, 180_000L) // a accumulates exactly 1.499s of audible ticks
        ListeningRecorder.onSample(b, 180_000L) // switch to b
        assertEquals(0, store.trackSignal("nc-bnd-a")?.earlySkips ?: 0)
        assertEquals(0, store.trackSignal("nc-bnd-a")?.midSkips ?: 0)

        nowMs += 1_500L
        ListeningRecorder.onSample(b, 180_000L) // b accumulates exactly 1.500s
        val c = song("nc-bnd-c")
        ListeningRecorder.onSample(c, 180_000L)
        assertEquals(1, store.trackSignal("nc-bnd-b")?.earlySkips)

        // 24.999s -> earlySkip; exactly 25.000s -> midSkip (threshold for 180s is 90s).
        advanceMs(24_999L, c, 180_000L) // c accumulates 24.999s (in 5s audible ticks)
        val d = song("nc-bnd-d")
        ListeningRecorder.onSample(d, 180_000L)
        assertEquals(1, store.trackSignal("nc-bnd-c")?.earlySkips)
        assertEquals(0, store.trackSignal("nc-bnd-c")?.midSkips ?: 0)

        advanceMs(25_000L, d, 180_000L) // d accumulates exactly 25.000s
        ListeningRecorder.onSample(song("nc-bnd-e"), 180_000L)
        assertEquals(0, store.trackSignal("nc-bnd-d")?.earlySkips ?: 0)
        assertEquals(1, store.trackSignal("nc-bnd-d")?.midSkips)
    }
}
