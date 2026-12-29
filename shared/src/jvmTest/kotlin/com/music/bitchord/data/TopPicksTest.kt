package com.music.bitchord.data

import com.music.bitchord.data.model.ArtistPage
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.TopPick
import com.music.bitchord.data.model.TopPickKind
import com.music.bitchord.data.model.WatchTarget
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TopPicksTest {

    private fun song(title: String, artist: ArtistRef, id: String = "v-$title") = Song(
        videoId = id,
        title = title,
        artist = artist.name,
        thumbnailUrl = null,
        artists = listOf(artist),
    )

    @Test
    fun moodShelvesReturnTheirOwnDirectSongsAndIgnoreGenericPlaylistFallback() {
        fun shelf(title: String, id: String, duration: String) = listOf(
            HomeShelf(
                title = title,
                items = listOf(
                    ShelfItem(
                        title = title + " 歌曲",
                        subtitle = "歌手",
                        thumbnailUrl = null,
                        videoId = id,
                        browseId = null,
                        durationText = duration,
                    ),
                ),
                layout = ShelfLayout.LIST,
            ),
        )
        val focus = TopPicks.moodSongsFromShelves(shelf("学习", "101", "3:10"))
        val party = TopPicks.moodSongsFromShelves(shelf("聚会", "202", "2:40"))
        assertEquals(listOf("101"), focus.map { it.videoId })
        assertEquals(listOf("202"), party.map { it.videoId })
        assertEquals("3:10", focus.single().durationText)
        // A playlist shelf is not mistaken for direct tracks; it still goes through expansion.
        val playlistShelf = listOf(
            HomeShelf(
                title = "推荐歌单",
                items = listOf(ShelfItem("某歌单", "", null, null, "VL123")),
            ),
        )
        assertTrue(TopPicks.moodSongsFromShelves(playlistShelf).isEmpty())
    }

    @Test
    fun rankingBlendsHistoryLocalChartAndLearnedAffinity() {
        val ranked = TopPicks.rankArtists(
            history = listOf(
                song("one", ArtistRef("Recent", "UC_recent")),
                song("two", ArtistRef("Older", "UC_older")),
            ),
            local = listOf(ArtistRef("Favourite", "UC_favourite")),
            affinity = mapOf("UC_older" to 100.0),
        )
        val names = ranked.map { it.name }
        // The long memory lifts an artist that only just missed the history.
        assertEquals("Older", names.first())
        assertTrue("Recent" in names)
        assertTrue("Favourite" in names)
    }

    @Test
    fun rankingIgnoresChannelsThatAreNotArtistsAndVariousArtists() {
        val ranked = TopPicks.rankArtists(
            history = listOf(
                song("one", ArtistRef("Various Artists", "UC_various")),
                song("two", ArtistRef("Real", "UC_real")),
                song("three", ArtistRef("No channel", "playlist:123")),
            ),
            local = emptyList(),
        )
        assertEquals(listOf("Real"), ranked.map { it.name })
    }

    @Test
    fun rotationPrefersArtistsTheLastRowDidNotShow() {
        val ranked = (1..6).map { ArtistRef("Artist $it", "UC_$it") }
        val recent = setOf("UC_1", "UC_2", "UC_3")
        val picked = TopPicks.selectArtists(ranked, 3, recent, Random(7))
        assertEquals(3, picked.size)
        assertEquals(3, picked.distinctBy { it.browseId }.size)
        assertTrue(picked.none { it.browseId in recent })
    }

    @Test
    fun rotationFallsBackToFamiliarNamesWhenThereAreTooFewFreshOnes() {
        val ranked = listOf(
            ArtistRef("Fresh", "UC_fresh"),
            ArtistRef("Shown", "UC_shown"),
            ArtistRef("Also shown", "UC_also"),
        )
        val picked = TopPicks.selectArtists(ranked, 3, setOf("UC_shown", "UC_also"), Random(2))
        assertEquals(3, picked.size)
        assertEquals("Fresh", picked.first().name)
        assertEquals(3, picked.distinctBy { it.browseId }.size)
    }

    @Test
    fun affinityDecaysAndLearnsFromHistoryAndPlayCounts() {
        val local = TopPicks.LocalTaste(
            artists = listOf(ArtistRef("Local", "UC_local"), ArtistRef("Small", "UC_small")),
            artistPlays = mapOf("UC_local" to 20, "UC_small" to 1),
        )
        val nowMs = 1_800_000_000_000L
        val next = TopPicks.updateAffinity(
            previous = mapOf("UC_old" to 10.0),
            history = listOf(song("played", ArtistRef("Played", "UC_played"))),
            local = local,
            previousUpdatedAtMs = nowMs - 30L * 24L * 60L * 60L * 1000L,
            nowMs = nowMs,
        )
        // One full 30-day half-life decays yesterday's 10.0 to 5.0 (not a per-build 0.6).
        assertEquals(5.0, next.getValue("UC_old"), 0.001)
        // Today's history and chart both add.
        assertTrue(next.getValue("UC_played") >= 1.0)
        assertTrue(next.getValue("UC_local") > next.getValue("UC_small"))
    }

    @Test
    fun affinityUsesRealElapsedHalfLifeInsteadOfFixedPerBuildDecay() {
        val nowMs = 1_800_000_000_000L
        val dayMs = 24L * 60L * 60L * 1000L
        // Two builds 1 minute apart barely decay each other (never 0.6 * 0.6 = 0.36).
        val first = TopPicks.updateAffinity(
            previous = mapOf("UC_keep" to 10.0),
            history = emptyList(),
            local = TopPicks.LocalTaste(),
            previousUpdatedAtMs = nowMs - 60_000L,
            nowMs = nowMs,
        )
        val second = TopPicks.updateAffinity(
            previous = first,
            history = emptyList(),
            local = TopPicks.LocalTaste(),
            previousUpdatedAtMs = nowMs,
            nowMs = nowMs + 60_000L,
        )
        assertTrue(second.getValue("UC_keep") > 9.99, "two builds a minute apart must not wipe affinity: $second")

        // Three elapsed days with the 30-day half-life decays by 2^(-3/30).
        val threeDays = TopPicks.updateAffinity(
            previous = mapOf("UC_keep" to 10.0),
            history = emptyList(),
            local = TopPicks.LocalTaste(),
            previousUpdatedAtMs = nowMs - 3L * dayMs,
            nowMs = nowMs,
        )
        assertEquals(10.0 * Math.pow(2.0, -0.1), threeDays.getValue("UC_keep"), 0.001)
    }

    @Test
    fun twoBuildsInARowDoNotRepeatArtistsWhileThePoolHasFreshOnes() {
        val ranked = (1..8).map { ArtistRef("Artist $it", "UC_$it") }
        val first = TopPicks.selectArtists(ranked, 3, emptySet(), Random(1))
        val shown = first.mapNotNull { it.browseId }.toSet()
        val second = TopPicks.selectArtists(ranked, 3, shown, Random(1))
        assertTrue(second.none { it.browseId in shown })
    }

    @Test
    fun oneCardPerArtistKeepsTheFirstAndDropsLaterNamesBothCapitalisations() {
        fun pick(kind: TopPickKind, artist: String?) = TopPick(kind = kind, artistName = artist)
        val cards = listOf(
            pick(TopPickKind.ARTIST_AND_SIMILAR, "Adele"),
            pick(TopPickKind.NEW_RELEASE_MIX, null),
            pick(TopPickKind.FEATURED_ARTIST, " adele "),
            pick(TopPickKind.MOOD, null),
            pick(TopPickKind.ARTIST_AND_SIMILAR, "Coldplay"),
        )
        val kept = TopPicks.onePerArtist(cards)
        assertEquals(listOf("Adele", null, null, "Coldplay"), kept.map { it.artistName })
    }

    @Test
    fun theLeadArtistNeverComesBackAsAnotherCard() {
        fun pick(kind: TopPickKind, artist: String?) = TopPick(kind = kind, artistName = artist)
        val kept = TopPicks.onePerArtist(
            cards = listOf(
                pick(TopPickKind.ARTIST_AND_SIMILAR, "Adele"),
                pick(TopPickKind.MOOD, null),
                pick(TopPickKind.ARTIST_AND_SIMILAR, "Coldplay"),
            ),
            preUsed = setOf("adele"),
        )
        assertEquals(listOf(null, "Coldplay"), kept.map { it.artistName })
    }

    @Test
    fun neteaseArtistIdsEnterRankingAffinityAndRelatedArtists() {
        val ranked = TopPicks.rankArtists(
            history = listOf(
                song("t1", ArtistRef("NetEase A", "ncmart:101")),
                song("t2", ArtistRef("NetEase A", "ncmart:101")),
                song("t3", ArtistRef("YouTube B", "UC_yt")),
                song("t4", ArtistRef("Empty prefix", "ncmart:")),
            ),
            local = listOf(ArtistRef("NetEase Local", "ncmart:202")),
            affinity = mapOf("ncmart:202" to 20.0),
        )
        assertEquals(listOf("ncmart:202", "ncmart:101", "UC_yt"), ranked.map { it.browseId })

        val nowMs = 1_800_000_000_000L
        val nextAffinity = TopPicks.updateAffinity(
            previous = mapOf("ncmart:old" to 10.0),
            history = listOf(song("t5", ArtistRef("Played", "ncmart:303"))),
            local = TopPicks.LocalTaste(
                artists = listOf(ArtistRef("Local", "ncmart:404")),
                artistPlays = mapOf("ncmart:404" to 15),
            ),
            previousUpdatedAtMs = nowMs - 30L * 24L * 60L * 60L * 1000L,
            nowMs = nowMs,
        )
        assertEquals(5.0, nextAffinity.getValue("ncmart:old"), 0.001)
        assertTrue(nextAffinity.getValue("ncmart:303") >= 1.0)
        assertTrue(nextAffinity.getValue("ncmart:404") > 0.0)

        val page = ArtistPage(
            songs = emptyList(),
            moreSongsBrowseId = null,
            name = "Seed Artist",
            sections = listOf(
                HomeShelf(
                    title = "专辑",
                    items = listOf(ShelfItem("Album", "2026", null, null, "ncmal:9001")),
                ),
                HomeShelf(
                    title = "相似歌手",
                    items = listOf(
                        ShelfItem("Seed Artist", "歌手", null, null, "ncmart:101"),
                        ShelfItem("Similar One", "歌手", null, null, "ncmart:102"),
                        ShelfItem("Similar Two", "歌手", null, null, "ncmart:103"),
                    ),
                ),
            ),
        )
        val card = TopPicks.ArtistCard(page, "ncmart:101")
        assertEquals(mapOf("Similar One" to "ncmart:102", "Similar Two" to "ncmart:103"), card.related)
    }

    @Test
    fun latestReleaseAcceptsNeteaseAlbumsAndPrefersNewerSingle() {
        val page = ArtistPage(
            songs = emptyList(),
            moreSongsBrowseId = null,
            name = "Artist",
            sections = listOf(
                HomeShelf(
                    title = "专辑",
                    items = listOf(
                        ShelfItem("Old Album", "Artist · 2024", null, null, "ncmal:1"),
                    ),
                ),
                HomeShelf(
                    title = "最新单曲",
                    items = listOf(
                        ShelfItem("Fresh Single", "Single · Artist · 2026", null, null, "ncmal:2"),
                    ),
                ),
            ),
        )
        val lead = TopPicks.latestRelease(listOf(TopPicks.ArtistCard(page, "ncmart:1")))
        assertNotNull(lead)
        assertEquals(TopPickKind.LATEST_RELEASE, lead.kind)
        assertEquals("ncmal:2", lead.browseId)
        assertEquals("Fresh Single", lead.title)
    }

    @Test
    fun classifyMixesAcceptsSemanticNeteaseAndYoutubeMixesButRejectsRegularPlaylists() {
        val items = listOf(
            ShelfItem("普通推荐歌单", "", null, null, "VL123456"),
            ShelfItem("另一个歌单", "", null, null, "789012"),
            ShelfItem("Personal Station", "", null, null, "ncm-mix:supermix"),
            ShelfItem("Discovery Station", "", null, null, "ncm-mix:discover"),
            ShelfItem("New Release Mix", "", null, null, "ncm-mix:new-release"),
        )
        val mixes = TopPicks.classifyMixes(items)
        assertEquals("ncm-mix:supermix", mixes[TopPicks.Mix.SUPERMIX]?.browseId)
        assertEquals("ncm-mix:discover", mixes[TopPicks.Mix.DISCOVER]?.browseId)
        assertEquals("ncm-mix:new-release", mixes[TopPicks.Mix.NEW_RELEASE]?.browseId)

        assertTrue(TopPicks.classifyMixes(listOf(ShelfItem("大众歌单", "", null, null, "VL999999"))).isEmpty())
        val ytMix = ShelfItem("My Supermix", "", null, null, "VLRDTMAK5uy_abc")
        assertEquals(TopPickKind.PERSONAL_STATION, if (TopPicks.classifyMixes(listOf(ytMix)).containsKey(TopPicks.Mix.SUPERMIX)) TopPickKind.PERSONAL_STATION else null)
    }

    @Test
    fun assembleStationQueueExcludesHeardLikedAndSeedArtist() {
        val mix = listOf(
            song("heard", ArtistRef("Other", "ncmart:2"), id = "s1"),
            song("liked", ArtistRef("Other", "ncmart:2"), id = "s2"),
            song("seed-artist", ArtistRef("Seed Name", "ncmart:1"), id = "s3"),
            song("fresh-1", ArtistRef("New A", "ncmart:3"), id = "s4"),
        )
        val around = listOf(
            song("around-heard", ArtistRef("Other", "ncmart:2"), id = "s1"),
            song("around-fresh", ArtistRef("New B", "ncmart:4"), id = "s5"),
            song("around-dup", ArtistRef("New A", "ncmart:3"), id = "s4"),
        )
        val queue = TopPicks.assembleStationQueue(
            mix = mix,
            around = around,
            heard = setOf("s1", "s2"),
            seedArtist = "seed name",
            random = Random(3),
        )
        val ids = queue.map { it.videoId }.toSet()
        assertEquals(setOf("s4", "s5"), ids)
        assertFalse("s1" in ids)
        assertFalse("s2" in ids)
        assertFalse("s3" in ids)
    }

    @Test
    fun selectStationQueueNeverFallsBackToUnfilteredMixForDiscovery() {
        val rawMix = listOf(song("heard-only", ArtistRef("Artist", "ncmart:1"), id = "s1"))
        val emptyDiscovery = TopPicks.selectStationQueue(
            station = emptyList(),
            mix = rawMix,
            discovery = true,
            kind = TopPickKind.DISCOVERY_STATION,
        )
        assertTrue(emptyDiscovery.isFailure)

        val smallFresh = listOf(song("fresh", ArtistRef("New", "ncmart:2"), id = "s2"))
        val partialDiscovery = TopPicks.selectStationQueue(
            station = smallFresh,
            mix = rawMix,
            discovery = true,
            kind = TopPickKind.DISCOVERY_STATION,
        )
        assertEquals(listOf("s2"), partialDiscovery.getOrNull()?.map { it.videoId })

        val personalFallback = TopPicks.selectStationQueue(
            station = emptyList(),
            mix = rawMix,
            discovery = false,
            kind = TopPickKind.PERSONAL_STATION,
        )
        assertEquals(listOf("s1"), personalFallback.getOrNull()?.map { it.videoId })
    }

    @Test
    fun freshStationSkipsOuterHistoryAndRadiosForNeteaseMixAndKeepsDiscoveryStrict() = runBlocking {
        LikeState.clear()
        try {
            LikeState.set("liked-now", LikeStatus.LIKE)
            val pick = TopPick(
                kind = TopPickKind.DISCOVERY_STATION,
                watch = WatchTarget(playlistId = "ncm-mix:discover"),
                exclude = listOf("excluded-id"),
            )
            val requestedTargets = mutableListOf<String>()
            var historyCalls = 0
            var likedIdCalls = 0

            val result = TopPicks.freshStation(
                pick = pick,
                target = pick.watch!!,
                fetchWatchQueue = { target ->
                    requestedTargets += target.playlistId
                    Result.success(
                        listOf(
                            song("Override", ArtistRef("A", "ncmart:1"), id = "liked-now"),
                            song("Excluded", ArtistRef("B", "ncmart:2"), id = "excluded-id"),
                            song("Fresh", ArtistRef("C", "ncmart:3"), id = "fresh-1"),
                        ),
                    )
                },
                fetchHistory = {
                    historyCalls++
                    listOf(song("Hist", ArtistRef("H", "ncmart:9"), id = "h1"))
                },
                fetchLikedIds = {
                    likedIdCalls++
                    emptySet()
                },
            )
            assertEquals(listOf("ncm-mix:discover"), requestedTargets)
            assertEquals(0, historyCalls)
            assertEquals(0, likedIdCalls)
            assertEquals(listOf("fresh-1"), result.getOrNull()?.map { it.videoId })

            // When LikeState overrides + exclude remove every song, Discovery fails without falling back.
            val emptyResult = TopPicks.freshStation(
                pick = pick,
                target = pick.watch!!,
                fetchWatchQueue = {
                    Result.success(
                        listOf(
                            song("Override", ArtistRef("A", "ncmart:1"), id = "liked-now"),
                            song("Excluded", ArtistRef("B", "ncmart:2"), id = "excluded-id"),
                        ),
                    )
                },
                fetchHistory = {
                    historyCalls++
                    emptyList()
                },
                fetchLikedIds = {
                    likedIdCalls++
                    emptySet()
                },
            )
            assertTrue(emptyResult.isFailure)
            assertEquals(0, historyCalls)
            assertEquals(0, likedIdCalls)
        } finally {
            LikeState.clear()
        }
    }

    @Test
    fun discoveryCachedQueueExcludesNewLikesFeedbackLikesAndPlayedTracks() = runBlocking {
        try {
            LikeState.clear()
            val tracks = (0 until 20).map { i ->
                val ref = ArtistRef("Artist $i", "ncmart:a$i")
                song("Track $i", ref, id = "cache-t$i")
            }
            val pick = TopPick(
                kind = TopPickKind.DISCOVERY_STATION,
                title = "Discover",
                watch = WatchTarget(playlistId = "ncm-mix:discover"),
                exclude = listOf("cache-t0"),
            )
            LikeState.set("cache-t1", LikeStatus.LIKE)
            TopPicks.feedbackProvider = {
                com.music.bitchord.data.recommend.FeedbackSnapshot(
                    likedIds = setOf("cache-t2"),
                    tracks = mapOf(
                        "cache-t3" to com.music.bitchord.data.recommend.TrackSignal(
                            playMs = 45_000L,
                            lastPlayedAtMs = System.currentTimeMillis(),
                        ),
                    ),
                )
            }
            TopPicks.cachedQueueProvider = { tracks }

            val filtered = TopPicks.filterCachedQueue(pick, tracks)
            assertEquals(16, filtered.size)
            val ids = filtered.map { it.videoId }.toSet()
            assertFalse("cache-t0" in ids)
            assertFalse("cache-t1" in ids, "session LikeState like must be filtered from Discovery cache")
            assertFalse("cache-t2" in ids, "feedback likedIds must be filtered from Discovery cache")
            assertFalse("cache-t3" in ids, "locally played track must be filtered from Discovery cache")

            // Sufficient remaining pool (>=12) is returned straight from cache via queue().
            val served = TopPicks.queue(pick).getOrThrow()
            assertEquals(ids, served.map { it.videoId }.toSet())

            // Seed artist exclusion still applies on cached fallback.
            val seedPick = pick.copy(artistName = "Artist 5")
            assertTrue(TopPicks.filterCachedQueue(seedPick, tracks).none { it.artist == "Artist 5" })
        } finally {
            TopPicks.cachedQueueProvider = null
            TopPicks.feedbackProvider = null
            LikeState.clear()
        }
    }
}
