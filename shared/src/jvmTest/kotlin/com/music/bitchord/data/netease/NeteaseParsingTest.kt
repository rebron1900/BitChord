package com.music.bitchord.data.netease

import com.music.bitchord.data.model.TopPickMood
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NeteaseParsingTest {
    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `style list parses nested childrenTags into style-prefixed cards`() {
        val raw = obj(
            """
            {"code":200,"data":[
              {"tagId":1,"tagName":"语种","enName":"Language","childrenTags":[
                {"tagId":100,"tagName":"华语","enName":"Chinese"},
                {"tagId":101,"tagName":"欧美","enName":"Western","childrenTags":[
                  {"tagId":102,"tagName":"流行","enName":"Pop"}
                ]}
              ]},
              {"tagId":2,"tagName":"曲风","childrenTags":[{"tagId":200,"tagName":"摇滚"}]}
            ]}
            """.trimIndent(),
        )
        val sections = NeteaseParsing.parseStyleSections(raw)
        assertEquals(listOf("语种", "曲风"), sections.map { it.title })
        assertEquals(listOf("style:100", "style:102"), sections.first().items.map { it.browseId })
        assertEquals("style:200", sections.last().items.single().browseId)
    }

    @Test
    fun `personalized newsong extracts nested song and accepts artists-album fields`() {
        val raw = obj(
            """
            {"code":200,"result":[
              {"id":1,"song":{
                "id":9001,"name":"推荐新歌","artists":[{"id":11,"name":"歌手甲"}],
                "album":{"id":21,"name":"专辑","picUrl":"http://p1.music.126.net/a.jpg"},
                "duration":201000
              }},
              {"id":2,"song":{
                "id":9002,"name":"第二首","ar":[{"id":12,"name":"歌手乙"}],
                "al":{"id":22,"name":"第二专辑","picUrl":"https://p1.music.126.net/b.jpg"},"dt":180000
              }}
            ]}
            """.trimIndent(),
        )
        val songs = NeteaseParsing.parseSongList(raw)
        assertEquals(listOf("9001", "9002"), songs.map { it.videoId })
        assertEquals("推荐新歌", songs.first().title)
        assertEquals("歌手甲", songs.first().artist)
        assertEquals("3:21", songs.first().durationText)
        assertTrue(songs.first().thumbnailUrl!!.startsWith("https://"))
    }

    @Test
    fun `recommend resource and toplist playlists produce VL browse ids`() {
        val recommend = obj(
            """
            {"code":200,"recommend":[
              {"id":123,"name":"每日歌单","picUrl":"http://p1.music.126.net/c.jpg","playCount":1200}
            ],"result":[
              {"id":456,"name":"公开推荐","picUrl":"http://p1.music.126.net/d.jpg"}
            ]}
            """.trimIndent(),
        )
        val items = NeteaseParsing.parsePlaylistItems(recommend)
        assertEquals(listOf("VL123", "VL456"), items.map { it.browseId })

        val top = obj(
            """
            {"code":200,"list":[
              {"id":789,"name":"热歌榜","coverImgUrl":"http://p1.music.126.net/e.jpg","updateFrequency":"每天更新"}
            ]}
            """.trimIndent(),
        )
        val charts = NeteaseParsing.chartGenres(top)
        assertEquals("chart:789", charts.single().browseId)
        assertEquals("热歌榜", charts.single().title)
    }

    @Test
    fun `radio radio-get rows unwrap songInfo`() {
        val raw = obj(
            """
            {"code":200,"data":[
              {"id":555,"songInfo":{"id":7001,"name":"电台歌曲","ar":[{"id":1,"name":"甲"}],
                "al":{"id":2,"name":"专辑","picUrl":"http://p1.music.126.net/f.jpg"},"dt":123000}}
            ]}
            """.trimIndent(),
        )
        val songs = NeteaseParsing.parseSongList(raw)
        assertEquals("7001", songs.single().videoId)
        assertEquals("电台歌曲", songs.single().title)
    }

    @Test
    fun `simiSong and style song responses parse data songs`() {
        val simi = obj(
            """
            {"code":200,"songs":[
              {"id":8001,"name":"相似歌曲","ar":[{"name":"乙"}],"al":{"name":"专辑"}}
            ]}
            """.trimIndent(),
        )
        assertEquals("8001", NeteaseParsing.parseSongList(simi).single().videoId)

        val style = obj(
            """
            {"code":200,"data":{"songs":[
              {"id":8002,"name":"曲风歌曲","ar":[{"name":"丙"}],"al":{"name":"专辑"}}
            ],"page":{"cursor":0,"size":30,"more":false,"total":1}}}
            """.trimIndent(),
        )
        assertEquals("8002", NeteaseParsing.parseSongList(style).single().videoId)
    }

    @Test
    fun `every mood has its own netease tag and search recipe`() {
        val moods = TopPickMood.entries
        val queries = moods.map { mood ->
            val query = NeteaseMoodCatalog.queryForMood(mood.name)
            assertNotNull(query, "missing NetEase recipe for ${mood.name}")
            query
        }
        assertEquals(moods.size, queries.size)
        assertEquals(moods.size, queries.map { it.mood }.distinct().size)
        assertEquals(moods.size, queries.map { it.searchTerms.first() }.distinct().size)
        assertEquals(moods.size, queries.map { it.label }.distinct().size)
        assertTrue(queries.all { it.tagNames.isNotEmpty() && it.searchTerms.isNotEmpty() })
        // The YouTube params fallback resolves the same recipes.
        assertEquals("ENERGY", NeteaseMoodCatalog.queryForParams(TopPickMood.ENERGY.params)?.mood)
        assertEquals("GAMING", NeteaseMoodCatalog.queryForParams(TopPickMood.GAMING.params)?.mood)
    }

    @Test
    fun `style tag matching resolves different tags for different moods`() {
        val raw = obj(
            """
            {"code":200,"data":[
              {"tagId":1,"tagName":"情感","childrenTags":[
                {"tagId":101,"tagName":"伤感","enName":"Sad"},
                {"tagId":102,"tagName":"快乐","enName":"Happy"},
                {"tagId":103,"tagName":"治愈","enName":"Healing"},
                {"tagId":104,"tagName":"放松","enName":"Relax"}
              ]},
              {"tagId":2,"tagName":"场景","childrenTags":[
                {"tagId":201,"tagName":"运动","enName":"Workout"},
                {"tagId":202,"tagName":"学习","enName":"Study"},
                {"tagId":203,"tagName":"派对","enName":"Party"}
              ]}
            ]}
            """.trimIndent(),
        )
        val blue = NeteaseParsing.matchStyleTags(raw, NeteaseMoodCatalog.queryForMood("FEELING_BLUE")!!.tagNames)
        val good = NeteaseParsing.matchStyleTags(raw, NeteaseMoodCatalog.queryForMood("FEEL_GOOD")!!.tagNames)
        val relax = NeteaseParsing.matchStyleTags(raw, NeteaseMoodCatalog.queryForMood("RELAX")!!.tagNames)
        val energy = NeteaseParsing.matchStyleTags(raw, NeteaseMoodCatalog.queryForMood("ENERGY")!!.tagNames)
        assertEquals(listOf("101"), blue.map { it.id })
        assertEquals(listOf("102"), good.map { it.id })
        assertEquals(listOf("104"), relax.map { it.id })
        assertEquals(listOf("201"), energy.map { it.id })
        assertTrue(setOf(blue.first().id, good.first().id, relax.first().id, energy.first().id).size == 4)
    }

    @Test
    fun `netease audio response flags freeTrialInfo clips as previews`() {
        val trial = NeteaseParsing.audioStream(
            obj(
                """
                {"id":123,"url":"https://m7.music.126.net/trial.mp3","type":"mp3",
                 "br":128000,"time":30000,"freeTrialInfo":{"start":0,"end":30}}
                """.trimIndent(),
            ),
        )
        assertNotNull(trial)
        assertTrue(trial.preview)
        assertEquals(30, trial.durationSec)

        val full = NeteaseParsing.audioStream(
            obj(
                """
                {"id":123,"url":"https://m7.music.126.net/full.flac","type":"flac",
                 "br":900000,"time":210000,"freeTrialInfo":null}
                """.trimIndent(),
            ),
        )
        assertNotNull(full)
        assertFalse(full.preview)
        assertEquals("flac", full.type)
        assertEquals(900, full.kbps)
        assertEquals(210, full.durationSec)
    }
}
