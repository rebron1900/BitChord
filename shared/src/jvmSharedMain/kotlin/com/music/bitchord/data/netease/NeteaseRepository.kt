package com.music.bitchord.data.netease

import com.music.bitchord.data.LikeState
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.innertube.InnertubeParser
import com.music.bitchord.data.model.Account
import com.music.bitchord.data.model.AccountChannel
import com.music.bitchord.data.model.ArtistPage
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.HomeChip
import com.music.bitchord.data.model.HomeFeed
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.KeyedMix
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.LibraryState
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.MoodGenre
import com.music.bitchord.data.model.MoodGenreSection
import com.music.bitchord.data.model.PlaylistPrivacy
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.SongMenu
import com.music.bitchord.data.model.TopPickMood
import com.music.bitchord.data.model.SubscriptionState
import com.music.bitchord.data.model.UserPlaylist
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * NetEase Cloud Music catalogue adapter for BitChord's existing model contract.
 *
 * BitChord's UI and playback stack were written against YouTube Music's [Song] and browse ids.
 * This class keeps those shapes intact: a NetEase track's numeric id becomes [Song.videoId], and
 * NetEase playlists keep the `VL<id>` browse-id convention the app already uses for user
 * playlists. Albums and artists use explicit `ncmal:` / `ncmart:` prefixes.
 */
object NeteaseRepository {

    private const val ALBUM_PREFIX = "ncmal:"
    private const val ARTIST_PREFIX = "ncmart:"
    private const val LIKED_BROWSE = "VLLM"
    private const val LIKED_PREFIX = "ncm-liked"

    private val gateway: NeteaseGateway get() = NeteaseService.gateway()

    private class DailyIdsSnapshot(val revision: Long, val atMs: Long, val ids: Set<String>)
    @Volatile private var recentDailyIds: DailyIdsSnapshot? = null

