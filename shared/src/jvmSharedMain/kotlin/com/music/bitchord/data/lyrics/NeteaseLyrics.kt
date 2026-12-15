package com.music.bitchord.data.lyrics

import com.music.bitchord.data.netease.NeteaseJson
import com.music.bitchord.data.netease.NeteaseService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * NetEase lyric source: LRC, enhanced/word-timed YRC, and optional translated lines.
 * Falls back to searching by title/artist when the playing id is not a NetEase song id.
 */
object NeteaseLyrics {
    private val LINE = Regex("""^\[(\d+),(\d+)](.*)$""")
    private val SEGMENT = Regex("""\((\d+),(\d+),\d+\)([^(]*)""")

    suspend fun lyrics(videoId: String, title: String, artist: String, durationMs: Long): List<LyricLine>? =
        withContext(Dispatchers.IO) {
            val gateway = NeteaseService.gateway()
            val songId = videoId.toLongOrNull()?.takeIf { it > 0 }?.toString()
                ?: searchSongId(title, artist)
                ?: return@withContext null
            val raw = runCatching { gateway.lyric(songId) }.getOrNull() ?: return@withContext null
            val yrc = (raw["yrc"] as? JsonObject)?.text("lyric").orEmpty()
            val lrc = (raw["lrc"] as? JsonObject)?.text("lyric").orEmpty()
            val parsed = when {
                yrc.isNotBlank() -> parseYrc(yrc).takeIf { it.isNotEmpty() }
                lrc.isNotBlank() -> LrcLib.parseLrc(lrc).takeIf { it.isNotEmpty() }
                else -> null
            } ?: return@withContext null
            val tlyric = (raw["tlyric"] as? JsonObject)?.text("lyric").orEmpty()
            if (tlyric.isBlank()) return@withContext parsed
            val translations = runCatching { LrcLib.parseLrc(tlyric) }.getOrNull().orEmpty()
                .associate { it.timeMs to it.text }
            if (translations.isEmpty()) return@withContext parsed
            parsed.map { line ->
                val trans = translations[line.timeMs]
                if (trans.isNullOrBlank() || trans == line.text) line else line.copy(
                    background = LyricLine(line.timeMs, trans, timingSource = line.takeIf { it.isWordSynced }),
                )
            }
        }

    private suspend fun searchSongId(title: String, artist: String): String? {
        val query = listOf(title.trim(), artist.trim()).filter { it.isNotBlank() }.joinToString(" ")
        if (query.isBlank()) return null
        val raw = runCatching { NeteaseService.gateway().search(query, 1, 5) }.getOrNull() ?: return null
        val songs = (raw["result"] as? JsonObject)?.get("songs") as? JsonArray ?: return null
        return songs.filterIsInstance<JsonObject>().firstOrNull()
            ?.let { (it["id"] as? JsonPrimitive)?.contentOrNull }
    }

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

    internal fun parseYrc(yrc: String): List<LyricLine> {
        val lines = yrc.lineSequence().mapNotNull { raw ->
            val match = LINE.matchEntire(raw.trim()) ?: return@mapNotNull null
            val startMs = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            val durationMs = match.groupValues[2].toLongOrNull() ?: 0L
            val body = match.groupValues[3]
            val segments = SEGMENT.findAll(body).map { m ->
                val rawStart = m.groupValues[1].toLongOrNull() ?: startMs
                val duration = m.groupValues[2].toLongOrNull() ?: 0L
                val segStart = if (rawStart >= startMs && rawStart < startMs + maxOf(durationMs, 60_000)) rawStart else startMs + rawStart
                Triple(segStart, segStart + duration, EnhancedLrc.decodeEntities(m.groupValues[3]))
            }.filter { it.third.isNotEmpty() }.toList()
            if (segments.isEmpty()) {
                val text = EnhancedLrc.decodeEntities(body.replace(Regex("""\(\d+,\d+,\d+\)"""), "")).trim()
                LyricLine(startMs, text)
            } else {
                val words = segments.map { (a, b, text) -> LyricWord(a, maxOf(a + 1, b), text) }
                LyricLine(
                    timeMs = startMs,
                    text = words.joinToString("") { it.text }.trim(),
                    words = words,
                    sungUntilMs = durationMs.takeIf { it > 0 }?.let { startMs + it },
                )
            }
        }.sortedBy { it.timeMs }.toList()
        return if (lines.isEmpty()) emptyList() else lines
    }
}
