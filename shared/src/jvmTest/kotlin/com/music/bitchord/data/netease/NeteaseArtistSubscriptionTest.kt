package com.music.bitchord.data.netease

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NeteaseArtistSubscriptionTest {

    @BeforeTest
    fun resetCache() {
        NeteaseArtistCache.install(MemoryNeteaseArtistCacheVault())
    }

    @AfterTest
    fun clearCache() {
        NeteaseArtistCache.install(MemoryNeteaseArtistCacheVault())
    }

    private fun artistJson(id: Long = 6452, name: String = "测试歌手") =
        """{"id":$id,"name":"$name","picUrl":"http://p1.music.126.net/a.jpg","alias":[]}"""

    private class Fixture : AutoCloseable {
        val server = MockWebServer()
        val paths: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var sublistItems: List<String> = emptyList()
        @Volatile var failSublist: Boolean = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sessions = NeteaseSessionStore(MemoryNeteaseTokenVault(), scope)
        lateinit var gateway: NeteaseGateway

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty().substringBefore('?')
                    paths += path
                    if (path == "/weapi/artist/sublist") {
                        if (failSublist) return jsonResponse("""{"code":500}""", 500)
                        val data = sublistItems.joinToString(",")
                        return jsonResponse(
                            """{"code":200,"count":${sublistItems.size},"hasMore":false,"data":[$data]}""",
                        )
                    }
                    val body = when {
                        path == "/weapi/artist/sub" || path == "/weapi/artist/unsub" -> """{"code":200}"""
                        path.startsWith("/weapi/v1/artist/") ->
                            """{"code":200,"artist":{"id":6452,"name":"测试歌手","picUrl":"http://p1.music.126.net/a.jpg","briefDesc":"desc"}}"""
                        path == "/eapi/v1/artist/songs" ->
                            """{"code":200,"songs":[],"more":false,"total":0}"""
                        path.startsWith("/weapi/artist/albums/") ->
                            """{"code":200,"hotAlbums":[]}"""
                        path == "/weapi/artist/introduction" ->
                            """{"code":200,"introduction":[]}"""
                        path.endsWith("/song/like/get") ->
                            """{"code":200,"ids":[]}"""
                        path == "/weapi/user/playlist" ->
                            """{"code":200,"playlist":[]}"""
                        else -> """{"code":200}"""
                    }
                    return jsonResponse(body)
                }
            }
            server.start()
            val base = server.url("/").toString()
            val transport = NeteaseTransport(
                sessions,
                NeteaseEndpoints(web = base, desktop = base, clientLog = base),
            )
            gateway = NeteaseGateway(transport)
            runBlocking {
                val expected = sessions.snapshot()
                sessions.login(
                    mapOf("MUSIC_U" to "test-token", "__csrf" to "csrf"),
                    NeteaseProfile(uid = 42, nickname = "tester"),
                    expected,
                )
            }
        }

        private fun jsonResponse(body: String, code: Int = 200): MockResponse =
            MockResponse().setResponseCode(code)
                .setHeader("Content-Type", "application/json")
                .setBody(body)

        override fun close() {
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun `parse artist sublist keeps id name and thumbnail`() {
        val raw = Json.parseToJsonElement(
            """{"code":200,"count":1,"hasMore":false,"data":[${artistJson()}]}""",
        ).jsonObject
        val page = NeteaseParsing.parseArtistSublist(raw)
        assertFalse(page.hasMore)
        val artist = page.items.single()
        assertEquals(6452L, artist.id)
        assertEquals("测试歌手", artist.name)
        assertTrue(artist.thumbnailUrl!!.startsWith("https://"))
    }

    @Test
    fun `subscribe and unsubscribe round trip keep state on re-entry and library shelf`() = runBlocking {
        Fixture().use { fx ->
            val before = NeteaseRepository.artistPage("ncmart:6452", fx.gateway)
            assertEquals(false, before.subscription?.subscribed)

            NeteaseRepository.setSubscribed("ncmart:6452", true, fx.gateway)
            assertTrue(fx.paths.contains("/weapi/artist/sub"))

            fx.sublistItems = listOf(artistJson())
            val reopened = NeteaseRepository.artistPage("ncmart:6452", fx.gateway)
            assertEquals(true, reopened.subscription?.subscribed)
            assertEquals("6452", reopened.subscription?.channelId)

            val library = NeteaseRepository.library(fx.gateway)
            val shelf = library.shelves.firstOrNull { it.title == "歌手" }
            assertNotNull(shelf)
            val item = shelf.items.single()
            assertEquals("ncmart:6452", item.browseId)
            assertEquals("测试歌手", item.title)
            assertEquals("歌手", item.subtitle)

            NeteaseRepository.setSubscribed("6452", false, fx.gateway)
            assertTrue(fx.paths.contains("/weapi/artist/unsub"))

            fx.sublistItems = emptyList()
            val afterUnsubscribe = NeteaseRepository.artistPage("ncmart:6452", fx.gateway)
            assertEquals(false, afterUnsubscribe.subscription?.subscribed)
            assertNull(NeteaseRepository.library(fx.gateway).shelves.firstOrNull { it.title == "歌手" })
        }
    }

    @Test
    fun `cached follow state survives a failed remote refresh and cache reload`() = runBlocking {
        Fixture().use { fx ->
            NeteaseRepository.setSubscribed("ncmart:6452", true, fx.gateway)
            fx.sublistItems = listOf(artistJson())
            NeteaseRepository.artistPage("ncmart:6452", fx.gateway)

            fx.failSublist = true
            val reopened = NeteaseRepository.artistPage("ncmart:6452", fx.gateway)
            assertEquals(true, reopened.subscription?.subscribed)

            // Simulate process restart: a fresh vault instance reading the same persisted blob.
            val persisted = arrayOf<String?>(null)
            val first = object : NeteaseArtistCacheVault {
                override fun read(): String? = persisted[0]
                override fun write(value: String) { persisted[0] = value }
            }
            NeteaseArtistCache.install(first)
            NeteaseRepository.setSubscribed("ncmart:6452", true, fx.gateway)
            val reloaded = object : NeteaseArtistCacheVault {
                override fun read(): String? = persisted[0]
                override fun write(value: String) { persisted[0] = value }
            }
            NeteaseArtistCache.install(reloaded)
            assertTrue(NeteaseArtistCache.isSubscribed(42L, 6452L))
        }
    }
}
