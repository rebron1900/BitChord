package com.music.bitchord.data.lx

import android.util.Log
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.proxy.ProxyRouter
import com.music.bitchord.data.sources.MusicSource
import com.music.bitchord.data.sources.SourceConfig
import com.music.bitchord.data.sources.SourceHealth
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.StreamFormat
import com.music.bitchord.data.sources.StreamLengthProbe
import com.music.bitchord.data.sources.StreamRequest
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * LX Music (落雪音源) playback provider. Search uses the NetEase catalogue delegate; the
 * stream is resolved by the selected third-party LX script running in the QuickJS sandbox.
 */
class LxMusicSource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {
    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.LX_MUSIC
    override val displayName: String get() = config.label.ifBlank { SourceKind.LX_MUSIC.label }

    private val store: LxSourceStore get() = LxSources.requireStore()

    override suspend fun health(): SourceHealth = withContext(Dispatchers.IO) {
        store.ready.await()
        val sources = store.state.value
        if (sources.isEmpty()) SourceHealth.Unreachable("尚未导入落雪音源脚本")
        else SourceHealth.Ok("${sources.size} 个落雪音源 · 当前 ${store.selectedId.value?.let { id -> sources.firstOrNull { it.id == id }?.name } ?: "未选择"}")
    }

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
            val song = runCatching { YtMusicRepository.trackLinks(id).getOrThrow() }
                .getOrElse { Song(videoId = id, title = "", artist = "", thumbnailUrl = null) }
            try {
                val excluded = mutableSetOf<String>()
                var accepted: SourceStream? = null
                while (accepted == null) {
                    val resolved = store.resolve(song, request, excludeIds = excluded)
                    val format = StreamFormat(
                        codec = lxQualityFormat(resolved.quality),
                        kbps = lxQualityKbps(resolved.quality),
                        kbpsInferred = resolved.quality in setOf("128k", "320k"),
                    )
                    val stream = SourceStream(
                        url = resolved.url,
                        format = format,
                        durationSec = TrackMatcher.secondsOf(song.durationText),
                    )
                    // A script asked for a VIP song can silently hand back NetEase's
                    // 30-second preview under a full-length row. Check the file's
                    // advertised size before treating it as the full track; if it is
                    // too short, exclude this script and try the next enabled one.
                    val expectedSec = stream.durationSec
                    if (expectedSec != null && expectedSec > 45) {
                        val bytes = StreamLengthProbe.bytesOf(stream)
                        if (bytes != null && StreamLengthProbe.tooShort(bytes, format, expectedSec, 15)) {
                            TrackLog.w("BitChord", "LX source ${resolved.sourceId} returned a short/preview clip for $id (${bytes / 1024}kB vs ${expectedSec}s); trying next LX source")
                            excluded += resolved.sourceId
                            continue
                        }
                    }
                    ProxyRouter.rememberStreamHost(config.id, resolved.url)
                    accepted = stream
                }
                accepted
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: LxSourceException) {
                TrackLog.w("BitChord", "LX source failed for $id: ${e.message} (${e.reason})")
                null
            } catch (e: Exception) {
                TrackLog.w("BitChord", "LX source failed unexpectedly for $id: ${e.message}")
                null
            }
        }
}
