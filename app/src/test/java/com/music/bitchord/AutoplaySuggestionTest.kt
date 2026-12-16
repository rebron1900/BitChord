package com.music.bitchord

import com.music.bitchord.data.model.PlaybackSourceType
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.asAutoplaySuggestion
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoplaySuggestionTest {
    @Test
    fun `netease autoplay suggestion keeps its own album identity`() {
        val seed = Song(
            videoId = "347230",
            title = "海阔天空",
            artist = "Beyond",
            thumbnailUrl = null,
            radioName = "海阔天空电台",
            playbackSource = "每日推荐",
            playbackSourceType = PlaybackSourceType.HOME,
            playbackSourceId = "ncmal:111",
        )
        val candidate = Song(
            videoId = "423406145",
            title = "过火",
            artist = "张信哲",
            thumbnailUrl = null,
            playbackSourceId = "ncmal:222",
        )

        val result = candidate.asAutoplaySuggestion(seed)

        assertEquals("海阔天空电台", result.radioName)
        assertEquals("每日推荐", result.playbackSource)
        assertEquals(PlaybackSourceType.HOME, result.playbackSourceType)
        assertEquals("ncmal:222", result.playbackSourceId)
    }
}
