package com.music.bitchord.data.sources

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.netease.NeteaseAudio
import com.music.bitchord.data.netease.NeteaseService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * Official NetEase metadata/audio fallback. It serves the same catalogue ids as [LxMusicSource]
 * and is only asked when the LX source has no script or could not resolve a track.
 */
class NeteaseSource(
    override val config: SourceConfig,
    private val fetchSongUrl: suspend (String, String) -> JsonObject = { id, level ->
        NeteaseService.gateway().songUrl(id, level)
    },
) : MusicSource, SourceRegistry.ConfigBacked {
    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.NETEASE
    override val displayName: String get() = config.label.ifBlank { SourceKind.NETEASE.label }

    override suspend fun health(): SourceHealth = SourceHealth.Ok("网易云官方接口")

    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
        target: TrackMatcher.Target?,
    ): List<Song> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        YtMusicRepository.search(query, SearchFilter.SONGS)
            .getOrDefault(emptyList())
            .filterIsInstance<SearchResult.Track>()
            .map { it.song }
            .take(limit)
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? =
        withContext(Dispatchers.IO) {
            val id = trackId.substringAfterLast("::")
            if (!id.all(Char::isDigit) || id.isBlank()) return@withContext null
            val level = when (request) {
                StreamRequest.Lossless -> "lossless"
                StreamRequest.Best -> "exhigh"
                is StreamRequest.Capped -> if (request.maxKbps >= 320) "exhigh" else "standard"
            }
            val raw = runCatching { fetchSongUrl(id, level) }.getOrNull() ?: return@withContext null
            val audio = NeteaseAudio.audioStream(raw) ?: return@withContext null
            if (audio.preview) {
                TrackLog.w("BitChord", "NetEase official audio for $id ($level) is a trial/preview clip (freeTrialInfo); refusing it")
                return@withContext null
            }
            SourceStream(
                url = audio.url,
                format = StreamFormat(codec = audio.type, kbps = audio.kbps),
                durationSec = audio.durationSec,
            )
        }
}
