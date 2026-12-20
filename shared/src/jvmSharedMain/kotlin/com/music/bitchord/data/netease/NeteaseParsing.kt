package com.music.bitchord.data.netease

import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.MoodGenre
import com.music.bitchord.data.model.MoodGenreSection
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

data class NeteaseStyleTag(val id: String, val name: String, val enName: String = "")

data class NeteaseAudioStream(
    val url: String,
    val type: String,
    val kbps: Int?,
    val durationSec: Int?,
    /** True when NetEase only returned a VIP/free-trial clip instead of the full track. */
    val preview: Boolean,
)

/** Public audio-response helpers shared with the app's source layer. */
object NeteaseAudio {
    fun isPreviewAudio(raw: JsonObject): Boolean = NeteaseParsing.isPreviewAudio(raw)
    fun audioStream(raw: JsonObject): NeteaseAudioStream? = NeteaseParsing.audioStream(raw)
}

/** Pure JSON mapping helpers for the NetEase endpoints, kept testable without a live session. */
internal object NeteaseParsing {
    const val ALBUM_PREFIX = "ncmal:"
    const val ARTIST_PREFIX = "ncmart:"
    const val STYLE_PREFIX = "style:"
    const val CHART_PREFIX = "chart:"

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull ?: 0L
    private fun JsonObject.int(key: String) = (get(key) as? JsonPrimitive)?.intOrNull ?: 0
    private fun JsonObject.bool(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.obj(key: String) = get(key) as? JsonObject
    private fun JsonObject.array(key: String) = get(key) as? JsonArray

    fun image(value: String?): String? = value?.takeIf { it.isNotBlank() }?.let { raw ->
        val https = raw.replace("http://", "https://")
        if (https.contains("?")) https else "$https?param=600y600"
    }

    private fun durationText(ms: Long): String? = ms.takeIf { it > 0 }?.let {
        val total = it / 1000
        "%d:%02d".format(java.util.Locale.ROOT, total / 60, total % 60)
    }

    fun isNeteaseId(value: String): Boolean = value.isNotBlank() && value.all(Char::isDigit)

    /** Unwrap NetEase's common `{song: {...}}`, `{songInfo: {...}}`, `{data: {...}}` wrappers. */
    private fun unwrapSong(raw: JsonObject): JsonObject {
        val wrapped = raw["song"] as? JsonObject ?: raw["songInfo"] as? JsonObject
        if (wrapped != null && wrapped.long("id") > 0) return wrapped
        val data = raw["data"] as? JsonObject
        if (raw["id"] == null && data != null) return data
        return raw
    }

    fun song(raw: JsonObject): Song? {
        val value = unwrapSong(raw)
        val id = value.long("id").takeIf { it > 0 } ?: return null
        val artistArray = ((value["ar"] ?: value["artists"]) as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
        val album = (value["al"] ?: value["album"]) as? JsonObject
        val artists = artistArray.mapNotNull { artist ->
            val name = artist.text("name")
            if (name.isBlank()) null else ArtistRef(
                name,
                artist.long("id").takeIf { it > 0 }?.let { ARTIST_PREFIX + it },
            )
        }
        val durationMs = value.long("dt").takeIf { it > 0 }
            ?: value.long("duration").takeIf { it > 0 }
            ?: value.long("interval").times(1000)
        return Song(
            videoId = id.toString(),
            title = value.text("name").ifBlank { value.text("title") },
            artist = artists.joinToString(" / ") { it.name }.ifBlank { value.text("artist") },
            thumbnailUrl = image(
                album?.text("picUrl")?.takeIf { it.isNotBlank() }
                    ?: value.text("picUrl").takeIf { it.isNotBlank() },
            ),
            durationText = durationText(durationMs),
            artistId = artists.firstOrNull()?.browseId,
            artists = artists,
            albumId = album?.long("id")?.takeIf { it > 0 }?.let { ALBUM_PREFIX + it },
            albumName = album?.text("name")?.takeIf { it.isNotBlank() }
                ?: value.text("album").takeIf { it.isNotBlank() },
            isExplicit = null,
            playbackSourceId = album?.long("id")?.takeIf { it > 0 }?.let { ALBUM_PREFIX + it },
        )
    }

    fun songs(array: JsonArray?): List<Song> =
        array.orEmpty().mapNotNull { it as? JsonObject }.mapNotNull(::song).filter { it.title.isNotBlank() }

    fun songs(rows: List<JsonObject>): List<Song> =
        rows.mapNotNull(::song).filter { it.title.isNotBlank() }

    data class ArtistSublistPage(
        val items: List<CachedArtistSubscription>,
        val hasMore: Boolean,
    )

    /**
     * The signed-in account's followed artists (`/api/artist/sublist`).
     * NetEase returns `{ data: [{ id, name, picUrl, ... }], hasMore }`.
     */
    fun parseArtistSublist(raw: JsonObject, pageSize: Int = 100): ArtistSublistPage {
        val rows = (raw["data"] as? JsonArray ?: raw["artists"] as? JsonArray).orEmpty()
        val items = rows.filterIsInstance<JsonObject>().mapNotNull { row ->
            val id = row.long("id").takeIf { it > 0 } ?: return@mapNotNull null
            val alias = (row["alias"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
            val name = row.text("name").ifBlank { alias.firstOrNull().orEmpty() }
            CachedArtistSubscription(
                id = id,
                name = name,
                thumbnailUrl = image(row.text("picUrl").ifBlank { row.text("img1v1Url") }),
            )
        }
        val hasMore = rowHasMore(raw) ?: (items.size >= pageSize)
        return ArtistSublistPage(items, hasMore)
    }

    private fun rowHasMore(raw: JsonObject): Boolean? =
        (raw["hasMore"] as? JsonPrimitive)?.booleanOrNull
            ?: (raw["more"] as? JsonPrimitive)?.booleanOrNull

    /**
     * Song arrays from the differing NetEase response envelopes:
     * `result[{song}]` (personalized/newsong), `data.songs` (style/simi),
     * `data[{songInfo}]` (radio/get), `songs` (simiSong), top-level arrays.
     */
    fun parseSongList(raw: JsonObject): List<Song> {
        val out = mutableListOf<Song>()
        fun addElements(elements: JsonArray?) {
            elements.orEmpty().mapNotNull { it as? JsonObject }.forEach { item ->
                song(item)?.let { if (it.title.isNotBlank()) out += it }
            }
        }
        val data = raw["data"]
        when (data) {
            is JsonArray -> addElements(data)
            is JsonObject -> {
                addElements(data.array("songs"))
                addElements(data.array("songList"))
                addElements(data.array("dailySongs"))
                addElements(data.array("data"))
                addElements(data.array("list"))
            }
            else -> Unit
        }
        addElements(raw.array("songs"))
        addElements(raw.array("result"))
        addElements(raw.array("recommend"))
        addElements(raw.array("list"))
        addElements(raw.array("data"))
        return out.distinctBy { it.videoId }
    }

    fun playlistItem(raw: JsonObject): ShelfItem? {
        val id = raw.long("id").takeIf { it > 0 } ?: return null
        val title = raw.text("name").ifBlank { return null }
        val count = raw.long("playCount").takeIf { it > 0 }
        return ShelfItem(
            title = title,
            subtitle = count?.let { "$it 次播放" }.orEmpty(),
            thumbnailUrl = image(raw.text("coverImgUrl").ifBlank { raw.text("picUrl") }),
            videoId = null,
            browseId = "VL$id",
        )
    }

    fun parsePlaylistItems(raw: JsonObject): List<ShelfItem> {
        val out = mutableListOf<ShelfItem>()
        fun add(array: JsonArray?) {
            array.orEmpty().mapNotNull { it as? JsonObject }.mapNotNull(::playlistItem).forEach { out += it }
        }
        add(raw.array("recommend"))
        add(raw.array("result"))
        add(raw.array("list"))
        add(raw.array("playlists"))
        add(raw.array("playlist"))
        (raw["data"] as? JsonObject)?.let { data ->
            add(data.array("list"))
            add(data.array("playlists"))
            add(data.array("data"))
        }
        add(raw.array("data"))
        return out.distinctBy { it.browseId ?: it.title }
    }

    fun albumItem(raw: JsonObject): ShelfItem? {
        val id = raw.long("id").takeIf { it > 0 } ?: return null
        val artists = ((raw["artists"] ?: raw["artist"]) as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.text("name") }
        val artistText = artists.joinToString(" / ").ifBlank { raw.obj("artist")?.text("name").orEmpty() }
        val publishTime = raw.long("publishTime")
        val year = if (publishTime > 0) {
            java.time.Instant.ofEpochMilli(publishTime)
                .atZone(java.time.ZoneOffset.UTC)
                .year
                .takeIf { it in 1900..2100 }
        } else null
        val rawType = raw.text("type")
        val typeLabel = when {
            rawType.contains("EP", ignoreCase = true) -> "EP"
            rawType.contains("Single", ignoreCase = true) || rawType.contains("单曲") -> "Single"
            else -> null
        }
        val subtitle = listOfNotNull(
            typeLabel,
            artistText.takeIf { it.isNotBlank() },
            year?.toString(),
        ).joinToString(" · ")
        return ShelfItem(
            title = raw.text("name"),
            subtitle = subtitle,
            thumbnailUrl = image(raw.text("picUrl")),
            videoId = null,
            browseId = ALBUM_PREFIX + id,
        )
    }

    /** Parses artist rows from endpoints such as `/api/discovery/simiArtist`. */
    fun parseArtistItems(raw: JsonObject): List<ShelfItem> {
        val rows = (raw["artists"] as? JsonArray
            ?: (raw["data"] as? JsonObject)?.array("artists")
            ?: raw["data"] as? JsonArray).orEmpty()
        return rows.filterIsInstance<JsonObject>().mapNotNull { artist ->
            val id = artist.long("id").takeIf { it > 0 } ?: return@mapNotNull null
            val name = artist.text("name").ifBlank { return@mapNotNull null }
            ShelfItem(
                title = name,
                subtitle = "歌手",
                thumbnailUrl = image(artist.text("picUrl").ifBlank { artist.text("img1v1Url") }),
                videoId = null,
                browseId = ARTIST_PREFIX + id,
            )
        }.distinctBy { it.browseId }
    }

    /**
     * `/api/tag/list/get` returns `{data: [{tagId,tagName,enName,childrenTags: [...]}]}`.
     * The Explore UI is a flat grid, so each top-level category becomes a section and
     * its leaf tags (recursively) become playable style cards.
     */
    fun parseStyleSections(raw: JsonObject): List<MoodGenreSection> {
        val roots = (raw["data"] as? JsonArray)
            ?: (raw["data"] as? JsonObject)?.array("tags")
            ?: raw.array("tags")
            ?: JsonArray(emptyList())
        fun leaves(node: JsonObject): List<MoodGenre> {
            val children = node.array("childrenTags").orEmpty().filterIsInstance<JsonObject>()
            if (children.isEmpty()) {
                val tagName = node.text("tagName").ifBlank { node.text("name") }
                val tagId = node.long("tagId").takeIf { it > 0 } ?: node.long("id")
                if (tagName.isBlank() || tagId <= 0) return emptyList()
                return listOf(MoodGenre(tagName, STYLE_PREFIX + tagId, null, null, null))
            }
            return children.flatMap { leaves(it) }
        }
        return roots.filterIsInstance<JsonObject>().mapNotNull { root ->
            val title = root.text("tagName").ifBlank { root.text("name").ifBlank { "曲风" } }
            val items = leaves(root).distinctBy { it.browseId }
            if (items.isEmpty()) null else MoodGenreSection(title, items)
        }
    }

    /** All tag nodes in `/api/tag/list/get`, including nested child tags. */
    fun styleTagRefs(raw: JsonObject): List<NeteaseStyleTag> {
        val roots = (raw["data"] as? JsonArray)
            ?: (raw["data"] as? JsonObject)?.array("tags")
            ?: raw.array("tags")
            ?: JsonArray(emptyList())
        val out = mutableListOf<NeteaseStyleTag>()
        fun visit(node: JsonObject) {
            val name = node.text("tagName").ifBlank { node.text("name") }
            val id = node.long("tagId").takeIf { it > 0 } ?: node.long("id")
            if (id > 0 && name.isNotBlank()) {
                out += NeteaseStyleTag(id.toString(), name, node.text("enName"))
            }
            node.array("childrenTags")?.filterIsInstance<JsonObject>()?.forEach(::visit)
        }
        roots.filterIsInstance<JsonObject>().forEach(::visit)
        return out.distinctBy { it.id }
    }

    /**
     * Resolves a mood's preferred NetEase tags in preference order. Exact matches
     * win over substring matches; tags match on either their Chinese or English name.
     */
    fun matchStyleTags(raw: JsonObject, wanted: List<String>, limit: Int = 2): List<NeteaseStyleTag> {
        val tags = styleTagRefs(raw)
        val out = mutableListOf<NeteaseStyleTag>()
        for (word in wanted) {
            val needle = word.trim()
            if (needle.isBlank()) continue
            val found = tags.firstOrNull { tag ->
                out.none { it.id == tag.id } && listOf(tag.name, tag.enName).any { name ->
                    name.equals(needle, ignoreCase = true) ||
                        name.contains(needle, ignoreCase = true) ||
                        (name.length >= 2 && needle.contains(name, ignoreCase = true))
                }
            } ?: continue
            out += found
            if (out.size >= limit) break
        }
        return out
    }

    /**
     * NetEase's player URL response marks a VIP/preview clip with a non-null
     * `freeTrialInfo`; sometimes it also returns a 30s `time` with no usable
     * full track. Both must not be treated as a normal full-length stream.
     */
    fun isPreviewAudio(raw: JsonObject): Boolean {
        val trial = raw["freeTrialInfo"]
        if (trial != null && trial !is kotlinx.serialization.json.JsonNull) return true
        return false
    }

    fun audioStream(raw: JsonObject): NeteaseAudioStream? {
        val url = raw.text("url").takeIf { it.isNotBlank() } ?: return null
        val type = raw.text("type").lowercase().takeIf { it.isNotBlank() }
            ?: url.substringBefore('?').substringAfterLast('.', "mp3")
        val br = raw.long("br").takeIf { it > 0 }?.div(1000)?.toInt()
        val durationSec = raw.long("time").takeIf { it > 0 }?.div(1000)?.toInt()
        return NeteaseAudioStream(
            url = url,
            type = type,
            kbps = br,
            durationSec = durationSec,
            preview = isPreviewAudio(raw),
        )
    }

    fun chartGenres(raw: JsonObject): List<MoodGenre> =
        parsePlaylistItems(raw).filter { it.browseId != null }.map { item ->
            MoodGenre(
                title = item.title,
                browseId = CHART_PREFIX + item.browseId!!.removePrefix("VL"),
                params = null,
                thumbnailUrl = item.thumbnailUrl,
                stripeColor = null,
            )
        }

    fun Song.toShelfItem(): ShelfItem = ShelfItem(
        title = title,
        subtitle = artist,
        thumbnailUrl = thumbnailUrl,
        videoId = videoId,
        browseId = null,
        durationText = durationText,
    )
}
