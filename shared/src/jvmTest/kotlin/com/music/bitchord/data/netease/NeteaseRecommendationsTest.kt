package com.music.bitchord.data.netease

import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.TopPickMood
import com.music.bitchord.data.model.WatchTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.Collections
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NeteaseRecommendationsTest {

    @BeforeTest
    fun resetArtistCacheBefore() {
        NeteaseArtistCache.install(MemoryNeteaseArtistCacheVault())
    }

    @AfterTest
    fun resetArtistCacheAfter() {
        NeteaseArtistCache.install(MemoryNeteaseArtistCacheVault())
    }

    private fun song(id: String, title: String, artistId: String, artistName: String = artistId) = Song(
        videoId = id,
        title = title,
        artist = artistName,
        thumbnailUrl = null,
        artistId = artistId,
        artists = listOf(ArtistRef(artistName, artistId)),
    )

    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject

    private fun songJson(id: Long, name: String, artistId: Long, artistName: String): String =
        """{"id":$id,"name":"$name","ar":[{"id":$artistId,"name":"$artistName"}],"al":{"id":900,"name":"Album","picUrl":"http://p1.music.126.net/a.jpg"},"dt":180000}"""

    private class Fixture(
        private val loggedIn: Boolean = true,
        private val handler: (String) -> MockResponse,
    ) : AutoCloseable {
        val server = MockWebServer()
        val paths: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val bodies: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sessions = NeteaseSessionStore(MemoryNeteaseTokenVault(), scope)
        val gateway: NeteaseGateway

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty().substringBefore('?')
                    paths += path
                    bodies += path to request.body.readUtf8()
                    return handler(path)
                }
            }
            server.start()
            val base = server.url("/").toString()
            val transport = NeteaseTransport(
                sessions,
                NeteaseEndpoints(web = base, desktop = base, clientLog = base),
            )
            gateway = NeteaseGateway(transport)
            if (loggedIn) {
                runBlocking {
                    val expected = sessions.snapshot()
                    sessions.login(
                        mapOf("MUSIC_U" to "test-token", "__csrf" to "csrf"),
                        NeteaseProfile(uid = 42, nickname = "tester"),
                        expected,
                    )
                }
            }
        }

        override fun close() {
            scope.cancel()
            server.shutdown()
        }
    }

    private fun jsonOk(body: String): MockResponse =
        MockResponse().setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private fun decodeEapiPayload(formBody: String): JsonObject {
        val hex = formBody.substringAfter("params=").substringBefore('&')
        val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val decrypted = NeteaseCrypto.decryptResponse(bytes).toString(Charsets.UTF_8)
        val json = decrypted.substringAfter("-36cd479b6b5-").substringBefore("-36cd479b6b5-")
        return Json.parseToJsonElement(json).jsonObject
    }

    // ---- Pure recommendation logic -----------------------------------------

    @Test
    fun `mood playlist ranking prefers taste overlap over unrelated playlists`() {
        val profile = NeteaseRecommendations.buildTasteProfile(
            liked = listOf(song("1", "L1", "ncmart:10", "Fav A"), song("2", "L2", "ncmart:11", "Fav B")),
            recent = listOf(song("3", "R1", "ncmart:12", "Recent C")),
            daily = emptyList(),
        )
        val generic = NeteaseRecommendations.MoodPlaylistCandidate(
            item = ShelfItem("快乐歌单", "", null, null, "VL1"),
            tags = listOf("快乐"),
            songs = (100..119).map { song(it.toString(), "Other $it", "ncmart:${500 + it}", "Stranger $it") },
        )
        val aligned = NeteaseRecommendations.MoodPlaylistCandidate(
            item = ShelfItem("夏日午后", "", null, null, "VL2"),
            tags = listOf("清新"),
            songs = listOf(
                song("1", "L1", "ncmart:10", "Fav A"),
                song("99", "By Fav B", "ncmart:11", "Fav B"),
                song("3", "R1", "ncmart:12", "Recent C"),
                song("101", "Extra", "ncmart:13", "Other"),
            ),
        )
        val ranked = NeteaseRecommendations.rankMoodPlaylists(listOf(generic, aligned), profile, listOf("快乐"))
        assertEquals("VL2", ranked.first().item.browseId)
    }

    @Test
    fun `mood queue mixes personal circle anchors caps artist frequency and falls back on cold start`() {
        val circleTracks = listOf(
            song("p1", "Spam 1", "ncmart:10", "Spam Artist"),
            song("p2", "Spam 2", "ncmart:10", "Spam Artist"),
            song("p3", "Spam 3", "ncmart:10", "Spam Artist"),
            song("p4", "Spam 4", "ncmart:10", "Spam Artist"),
            song("p5", "Peer A", "ncmart:20", "Peer A"),
        ) + (6..25).map { song("p$it", "Track $it", "ncmart:${100 + it}", "Artist $it") }
        val candidate = NeteaseRecommendations.MoodPlaylistCandidate(
            item = ShelfItem("放松", "", null, null, "VL10"),
            tags = listOf("放松"),
            songs = circleTracks,
        )
        val personal = listOf(
            song("fav-circle", "Fav Circle", "ncmart:20", "Peer A"),
            song("fav-unrelated", "Fav Unrelated", "ncmart:999", "Unrelated"),
        )
        val profile = NeteaseRecommendations.buildTasteProfile(liked = personal, recent = emptyList(), daily = emptyList())
        val styleSongs = listOf(
            song("st1", "Style 1", "ncmart:300", "Style A"),
            song("p5", "Peer A dup", "ncmart:20", "Peer A"),
        )
        val queue = NeteaseRecommendations.assembleMoodQueue(
            rankedPlaylists = listOf(candidate),
            styleSongs = styleSongs,
            personalSongs = personal,
            profile = profile,
            maxPerArtist = 2,
            limit = 60,
        )
        assertTrue(queue.any { it.videoId == "fav-circle" })
        assertFalse(queue.any { it.videoId == "fav-unrelated" })
        assertTrue(queue.count { it.artistId == "ncmart:10" } <= 2)
        assertEquals(queue.size, queue.distinctBy { it.videoId }.size)

        // Cold start: empty taste profile still returns playable tracks without throwing.
        val cold = NeteaseRecommendations.assembleMoodQueue(
            rankedPlaylists = listOf(candidate),
            styleSongs = styleSongs,
            personalSongs = emptyList(),
            profile = NeteaseRecommendations.TasteProfile(),
            maxPerArtist = 2,
            limit = 60,
        )
        assertTrue(cold.isNotEmpty())
        assertTrue(cold.count { it.artistId == "ncmart:10" } <= 2)
    }

    @Test
    fun `discovery queue strictly filters excluded history and liked ids`() {
        val candidates = listOf(
            song("1", "Heard", "ncmart:1"),
            song("2", "Liked", "ncmart:2"),
            song("3", "New A", "ncmart:3"),
            song("4", "New B", "ncmart:3"),
            song("5", "New C", "ncmart:3"),
            song("6", "New D", "ncmart:3"),
            song("7", "New E", "ncmart:4"),
        )
        val result = NeteaseRecommendations.assembleDiscoveryQueue(
            candidates = candidates,
            excludedIds = setOf("1", "2"),
            maxPerArtist = 2,
            limit = 60,
            random = Random(1),
        )
        val ids = result.map { it.videoId }.toSet()
        assertFalse("1" in ids)
        assertFalse("2" in ids)
        assertTrue("7" in ids)
        assertTrue(result.count { it.artistId == "ncmart:3" } <= 2)
    }

    @Test
    fun `artistKey and artistKeys split Chinese enumeration comma and exclude Various Artists`() {
        val splitSong = Song(
            videoId = "s1",
            title = "Collab",
            artist = "甲、乙",
            thumbnailUrl = null,
            artistId = null,
            artists = emptyList(),
        )
        assertEquals("甲", NeteaseRecommendations.artistKey(splitSong))
        assertEquals(setOf("甲", "乙"), NeteaseRecommendations.artistKeys(splitSong))

        val variousFromText = Song(
            videoId = "s2",
            title = "Compilation",
            artist = "Various Artists",
            thumbnailUrl = null,
            artistId = null,
            artists = emptyList(),
        )
        assertEquals("", NeteaseRecommendations.artistKey(variousFromText))
        assertTrue(NeteaseRecommendations.artistKeys(variousFromText).isEmpty())

        val variousFromRef = Song(
            videoId = "s3",
            title = "Compilation 2",
            artist = "Various Artists",
            thumbnailUrl = null,
            artistId = null,
            artists = listOf(ArtistRef("Various Artists", null)),
        )
        assertEquals("", NeteaseRecommendations.artistKey(variousFromRef))
        assertTrue(NeteaseRecommendations.artistKeys(variousFromRef).isEmpty())
    }

    @Test
    fun `new release queue prioritizes artist new tracks then preferred fallback`() {
        val artistNew = listOf(song("a1", "New Album Track", "ncmart:10"))
        val fallback = listOf(
            song("f1", "Stranger New", "ncmart:99"),
            song("f2", "Preferred New", "ncmart:20"),
        )
        val queue = NeteaseRecommendations.assembleNewReleaseQueue(
            artistNewTracks = artistNew,
            fallbackNewTracks = fallback,
            preferredArtistKeys = setOf("ncmart:20"),
            random = Random(2),
        )
        assertEquals(listOf("a1", "f2", "f1"), queue.map { it.videoId })
    }

    // ---- Parsing helpers ---------------------------------------------------

    @Test
    fun `albumItem includes release year and Single or EP label for latestRelease ranking`() {
        val single = NeteaseParsing.albumItem(
            obj(
                """{"id":10,"name":"Spark","type":"Single","publishTime":1767225600000,"artists":[{"id":1,"name":"Artist"}]}""",
            ),
        )
        assertNotNull(single)
        assertEquals("ncmal:10", single.browseId)
        assertTrue(single.subtitle.contains("Single"))
        assertTrue(single.subtitle.contains("2026"))

        val ep = NeteaseParsing.albumItem(
            obj(
                """{"id":11,"name":"Mini","type":"EP/Single","publishTime":1735689600000,"artists":[{"id":1,"name":"Artist"}]}""",
            ),
        )
        assertNotNull(ep)
        assertTrue(ep.subtitle.contains("EP"))
        assertTrue(ep.subtitle.contains("2025"))
    }

    @Test
    fun `parseArtistItems returns distinct ncmart ShelfItems`() {
        val parsed = NeteaseParsing.parseArtistItems(
            obj(
                """
                {"code":200,"artists":[
                  {"id":101,"name":"甲","picUrl":"http://p1.music.126.net/a.jpg"},
                  {"id":101,"name":"甲重复","picUrl":"http://p1.music.126.net/a.jpg"},
                  {"id":102,"name":"乙","img1v1Url":"http://p1.music.126.net/b.jpg"}
                ]}
                """.trimIndent(),
            ),
        )
        assertEquals(listOf("ncmart:101", "ncmart:102"), parsed.map { it.browseId })
        assertTrue(parsed.all { it.thumbnailUrl!!.startsWith("https://") })
    }

    // ---- Repository integration tests via MockWebServer --------------------

    @Test
    fun `artistPage fills radio shuffle and similar artists and survives simiArtist failure`() = runBlocking {
        var failSimilar = false
        Fixture { path ->
            when {
                path == "/weapi/discovery/simiArtist" ->
                    if (failSimilar) jsonOk("""{"code":500}""")
                    else jsonOk("""{"code":200,"artists":[{"id":6452,"name":"Self"},{"id":7001,"name":"Simi A","picUrl":"http://p1.music.126.net/s.jpg"}]}""")
                path.startsWith("/weapi/v1/artist/") ->
                    jsonOk("""{"code":200,"artist":{"id":6452,"name":"Main","picUrl":"http://p1.music.126.net/m.jpg"}}""")
                path == "/eapi/v1/artist/songs" ->
                    jsonOk("""{"code":200,"songs":[${songJson(1, "Top", 6452, "Main")}],"more":false,"total":1}""")
                path.startsWith("/weapi/artist/albums/") ->
                    jsonOk("""{"code":200,"hotAlbums":[{"id":50,"name":"Old","publishTime":1704067200000},{"id":51,"name":"New","type":"Single","publishTime":1767225600000}]}""")
                path == "/weapi/artist/introduction" -> jsonOk("""{"code":200,"introduction":[]}""")
                path == "/weapi/artist/sublist" -> jsonOk("""{"code":200,"data":[],"hasMore":false}""")
                else -> jsonOk("""{"code":200}""")
            }
        }.use { fx ->
            val page = NeteaseRepository.artistPage("ncmart:6452", fx.gateway)
            assertEquals("ncmart-radio:6452", page.radio?.playlistId)
            assertEquals("ncmart-shuffle:6452", page.shuffle?.playlistId)
            val simi = page.sections.firstOrNull { it.title == "相似歌手" }
            assertNotNull(simi)
            assertEquals(listOf("ncmart:7001"), simi.items.map { it.browseId })
            val albums = page.sections.first { it.title == "专辑" }
            assertEquals(listOf("ncmal:51", "ncmal:50"), albums.items.map { it.browseId })

            failSimilar = true
            val degraded = NeteaseRepository.artistPage("ncmart:6452", fx.gateway)
            assertEquals("ncmart-radio:6452", degraded.radio?.playlistId)
            assertTrue(degraded.sections.none { it.title == "相似歌手" })
        }
    }

    @Test
    fun `watchQueue routes RDAMVM artist radio shuffle and personal mixes`() = runBlocking {
        val nowMs = System.currentTimeMillis()
        val recentReleaseMs = nowMs - 10L * 24L * 60L * 60L * 1000L
        val staleReleaseMs = nowMs - 400L * 24L * 60L * 60L * 1000L
        Fixture { path ->
            when {
                path == "/weapi/v3/song/detail" ->
                    jsonOk("""{"code":200,"songs":[${songJson(100, "Seed", 10, "A")},${songJson(200, "Liked", 20, "B")}]}""")
                path == "/eapi/playmode/intelligence/list" ->
                    jsonOk("""{"code":200,"data":[${songJson(100, "Seed", 10, "A")},${songJson(300, "FreshFromRadio", 30, "C")}]}""")
                path == "/eapi/v1/discovery/simiSong" ->
                    jsonOk("""{"code":200,"songs":[${songJson(301, "FreshFromSimi", 31, "D")},${songJson(200, "Liked", 20, "B")}]}""")
                path == "/weapi/play-record/song/list" ->
                    jsonOk("""{"code":200,"data":{"list":[{"data":${songJson(100, "Seed", 10, "A")}}]}}""")
                path == "/eapi/song/like/get" ->
                    jsonOk("""{"code":200,"ids":[200]}""")
                path == "/weapi/v3/discovery/recommend/songs" ->
                    jsonOk("""{"code":200,"data":{"dailySongs":[${songJson(100, "Seed", 10, "A")},${songJson(302, "DailyFresh", 32, "E")}]}}""")
                path == "/eapi/v1/radio/get" ->
                    jsonOk("""{"code":200,"data":[{"songInfo":${songJson(303, "FmFresh", 33, "F")}}]}""")
                path.startsWith("/weapi/v1/artist/") ->
                    jsonOk("""{"code":200,"artist":{"id":10,"name":"A"}}""")
                path == "/eapi/v1/artist/songs" ->
                    jsonOk("""{"code":200,"songs":[${songJson(10, "A1", 10, "A")},${songJson(11, "A2", 10, "A")}],"more":false,"total":2}""")
                path == "/weapi/discovery/simiArtist" ->
                    jsonOk("""{"code":200,"artists":[{"id":20,"name":"SimiArtist"}]}""")
                path.startsWith("/weapi/artist/albums/") ->
                    jsonOk("""{"code":200,"hotAlbums":[{"id":76,"name":"Stale","publishTime":$staleReleaseMs},{"id":77,"name":"Latest","publishTime":$recentReleaseMs}]}""")
                path == "/weapi/v1/album/76" ->
                    jsonOk("""{"code":200,"album":{"id":76,"name":"Stale"},"songs":[${songJson(401, "OldTrack", 10, "A")}]}""")
                path.startsWith("/weapi/v1/album/") ->
                    jsonOk("""{"code":200,"album":{"id":77,"name":"Latest"},"songs":[${songJson(400, "AlbumTrack", 10, "A")}]}""")
                path == "/eapi/v6/playlist/detail" ->
                    jsonOk("""{"code":200,"playlist":{"id":555,"name":"Custom","tracks":[${songJson(555, "PlaylistTrack", 55, "PL")}]}}""")
                path == "/weapi/personalized/newsong" ->
                    jsonOk("""{"code":200,"result":[{"id":500,"song":${songJson(500, "PublicNew", 50, "P")}}]}""")
                path == "/weapi/artist/sublist" ->
                    jsonOk("""{"code":200,"data":[],"hasMore":false}""")
                path == "/weapi/v1/discovery/recommend/resource" ->
                    jsonOk("""{"code":200,"recommend":[{"id":1,"name":"R1","picUrl":"http://p1.music.126.net/1.jpg"}]}""")
                else -> jsonOk("""{"code":200}""")
            }
        }.use { fx ->
            val mixes = NeteaseRepository.mixedForYou(fx.gateway)
            assertEquals(
                listOf("ncm-mix:supermix", "ncm-mix:discover", "ncm-mix:new-release"),
                mixes.map { it.browseId },
            )
            val keyed = NeteaseRepository.mixedForYouKeyed(fx.gateway)
            assertEquals(listOf("My Supermix", "Discover Mix", "New Release Mix"), keyed.map { it.englishTitle })

            val rd = NeteaseRepository.watchQueue(WatchTarget("RDAMVM100", videoId = "100"), fx.gateway)
            assertTrue(rd.any { it.videoId == "300" })

            val shuffle = NeteaseRepository.watchQueue(WatchTarget("ncmart-shuffle:10"), fx.gateway)
            assertEquals(setOf("10", "11"), shuffle.map { it.videoId }.toSet())

            val artistRadio = NeteaseRepository.watchQueue(WatchTarget("ncmart-radio:10"), fx.gateway)
            assertTrue(artistRadio.isNotEmpty())
            assertTrue(artistRadio.any { it.videoId == "301" })

            val supermix = NeteaseRepository.watchQueue(WatchTarget("ncm-mix:supermix"), fx.gateway)
            assertTrue(supermix.isNotEmpty())

            val likesBeforeDiscovery = fx.paths.count { it == "/eapi/song/like/get" }
            val discovery = NeteaseRepository.watchQueue(WatchTarget("ncm-mix:discover"), fx.gateway)
            val likesDuringDiscovery = fx.paths.count { it == "/eapi/song/like/get" } - likesBeforeDiscovery
            assertEquals(1, likesDuringDiscovery, "discoveryMix must fetch likedIds only once")
            val discIds = discovery.map { it.videoId }.toSet()
            assertFalse("100" in discIds, "history song must be filtered from Discovery Station")
            assertFalse("200" in discIds, "liked song must be filtered from Discovery Station")
            assertTrue(discIds.containsAll(setOf("300", "301", "302", "303")))

            val newRelease = NeteaseRepository.watchQueue(WatchTarget("ncm-mix:new-release"), fx.gateway)
            assertEquals("400", newRelease.first().videoId)
            assertFalse(newRelease.any { it.videoId == "401" }, "stale albums older than 180 days must be skipped")

            val playlistQueue = NeteaseRepository.watchQueue(WatchTarget("VL555"), fx.gateway)
            assertEquals(listOf("555"), playlistQueue.map { it.videoId })
        }
    }

    @Test
    fun `moodGenreShelves ranks mood playlists by user taste and ignores literal song search results`() = runBlocking {
        Fixture { path ->
            when (path) {
                "/weapi/tag/list/get" -> jsonOk("""{"code":200,"data":[]}""")
                "/eapi/cloudsearch/pc" -> jsonOk(
                    """
                    {"code":200,"result":{
                      "songs":[${songJson(99999, "快乐老家", 999, "LiteralPollution")}],
                      "playlists":[
                        {"id":1001,"name":"快乐大众歌单","coverImgUrl":"http://p1.music.126.net/p1.jpg"},
                        {"id":1002,"name":"夏日好心情","coverImgUrl":"http://p1.music.126.net/p2.jpg"}
                      ]
                    }}
                    """.trimIndent(),
                )
                "/eapi/v6/playlist/detail" -> jsonOk(
                    """{"code":200,"playlist":{"id":1002,"name":"夏日好心情","tags":["清新"],"tracks":[${songJson(200, "LikedMatch", 20, "FavArtist")},${songJson(201, "MatchPeer", 20, "FavArtist")},${songJson(202, "MatchExtra", 21, "Other")}]}}""",
                )
                "/weapi/play-record/song/list" ->
                    jsonOk("""{"code":200,"data":{"list":[{"data":${songJson(200, "LikedMatch", 20, "FavArtist")}}]}}""")
                "/eapi/song/like/get" -> jsonOk("""{"code":200,"ids":[200]}""")
                "/weapi/v3/song/detail" -> jsonOk("""{"code":200,"songs":[${songJson(200, "LikedMatch", 20, "FavArtist")}]}""")
                "/weapi/v3/discovery/recommend/songs" -> jsonOk("""{"code":200,"data":{"dailySongs":[]}}""")
                "/eapi/v1/radio/get" -> jsonOk("""{"code":200,"data":[]}""")
                else -> jsonOk("""{"code":200}""")
            }
        }.use { fx ->
            val shelves = NeteaseRepository.moodGenreShelves(
                browseId = TopPickMood.CATEGORY_BROWSE_ID,
                params = TopPickMood.FEEL_GOOD.params,
                mood = TopPickMood.FEEL_GOOD.name,
                client = fx.gateway,
            )
            assertTrue(shelves.isNotEmpty())
            val searchBodies = fx.bodies.filter { it.first == "/eapi/cloudsearch/pc" }
            assertTrue(searchBodies.isNotEmpty())
            searchBodies.forEach { (_, formBody) ->
                val searchType = decodeEapiPayload(formBody)["type"]?.jsonPrimitive?.intOrNull
                assertEquals(1000, searchType, "mood search must only use playlist search type=1000")
            }
            val ids = shelves.flatMap { it.items }.mapNotNull { it.videoId }
            assertFalse("99999" in ids, "literal type=1 song search pollution must never appear")
            assertTrue("200" in ids)
            assertTrue("202" in ids)
        }

        // Logged-out cold start still returns mood playlist tracks without failing,
        // and caps large trackIds-only playlists so songDetail is fetched in a single batch.
        val manyTrackIds = (1..650).joinToString(",") { """{"id":${1000 + it}}""" }
        Fixture(loggedIn = false) { path ->
            when (path) {
                "/weapi/tag/list/get" -> jsonOk("""{"code":200,"data":[]}""")
                "/eapi/cloudsearch/pc" -> jsonOk(
                    """{"code":200,"result":{"playlists":[{"id":1001,"name":"快乐精选"}]}}""",
                )
                "/eapi/v6/playlist/detail" -> jsonOk(
                    """{"code":200,"playlist":{"id":1001,"name":"快乐精选","tags":["快乐"],"tracks":[],"trackIds":[$manyTrackIds]}}""",
                )
                "/weapi/v3/song/detail" -> jsonOk(
                    """{"code":200,"songs":[${songJson(601, "Mood Song", 61, "Artist X")}]}""",
                )
                else -> jsonOk("""{"code":200}""")
            }
        }.use { fx ->
            val shelves = NeteaseRepository.moodGenreShelves(
                browseId = TopPickMood.CATEGORY_BROWSE_ID,
                params = TopPickMood.FEEL_GOOD.params,
                mood = TopPickMood.FEEL_GOOD.name,
                client = fx.gateway,
            )
            val searchBodies = fx.bodies.filter { it.first == "/eapi/cloudsearch/pc" }
            assertTrue(searchBodies.isNotEmpty())
            searchBodies.forEach { (_, formBody) ->
                assertEquals(1000, decodeEapiPayload(formBody)["type"]?.jsonPrimitive?.intOrNull)
            }
            assertEquals(1, fx.paths.count { it == "/weapi/v3/song/detail" }, "maxTracks=120 must cap trackIds before chunked(500)")
            assertEquals(listOf("601"), shelves.flatMap { it.items }.mapNotNull { it.videoId })
        }
    }
}
