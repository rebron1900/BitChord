package com.music.bitchord

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.MusicSource
import com.music.bitchord.data.sources.NeteaseSource
import com.music.bitchord.data.sources.SourceConfig
import com.music.bitchord.data.sources.SourceHealth
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.StreamRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NeteasePlaybackSourceTest {
    private fun response(json: String) = Json.parseToJsonElement(json).jsonObject

    private fun fakeSource(
        kind: SourceKind,
        id: String,
        stream: suspend (String) -> SourceStream?,
    ) = object : MusicSource {
        override val configId: String = id
        override val kind: SourceKind = kind
        override val displayName: String = id
        override suspend fun health(): SourceHealth = SourceHealth.Ok()
        override suspend fun search(
            query: String,
            limit: Int,
            waitForAll: Boolean,
            request: StreamRequest?,
            target: com.music.bitchord.data.sources.TrackMatcher.Target?,
        ): List<Song> = emptyList()
        override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? = stream(trackId)
    }

    @Test
    fun `official netease source refuses a freeTrialInfo preview clip`() = runBlocking {
        val source = NeteaseSource(
            config = SourceConfig(kind = SourceKind.NETEASE),
            fetchSongUrl = { _, _ ->
                response(
                    """
                    {"id":123,"url":"https://m7.music.126.net/trial.mp3","type":"mp3",
                     "br":128000,"time":30000,"freeTrialInfo":{"start":0,"end":30}}
                    """.trimIndent(),
                )
            },
        )
        assertNull(source.stream("123", StreamRequest.Best))
    }

    @Test
    fun `official netease source returns the full stream when freeTrialInfo is absent`() = runBlocking {
        val source = NeteaseSource(
            config = SourceConfig(kind = SourceKind.NETEASE),
            fetchSongUrl = { _, _ ->
                response(
                    """
                    {"id":123,"url":"https://m7.music.126.net/full.flac","type":"flac",
                     "br":900000,"time":210000,"freeTrialInfo":null}
                    """.trimIndent(),
                )
            },
        )
        val stream = source.stream("123", StreamRequest.Lossless)
        assertNotNull(stream)
        assertEquals("https://m7.music.126.net/full.flac", stream!!.url)
        assertEquals("flac", stream.format.codec)
        assertEquals(900, stream.format.kbps)
        assertEquals(210, stream.durationSec)
    }

    @Test
    fun `lx source is preferred over official netease source and trial clip is never returned`() = runBlocking {
        var officialCalls = 0
        val lx = fakeSource(SourceKind.LX_MUSIC, "lx") { SourceStream("https://example.com/lx-full.flac") }
        val official = fakeSource(SourceKind.NETEASE, "netease") {
            officialCalls++
            null
        }
        val youtube = fakeSource(SourceKind.YOUTUBE, "yt") { SourceStream("https://example.com/yt") }

        val ordered = SourceResolver.neteaseCandidates(listOf(youtube, official, lx))
        assertEquals(listOf("lx", "netease"), ordered.map { it.configId })

        val picked = SourceResolver.neteaseStreamFrom(ordered, "123", StreamRequest.Best)
        assertNotNull(picked)
        assertEquals("https://example.com/lx-full.flac", picked!!.url)
        assertEquals("lx", picked.sourceConfigId)
        assertEquals(0, officialCalls)

        // When LX fails and the official API only offers a trial clip (rejected as
        // null), resolution fails rather than silently playing the 30s preview.
        val failingLx = fakeSource(SourceKind.LX_MUSIC, "lx-fail") { error("lx failed") }
        val rejectedOfficial = fakeSource(SourceKind.NETEASE, "netease-trial") { null }
        assertNull(
            SourceResolver.neteaseStreamFrom(
                SourceResolver.neteaseCandidates(listOf(rejectedOfficial, failingLx)),
                "123",
                StreamRequest.Best,
            ),
        )
    }
}