    // ---- JSON helpers ----------------------------------------------------

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull ?: 0L
    private fun JsonObject.int(key: String) = (get(key) as? JsonPrimitive)?.intOrNull ?: 0
    private fun JsonObject.bool(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.obj(key: String) = get(key) as? JsonObject ?: buildJsonObjectEmpty()
    private fun JsonObject.array(key: String) = get(key) as? JsonArray ?: JsonArray(emptyList())
    private fun buildJsonObjectEmpty() = JsonObject(emptyMap())
    private fun JsonElement?.asObject() = this as? JsonObject

    private fun image(value: String?): String? = value?.takeIf { it.isNotBlank() }?.let { raw ->
        val https = raw.replace("http://", "https://")
        if (https.contains("?")) https else "$https?param=600y600"
    }

    private fun durationText(ms: Long): String? = ms.takeIf { it > 0 }?.let {
        val total = it / 1000
        "%d:%02d".format(java.util.Locale.ROOT, total / 60, total % 60)
    }

    internal fun isNeteaseId(value: String): Boolean = value.isNotBlank() && value.all(Char::isDigit)

    private fun song(raw: JsonObject): Song? = NeteaseParsing.song(raw)

    private fun songsOf(rows: List<JsonObject>): List<Song> = NeteaseParsing.songs(rows)

    private fun songsOf(array: JsonArray): List<Song> = NeteaseParsing.songs(array)

    private fun playlistItem(raw: JsonObject): ShelfItem? = NeteaseParsing.playlistItem(raw)

    private fun albumItem(raw: JsonObject): ShelfItem? = NeteaseParsing.albumItem(raw)

    private suspend fun recommendedPlaylists(limit: Int = 20): List<ShelfItem> {
        val out = linkedMapOf<String, ShelfItem>()
        fun add(raw: JsonObject?) {
            raw?.let { NeteaseParsing.parsePlaylistItems(it) }.orEmpty().forEach { item ->
                out.putIfAbsent(item.browseId ?: item.title, item)
            }
        }
        add(runCatching { gateway.recommendResource() }.getOrNull())
        if (out.size < 6) add(runCatching { gateway.personalizedPlaylists(limit) }.getOrNull())
        if (out.size < 6) add(runCatching { gateway.toplist() }.getOrNull())
        return out.values.take(limit)
    }

    private suspend fun publicNewSongs(limit: Int = 30): List<Song> =
        runCatching { NeteaseParsing.parseSongList(gateway.personalizedNewSongs(limit)) }.getOrDefault(emptyList())

    private suspend fun topChartSongs(limit: Int = 30): List<Song> {
        val top = runCatching { gateway.toplist() }.getOrNull() ?: return emptyList()
        val playlists = (top["list"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        for (playlist in playlists.take(4)) {
            val id = playlist.long("id").takeIf { it > 0 } ?: continue
            val detail = runCatching { gateway.playlistDetail(id.toString()) }.getOrNull() ?: continue
            val songs = playlistSongs(detail.obj("playlist"))
            if (songs.isNotEmpty()) return songs.take(limit)
        }
        return emptyList()
    }

    private suspend fun playlistSongs(playlist: JsonObject): List<Song> {
        val tracks = playlist.array("tracks").filterIsInstance<JsonObject>()
        if (tracks.isNotEmpty()) return songsOf(tracks)
        val ids = playlist.array("trackIds").filterIsInstance<JsonObject>()
            .mapNotNull { it.long("id").takeIf { value -> value > 0 } }
        return ids.chunked(500).flatMap { chunk ->
            runCatching { songsOf(gateway.songDetail(chunk).array("songs")) }.getOrDefault(emptyList())
        }
    }

    private fun playlistBrowseId(id: String) = id.removePrefix("VL")

    private fun isPlaylistLiked(browseId: String) = browseId == LIKED_BROWSE || browseId == LIKED_PREFIX

    private fun numericId(value: String): String? {
        val stripped = value.removePrefix("VL")
            .removePrefix(ALBUM_PREFIX).removePrefix(ARTIST_PREFIX)
        return stripped.takeIf { isNeteaseId(it) }
    }

    private suspend fun loggedInUid(client: NeteaseGateway): Long? {
        client.sessions.ready.await()
        val state = client.sessions.state.value
        if (!state.loggedIn || state.stale) return null
        return state.profile?.uid?.takeIf { it > 0 }
    }

    private suspend fun refreshArtistSubscriptions(client: NeteaseGateway, uid: Long) {
        val all = mutableListOf<CachedArtistSubscription>()
        var offset = 0
        var pages = 0
        while (pages < 50) {
            val page = NeteaseParsing.parseArtistSublist(client.artistSublist(limit = 100, offset = offset))
            all += page.items
            pages++
            if (!page.hasMore || page.items.isEmpty()) break
            offset += page.items.size
        }
        NeteaseArtistCache.replaceAll(uid, all)
    }

    private suspend fun artistSubscribed(client: NeteaseGateway, uid: Long?, artistId: String): Boolean {
        if (uid == null) return false
        runCatching { refreshArtistSubscriptions(client, uid) }
        return artistId.toLongOrNull()?.let { NeteaseArtistCache.isSubscribed(uid, it) } ?: false
    }

    private fun profileAccount(profile: NeteaseProfile?): Account {
        return Account(
            name = profile?.nickname?.takeIf { it.isNotBlank() } ?: "网易云音乐",
            email = profile?.uid?.let { "网易云 ID $it" } ?: "未登录",
            thumbnailUrl = image(profile?.avatarUrl),
        )
    }

    // ---- Login / account -------------------------------------------------

    suspend fun account(): Account = profileAccount(gateway.account())

    suspend fun accountChannels(): List<AccountChannel> {
        val profile = gateway.account()
        return listOf(
            AccountChannel(
                name = profile?.nickname.orEmpty().ifBlank { "网易云音乐" },
                subtitle = profile?.uid?.let { "网易云 ID $it" }.orEmpty(),
                thumbnailUrl = image(profile?.avatarUrl),
                pageId = profile?.uid?.toString(),
                dataSyncId = profile?.uid?.toString(),
                activeOnWeb = true,
            ),
        )
    }

    // ---- Discovery -------------------------------------------------------

    suspend fun home(): HomeFeed {
        val shelves = mutableListOf<HomeShelf>()
        val dailyResult = runCatching { gateway.daily() }.getOrNull()
        var dailySongs = dailyResult?.let { songsOf(it.array("daily")) }.orEmpty()
        var forYou = dailyResult?.let { songsOf(it.array("forYou")) }.orEmpty()
        if (dailySongs.isNotEmpty()) {
            recentDailyIds = DailyIdsSnapshot(
                revision = gateway.sessions.state.value.revision,
                atMs = System.currentTimeMillis(),
                ids = dailySongs.map { it.videoId }.toSet(),
            )
        }
        // Logged-out or stale cookies can make daily endpoints return 301/401; fall back to
        // the public personalized endpoints so Home, Quick Picks and recents always have rows.
        if (dailySongs.isEmpty()) dailySongs = publicNewSongs(30)
        if (forYou.isEmpty()) forYou = dailySongs
        if (dailySongs.isEmpty() && forYou.isEmpty()) {
            val charts = topChartSongs(30)
            if (charts.isNotEmpty()) {
                shelves += HomeShelf("热门歌曲", charts.map { it.toShelfItem("热门歌曲") }, layout = ShelfLayout.LIST)
            }
        }
        if (dailySongs.isNotEmpty()) {
            shelves += HomeShelf(
                title = "每日推荐",
                items = dailySongs.map { it.toShelfItem("每日推荐") },
                layout = ShelfLayout.LIST,
            )
        }
        if (forYou.isNotEmpty()) {
            shelves += HomeShelf(
                title = "为你推荐",
                items = forYou.map { it.toShelfItem("为你推荐") },
                layout = ShelfLayout.LIST,
            )
        }
        val playlists = recommendedPlaylists(20)
        if (playlists.isNotEmpty()) {
            shelves += HomeShelf("推荐歌单", playlists, moreBrowseId = "ncm:playlists")
        }
        val recent = runCatching { recentSongs(50) }.getOrDefault(emptyList())
        if (recent.isNotEmpty()) {
            shelves += HomeShelf(
                title = "最近播放",
                items = recent.take(20).map { it.toShelfItem("最近播放") },
                layout = ShelfLayout.LIST,
            )
        }
        return HomeFeed(shelves = shelves, continuation = null, chips = emptyList<HomeChip>())
    }

    suspend fun homeRecentlyPlayed(): HomeShelf? {
        val songs = runCatching { recentSongs(20) }.getOrDefault(emptyList())
        if (songs.isEmpty()) return null
        return HomeShelf(
            title = YtMusicRepository.RECENT_TITLE,
            items = songs.map { it.toShelfItem("最近播放") },
            layout = ShelfLayout.LIST,
        )
    }

    private fun Song.toShelfItem(source: String) = ShelfItem(
        title = title,
        subtitle = artist,
        thumbnailUrl = thumbnailUrl,
        videoId = videoId,
        browseId = null,
        durationText = durationText,
    )

    suspend fun homeSupplement(browseId: String): List<HomeShelf> = when (browseId) {
        "FEmusic_new_releases" -> {
            // New songs come from the public new-release endpoint and never repeat
            // today's Daily Recommendations shelf. If that endpoint shares songs
            // with Daily (logged out, since Daily then falls back to it), fall
            // back to the charts so the row is still different.
            val currentRev = gateway.sessions.state.value.revision
            val now = System.currentTimeMillis()
            val cached = recentDailyIds?.takeIf { it.revision == currentRev && now - it.atMs < 60_000L }?.ids
            val dailyIds = cached ?: runCatching { songsOf(gateway.daily().array("daily")) }
                .getOrDefault(emptyList()).map { it.videoId }.toSet()
            val fresh = publicNewSongs(30).filterNot { it.videoId in dailyIds }
                .ifEmpty { topChartSongs(30).filterNot { it.videoId in dailyIds } }
            if (fresh.isEmpty()) emptyList() else listOf(
                HomeShelf("新歌推荐", fresh.map { it.toShelfItem("新歌推荐") }, layout = ShelfLayout.LIST),
            )
        }
        "FEmusic_explore" -> {
            // Explore's own tab renders style categories; the Home shelf stays playable by
            // using chart playlists whose VL browse ids open the normal detail page.
            val charts = runCatching { gateway.toplist() }.getOrNull()
                ?.let { NeteaseParsing.parsePlaylistItems(it) }.orEmpty()
                .ifEmpty { recommendedPlaylists(12) }
            if (charts.isEmpty()) emptyList() else listOf(HomeShelf("热门榜单", charts.take(12)))
        }
        "ncm:playlists" -> {
            val playlists = recommendedPlaylists(20)
            if (playlists.isEmpty()) emptyList() else listOf(HomeShelf("推荐歌单", playlists))
        }
        else -> emptyList()
    }

    suspend fun quickPicks(excludeClientIds: Set<String>): List<Song> {
        val daily = runCatching { gateway.daily() }.getOrNull()
        val base = daily?.let { songsOf(it.array("forYou")) + songsOf(it.array("daily")) }
            .orEmpty().ifEmpty { publicNewSongs(30) }
        val recent = if (base.size < 10) runCatching { recentSongs(30) }.getOrDefault(emptyList()) else emptyList()
        val charts = if (base.size + recent.size < 10) runCatching { topChartSongs(30) }.getOrDefault(emptyList()) else emptyList()
        val candidates = (base + recent + charts).distinctBy { it.videoId }
            .filterNot { it.videoId in excludeClientIds }
        return candidates.take(30)
    }

    suspend fun moodAndGenres(): List<MoodGenreSection> {
        val sections = mutableListOf<MoodGenreSection>()
        runCatching { gateway.styleList() }.getOrNull()?.let { raw ->
            sections += NeteaseParsing.parseStyleSections(raw)
        }
        runCatching { gateway.toplist() }.getOrNull()?.let { raw ->
            val charts = NeteaseParsing.chartGenres(raw).take(12)
            if (charts.isNotEmpty()) sections += MoodGenreSection("热门榜单", charts)
        }
        return sections
    }

    suspend fun moodGenreShelves(
        browseId: String,
        params: String? = null,
        mood: String? = null,
    ): List<HomeShelf> {
        if (browseId.startsWith(NeteaseParsing.CHART_PREFIX)) {
            val id = browseId.removePrefix(NeteaseParsing.CHART_PREFIX)
            val raw = runCatching { gateway.playlistDetail(id) }.getOrNull() ?: return emptyList()
            val playlist = raw.obj("playlist")
            val songs = playlistSongs(playlist)
            if (songs.isEmpty()) return emptyList()
            return listOf(
                HomeShelf(
                    title = playlist.text("name").ifBlank { "榜单歌曲" },
                    subtitle = playlist.obj("creator").text("nickname"),
                    items = songs.map { it.toShelfItem("榜单") },
                    layout = ShelfLayout.LIST,
                ),
            )
        }
        if (browseId.startsWith(NeteaseParsing.STYLE_PREFIX)) {
            val tagId = browseId.removePrefix(NeteaseParsing.STYLE_PREFIX)
            val raw = runCatching { gateway.styleSongs(tagId, size = 50) }.getOrNull() ?: return emptyList()
            val detail = runCatching { gateway.styleDetail(tagId) }.getOrNull()?.obj("data")
            val songs = NeteaseParsing.parseSongList(raw)
            val shelves = mutableListOf<HomeShelf>()
            if (songs.isNotEmpty()) {
                shelves += HomeShelf(
                    title = detail?.text("name").orEmpty().ifBlank { "曲风歌曲" },
                    items = songs.map { it.toShelfItem("曲风") },
                    layout = ShelfLayout.LIST,
                )
            }
            return shelves
        }
        // Top Picks mood cards and Find Your Mood tiles use YouTube's category
        // browse id plus a per-mood params token. Resolve that mood to its own
        // NetEase tag/search recipe instead of handing every card the same
        // recommended playlists.
        val query = if (browseId == TopPickMood.CATEGORY_BROWSE_ID || mood != null) {
            NeteaseMoodCatalog.queryForMood(mood) ?: NeteaseMoodCatalog.queryForParams(params)
        } else {
            NeteaseMoodCatalog.queryForParams(params)
        } ?: return emptyList()
        return moodShelves(query)
    }

    private suspend fun moodShelves(query: NeteaseMoodQuery): List<HomeShelf> {
        val styleRaw = runCatching { gateway.styleList() }.getOrNull()
        val matchedTags = styleRaw?.let { NeteaseParsing.matchStyleTags(it, query.tagNames, limit = 2) }.orEmpty()
        val styleSongs = mutableListOf<Song>()
        val matchedNames = mutableListOf<String>()
        for (tag in matchedTags) {
            val raw = runCatching { gateway.styleSongs(tag.id, size = 50) }.getOrNull() ?: continue
            val songs = NeteaseParsing.parseSongList(raw)
            if (songs.isNotEmpty()) {
                matchedNames += tag.name
                styleSongs += songs
            }
        }
        val distinctStyleSongs = styleSongs.distinctBy { it.videoId }.take(60)
        if (distinctStyleSongs.isNotEmpty()) {
            val title = matchedNames.firstOrNull() ?: query.label
            return listOf(
                HomeShelf(
                    title = title,
                    subtitle = query.label.takeIf { it != title }.orEmpty(),
                    items = distinctStyleSongs.map { it.toShelfItem(query.label) },
                    layout = ShelfLayout.LIST,
                ),
            )
        }
        for (term in query.searchTerms) {
            val raw = runCatching { gateway.search(term, 1, 30) }.getOrNull() ?: continue
            val songs = songsOf(raw.obj("result").array("songs")).take(30)
            if (songs.isNotEmpty()) {
                return listOf(
                    HomeShelf(
                        title = term,
                        subtitle = query.label,
                        items = songs.map { it.toShelfItem(query.label) },
                        layout = ShelfLayout.LIST,
                    ),
                )
            }
        }
        val playlists = linkedMapOf<String, ShelfItem>()
        for (term in query.searchTerms) {
            val raw = runCatching { gateway.search(term, 1000, 20) }.getOrNull() ?: continue
            val items = NeteaseParsing.parsePlaylistItems(raw.obj("result"))
            items.forEach { item ->
                item.browseId?.let { id -> playlists.putIfAbsent(id, item) }
            }
            if (playlists.size >= 6) break
        }
        if (playlists.isNotEmpty()) {
            return listOf(
                HomeShelf(
                    title = query.label,
                    subtitle = query.tagNames.firstOrNull().orEmpty(),
                    items = playlists.values.take(12).toList(),
                ),
            )
        }
        return emptyList()
    }

    // ---- Search ----------------------------------------------------------

    suspend fun searchPage(query: String, filter: SearchFilter): YtMusicRepository.SearchPage =
        withContext(Dispatchers.IO) {
            if (query.isBlank()) return@withContext YtMusicRepository.SearchPage(emptyList(), null)
            val rows = mutableListOf<SearchResult>()
            when (filter) {
                SearchFilter.SONGS, SearchFilter.VIDEOS -> {
                    rows += searchSongs(query, 30).map { SearchResult.Track(it) }
                }
                SearchFilter.LIBRARY -> {
                    rows += likedSongs().filter {
                        it.title.contains(query, true) || it.artist.contains(query, true)
                    }.map { SearchResult.Track(it) }
                }
                SearchFilter.ALBUMS -> rows += searchBrowse(query, 10, BrowseType.ALBUM)
                SearchFilter.ARTISTS -> rows += searchBrowse(query, 100, BrowseType.ARTIST)
                SearchFilter.PLAYLISTS -> rows += searchBrowse(query, 1000, BrowseType.PLAYLIST)
                SearchFilter.ALL -> {
                    val songs = searchSongs(query, 20)
                    songs.forEachIndexed { index, song ->
                        rows += if (index == 0) SearchResult.TopTrack(song) else SearchResult.Track(song)
                    }
                    rows += searchBrowse(query, 10, BrowseType.ALBUM).take(4)
                    rows += searchBrowse(query, 100, BrowseType.ARTIST).take(4)
                    rows += searchBrowse(query, 1000, BrowseType.PLAYLIST).take(6)
                }
            }
            YtMusicRepository.SearchPage(rows.distinctBy { resultKey(it) }, continuation = null)
        }

    private fun resultKey(result: SearchResult): String = when (result) {
        is SearchResult.TopTrack -> "s:${result.song.videoId}"
        is SearchResult.Track -> "s:${result.song.videoId}"
        is SearchResult.Browse -> "b:${result.item.browseId}"
    }

    private suspend fun searchSongs(query: String, limit: Int): List<Song> {
        val raw = gateway.search(query, 1, limit)
        return songsOf(raw.obj("result").array("songs"))
    }

    private suspend fun searchBrowse(query: String, type: Int, browseType: BrowseType): List<SearchResult.Browse> {
        val raw = gateway.search(query, type, 20).obj("result")
        return when (type) {
            10 -> raw.array("albums").filterIsInstance<JsonObject>().mapNotNull { album ->
                val id = album.long("id").takeIf { it > 0 } ?: return@mapNotNull null
                SearchResult.Browse(
                    BrowseItem(
                        browseId = ALBUM_PREFIX + id,
                        title = album.text("name"),
                        subtitle = ((album["artists"] as? JsonArray).orEmpty()
                            .mapNotNull { (it as? JsonObject)?.text("name") }
                            .joinToString(" / ")).ifBlank { album.obj("artist").text("name") },
                        thumbnailUrl = image(album.text("picUrl")),
                        type = browseType,
                    ),
                )
            }
            100 -> raw.array("artists").filterIsInstance<JsonObject>().mapNotNull { artist ->
                val id = artist.long("id").takeIf { it > 0 } ?: return@mapNotNull null
                SearchResult.Browse(
                    BrowseItem(
                        browseId = ARTIST_PREFIX + id,
                        title = artist.text("name"),
                        subtitle = "歌手",
                        thumbnailUrl = image(artist.text("picUrl").ifBlank { artist.text("img1v1Url") }),
                        type = browseType,
                    ),
                )
            }
            else -> raw.array("playlists").filterIsInstance<JsonObject>().mapNotNull { playlist ->
                val id = playlist.long("id").takeIf { it > 0 } ?: return@mapNotNull null
                SearchResult.Browse(
                    BrowseItem(
                        browseId = "VL$id",
                        title = playlist.text("name"),
                        subtitle = playlist.obj("creator").text("nickname").ifBlank { "歌单" },
                        thumbnailUrl = image(playlist.text("coverImgUrl")),
                        type = browseType,
                    ),
                )
            }
        }
    }

    suspend fun searchSuggestions(input: String): List<String> {
        if (input.isBlank()) return emptyList()
        val raw = runCatching { gateway.searchSuggest(input) }.getOrNull() ?: return emptyList()
        val result = raw["result"] as? JsonObject ?: raw
        val allMatch = result["allMatch"] as? JsonArray ?: JsonArray(emptyList())
        return allMatch.filterIsInstance<JsonObject>().mapNotNull { item ->
            item.text("keyword").ifBlank { item.text("name") }.takeIf { it.isNotBlank() }
        }.distinct().take(10)
    }

    suspend fun searchTypeahead(input: String): YtMusicRepository.SearchPage {
        if (input.isBlank()) return YtMusicRepository.SearchPage(emptyList(), null)
        val songs = runCatching { searchSongs(input, 8) }.getOrDefault(emptyList())
        val artists = runCatching { searchBrowse(input, 100, BrowseType.ARTIST).take(3) }.getOrDefault(emptyList())
        val albums = runCatching { searchBrowse(input, 10, BrowseType.ALBUM).take(3) }.getOrDefault(emptyList())
        return YtMusicRepository.SearchPage(
            rows = songs.map { SearchResult.Track(it) } + artists + albums,
            continuation = null,
        )
    }

    // ---- Library & history ----------------------------------------------

    suspend fun likedIds(client: NeteaseGateway = NeteaseService.gateway()): List<Long> {
        client.sessions.ready.await()
        val expected = client.sessions.state.value
        if (!expected.loggedIn || expected.stale) return emptyList()
        val uid = expected.profile?.uid?.toString() ?: return emptyList()
        val raw = runCatching { client.likelist(uid) }.getOrNull() ?: return emptyList()
        val array = (raw["ids"] ?: raw["data"]) as? JsonArray ?: return emptyList()
        return array.mapNotNull { (it as? JsonPrimitive)?.longOrNull ?: (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull() }
    }

    suspend fun likedSongs(client: NeteaseGateway = NeteaseService.gateway()): List<Song> {
        val ids = likedIds(client)
        if (ids.isEmpty()) return emptyList()
        val songs = ids.chunked(500).flatMap { chunk ->
            runCatching { songsOf(client.songDetail(chunk).array("songs")) }.getOrDefault(emptyList())
        }
        return songs
    }

    suspend fun library(client: NeteaseGateway = NeteaseService.gateway()): LibraryPage = withContext(Dispatchers.IO) {
        val uid = loggedInUid(client)
        val liked = runCatching { likedSongs(client) }.getOrDefault(emptyList())
        LikeState.seedLiked(liked.mapTo(HashSet()) { it.videoId })
        val profile = client.sessions.state.value.profile
        val owned = if (profile != null) {
            runCatching { client.userPlaylists(profile.uid.toString()) }.getOrNull()
                ?.array("playlist")?.filterIsInstance<JsonObject>()
                ?.mapNotNull(::playlistItem).orEmpty()
        } else emptyList()
        if (uid != null) {
            runCatching { refreshArtistSubscriptions(client, uid) }
        }
        val artists = if (uid != null) {
            NeteaseArtistCache.items(uid).map { it.toShelfItem() }
        } else emptyList()
        val shelves = buildList {
            if (owned.isNotEmpty()) add(HomeShelf(YtMusicRepository.PLAYLISTS_SHELF, owned))
            if (artists.isNotEmpty()) add(HomeShelf("歌手", artists))
        }
        LibraryPage(likedSongs = liked, librarySongs = emptyList(), shelves = shelves)
    }

    suspend fun recentSongs(limit: Int = 50): List<Song> {
        val raw = runCatching { gateway.recent(limit) }.getOrNull() ?: return emptyList()
        return songsOf(raw.array("songs"))
    }

    suspend fun history(): List<Song> = recentSongs(100)

    suspend fun libraryPlaylists(): List<ShelfItem> {
        val profile = gateway.sessions.state.value.profile ?: return emptyList()
        val raw = runCatching { gateway.userPlaylists(profile.uid.toString()) }.getOrNull() ?: return emptyList()
        return raw.array("playlist").filterIsInstance<JsonObject>().mapNotNull(::playlistItem).toMutableList().also {
            it.add(0, ShelfItem("我喜欢的音乐", "歌单", it.firstOrNull()?.thumbnailUrl, null, LIKED_BROWSE))
        }
    }

    suspend fun userPlaylists(): List<UserPlaylist> {
        val profile = gateway.sessions.state.value.profile ?: return emptyList()
        val raw = runCatching { gateway.userPlaylists(profile.uid.toString()) }.getOrNull() ?: return emptyList()
        return raw.array("playlist").filterIsInstance<JsonObject>().mapNotNull { playlist ->
            val id = playlist.long("id").takeIf { it > 0 } ?: return@mapNotNull null
            UserPlaylist(
                playlistId = id.toString(),
                title = playlist.text("name"),
                subtitle = "${playlist.long("trackCount")} 首",
                thumbnailUrl = image(playlist.text("coverImgUrl")),
            )
        }
    }

    // ---- Detail pages ----------------------------------------------------

    suspend fun browseSongs(browseId: String): YtMusicRepository.SongPage = withContext(Dispatchers.IO) {
        when {
            isPlaylistLiked(browseId) -> {
                val songs = likedSongs()
                YtMusicRepository.SongPage(
                    songs = songs,
                    continuation = null,
                    library = LibraryState(LIKED_PREFIX, saved = true),
                    owned = false,
                    header = InnertubeParser.BrowseHeader("我喜欢的音乐", "网易云音乐", songs.firstOrNull()?.thumbnailUrl),
                )
            }
            browseId.startsWith(ALBUM_PREFIX) -> {
                val id = numericId(browseId) ?: error("无效专辑 ID")
                val raw = gateway.album(id)
                val album = raw.obj("album")
                val songs = songsOf(raw.array("songs").takeIf { it.isNotEmpty() } ?: album.array("songs"))
                val artistName = (album["artists"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonObject)?.text("name") }.joinToString(" / ")
                    .ifBlank { album.obj("artist").text("name") }
                YtMusicRepository.SongPage(
                    songs = songs,
                    continuation = null,
                    header = InnertubeParser.BrowseHeader(album.text("name"), artistName, image(album.text("picUrl"))),
                    description = album.text("description").ifBlank { null },
                )
            }
            browseId.startsWith(ARTIST_PREFIX) -> {
                val id = numericId(browseId) ?: error("无效歌手 ID")
                val raw = gateway.artist(id)
                YtMusicRepository.SongPage(
                    songs = songsOf(raw.array("songs")),
                    continuation = null,
                    header = InnertubeParser.BrowseHeader(
                        raw.text("name"),
                        "歌手",
                        image(raw.text("picUrl").ifBlank { raw.text("img1v1Url") }),
                    ),
                )
            }
            else -> {
                val id = numericId(browseId) ?: error("无效歌单 ID")
                val raw = gateway.playlistDetail(id)
                val playlist = raw.obj("playlist")
                val tracks = playlist.array("tracks").filterIsInstance<JsonObject>()
                val songs = if (tracks.isNotEmpty()) {
                    songsOf(tracks)
                } else {
                    val trackIds = playlist.array("trackIds").filterIsInstance<JsonObject>()
                        .mapNotNull { it.long("id").takeIf { value -> value > 0 } }
                    trackIds.chunked(500).flatMap { chunk ->
                        runCatching { songsOf(gateway.songDetail(chunk).array("songs")) }.getOrDefault(emptyList())
                    }
                }
                val uid = gateway.sessions.state.value.profile?.uid
                YtMusicRepository.SongPage(
                    songs = songs.map { it.copy(setVideoId = it.videoId) },
                    continuation = null,
                    library = LibraryState(id, saved = playlist.bool("subscribed") ?: false),
                    owned = uid != null && playlist.long("userId") == uid,
                    header = InnertubeParser.BrowseHeader(
                        playlist.text("name"),
                        playlist.obj("creator").text("nickname").ifBlank { "歌单" },
                        image(playlist.text("coverImgUrl")),
                    ),
                    description = playlist.text("description").ifBlank { null },
                )
            }
        }
    }

    suspend fun allSongs(browseId: String): List<Song> = browseSongs(browseId).songs

    suspend fun playlistOwned(browseId: String): Boolean? = runCatching {
        browseSongs(browseId).owned
    }.getOrNull()

    suspend fun playlistEntries(browseId: String): List<Song> =
        browseSongs(browseId).songs.map { it.copy(setVideoId = it.setVideoId ?: it.videoId) }

    suspend fun releaseLibraryState(browseId: String): LibraryState? = runCatching {
        browseSongs(browseId).library
    }.getOrNull()

    suspend fun setSaved(playlistId: String, saved: Boolean) {
        val id = numericId(playlistId) ?: error("无效歌单 ID")
        gateway.subscribePlaylist(id, saved)
    }

    /**
     * Tracks related to [videoId], used by the explicit radio button and by AutoPlay.
     *
     * Every source here is anchored to the seed; unseeded generic radio endpoints are
     * deliberately left out so an enabled endless queue keeps following the current song.
     */
    suspend fun radio(videoId: String): List<Song> {
        val seed = runCatching {
            val id = videoId.toLongOrNull()?.takeIf { it > 0 } ?: return@runCatching null
            songsOf(gateway.songDetail(listOf(id)).array("songs")).firstOrNull()
        }.getOrNull()
        val related = linkedMapOf<String, Song>()
        fun add(list: List<Song>) {
            list.forEach { item ->
                if (item.videoId != videoId && item.title.isNotBlank()) related.putIfAbsent(item.videoId, item)
            }
        }
        val loggedIn = gateway.sessions.state.value.let { it.loggedIn && !it.stale }
        // Only the logged-in "listen from this song" endpoint is anchored to the seed.
        // The anonymous /api/v1/radio/get (also privateRadio) ignores it completely and
        // returns an unrelated FM track, which used to land first in AutoPlay's queue.
        if (loggedIn) {
            runCatching { gateway.radio(videoId, count = 30) }.getOrNull()
                ?.let { add(NeteaseParsing.parseSongList(it)) }
        }
        if (related.size < 5) {
            runCatching { gateway.simiSong(videoId, 30) }.getOrNull()
                ?.let { add(NeteaseParsing.parseSongList(it)) }
        }
        if (related.size < 5 && seed != null && seed.title.isNotBlank()) {
            val query = listOf(seed.title, seed.artist).filter { it.isNotBlank() }.joinToString(" ")
            runCatching { searchSongs(query, 30) }.getOrDefault(emptyList()).let(::add)
        }
        if (related.size < 5) add(publicNewSongs(30))
        if (related.size < 5) add(runCatching { topChartSongs(30) }.getOrDefault(emptyList()))
        return (listOfNotNull(seed) + related.values).distinctBy { it.videoId }
    }

    suspend fun trackLinks(videoId: String): Song {
        val id = videoId.toLongOrNull() ?: error("无效歌曲 ID")
        return songsOf(gateway.songDetail(listOf(id)).array("songs")).firstOrNull()
            ?: error("网易云未找到歌曲 $videoId")
    }

    suspend fun artistPage(
        browseId: String,
        client: NeteaseGateway = NeteaseService.gateway(),
    ): ArtistPage {
        val id = numericId(browseId) ?: error("无效歌手 ID")
        val info = client.artist(id)
        val albumsRaw = runCatching { client.artistAlbums(id) }.getOrNull()
        val albums = (albumsRaw?.array("hotAlbums") ?: JsonArray(emptyList()))
            .filterIsInstance<JsonObject>().mapNotNull(::albumItem)
        val songs = songsOf(info.array("songs"))
        val desc = runCatching {
            client.artistDesc(id).array("introduction").filterIsInstance<JsonObject>()
                .joinToString("\n") { it.text("txt") }.ifBlank { info.text("briefDesc") }
        }.getOrDefault(info.text("briefDesc")).ifBlank { null }
        val name = info.text("name").ifBlank { null }
        val thumbnail = image(info.text("picUrl").ifBlank { info.text("img1v1Url") })
        val uid = loggedInUid(client)
        val subscribed = artistSubscribed(client, uid, id)
        if (uid != null) NeteaseArtistCache.rememberArtist(uid, id.toLong(), name.orEmpty(), thumbnail)
        return ArtistPage(
            songs = songs,
            moreSongsBrowseId = null,
            sections = if (albums.isEmpty()) emptyList() else listOf(HomeShelf("专辑", albums)),
            thumbnailUrl = thumbnail,
            name = name,
            description = desc,
            subscription = SubscriptionState(id, subscribed = subscribed),
        )
    }

    suspend fun setSubscribed(
        channelId: String,
        subscribed: Boolean,
        client: NeteaseGateway = NeteaseService.gateway(),
    ) {
        val id = numericId(channelId) ?: error("无效歌手 ID")
        val uid = loggedInUid(client)
            ?: throw NeteaseException("NetEase login required", kind = NeteaseException.Kind.AUTH_REQUIRED)
        client.setArtistSubscribed(id, subscribed)
        NeteaseArtistCache.setSubscribed(uid, id.toLong(), subscribed)
    }

    suspend fun findArtistPageId(name: String): String? {
        if (name.isBlank()) return null
        val results = searchBrowse(name, 100, BrowseType.ARTIST)
        return results.firstOrNull { it.item.title.equals(name, ignoreCase = true) || it.item.title.trim() == name.trim() }?.item?.browseId
    }

    suspend fun mixedForYou(): List<ShelfItem> = recommendedPlaylists(20)

    suspend fun mixedForYouKeyed(): List<KeyedMix> = mixedForYou().map { KeyedMix(it, it.title) }

    // ---- Writes ----------------------------------------------------------

    suspend fun songMenu(videoId: String): SongMenu {
        val liked = videoId.toLongOrNull()?.let { it in likedIds() } ?: false
        return SongMenu(
            likeStatus = if (liked) LikeStatus.LIKE else LikeStatus.INDIFFERENT,
            inLibrary = liked,
            addToLibraryToken = null,
            removeFromLibraryToken = null,
        )
    }

    suspend fun rate(videoId: String, status: LikeStatus) {
        val id = videoId.toLongOrNull() ?: return
        gateway.like(id, status == LikeStatus.LIKE)
    }

    suspend fun createPlaylist(title: String, privacy: PlaylistPrivacy, videoIds: List<String>): String {
        val neteasePrivacy = when (privacy) {
            PlaylistPrivacy.PUBLIC -> "0"
            PlaylistPrivacy.PRIVATE -> "10"
            PlaylistPrivacy.UNLISTED -> "11"
        }
        val raw = gateway.createPlaylist(title, neteasePrivacy)
        val id = raw.obj("playlist").long("id").takeIf { it > 0 }?.toString()
            ?: raw.text("id").takeIf { it.isNotBlank() && it.all(Char::isDigit) }
            ?: raw.obj("data").long("id").takeIf { it > 0 }?.toString()
            ?: error("网易云未返回新歌单 ID")
        if (videoIds.isNotEmpty()) gateway.playlistManipulate("add", id, videoIds)
        return id
    }

    suspend fun addToPlaylist(playlistId: String, videoIds: List<String>): Map<String, String> {
        val id = numericId(playlistId) ?: error("无效歌单 ID")
        gateway.playlistManipulate("add", id, videoIds)
        return videoIds.associateWith { it }
    }

    suspend fun removeFromPlaylist(playlistId: String, entries: List<Pair<String, String>>) {
        val id = numericId(playlistId) ?: error("无效歌单 ID")
        gateway.playlistManipulate("del", id, entries.map { it.second }.distinct())
    }

    suspend fun renamePlaylist(playlistId: String, title: String) {
        val id = numericId(playlistId) ?: error("无效歌单 ID")
        gateway.renamePlaylist(id, title)
    }

    suspend fun deletePlaylist(playlistId: String) {
        val id = numericId(playlistId) ?: error("无效歌单 ID")
        gateway.deletePlaylist(id)
    }

    /** NetEase's playlist API has no stable per-entry reorder endpoint; reported rather than faked. */
    suspend fun reorderPlaylist() {
        throw UnsupportedOperationException("网易云歌单暂不支持拖动排序")
    }
}
