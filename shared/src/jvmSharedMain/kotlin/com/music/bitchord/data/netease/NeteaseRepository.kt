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
import com.music.bitchord.data.model.WatchTarget
import com.music.bitchord.data.recommend.FeedbackSnapshot
import com.music.bitchord.data.recommend.RankCandidate
import com.music.bitchord.data.recommend.RecommendationEngine
import com.music.bitchord.data.recommend.ScoredCandidate
import com.music.bitchord.data.recommend.StationMode
import com.music.bitchord.data.recommend.TasteSets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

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
    internal const val ARTIST_RADIO_PREFIX = "ncmart-radio:"
    internal const val ARTIST_SHUFFLE_PREFIX = "ncmart-shuffle:"
    internal const val MIX_SUPERMIX = "ncm-mix:supermix"
    internal const val MIX_DISCOVER = "ncm-mix:discover"
    internal const val MIX_NEW_RELEASE = "ncm-mix:new-release"
    private const val YT_RADIO_PREFIX = "RDAMVM"
    private const val LIKED_BROWSE = "VLLM"
    private const val LIKED_PREFIX = "ncm-liked"
    private const val MOOD_PLAYLIST_CANDIDATES = 15
    private const val MOOD_SEARCH_ENOUGH_CANDIDATES = 6
    private const val MOOD_PLAYLISTS_TO_SCORE = 4
    private const val MOOD_PLAYLIST_MAX_TRACKS = 60
    private const val MOOD_DETAIL_TIMEOUT_MS = 2_500L
    private const val MOOD_QUEUE_LIMIT = 60
    private const val TASTE_RECENT_LIMIT = 100
    private const val TASTE_PROFILE_RECENT_LIMIT = 50
    private const val TASTE_SAMPLE_LIKED_LIMIT = 200
    private const val TASTE_TIMEOUT_MS = 2_500L
    private const val TASTE_CACHE_TTL_MS = 10L * 60L * 1000L
    private const val MOOD_QUEUE_CACHE_TTL_MS = 10L * 60L * 1000L
    private const val STYLE_LIST_CACHE_TTL_MS = 30L * 60L * 1000L
    private const val NEW_RELEASE_MAX_AGE_MS = 180L * 24L * 60L * 60L * 1000L
    private const val NEW_RELEASE_TARGET_ARTISTS = 5
    private const val NEW_RELEASE_TARGET_ALBUMS = 6
    private const val NEW_RELEASE_TIMEOUT_MS = 2_500L

    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        noteRateLimitFailure(failure)
        Result.failure(failure)
    }

    private val rateLimitSignalCounter = AtomicLong(0L)

    private fun noteRateLimitFailure(failure: Throwable) {
        if (isRateLimitFailure(failure)) rateLimitSignalCounter.incrementAndGet()
    }

    /** Monotonic count of 405/406/429 (or RATE_LIMITED kind) failures seen by this repository. */
    fun rateLimitSignalCount(): Long = rateLimitSignalCounter.get() + NeteaseRateLimitMonitor.count()

    /** True when [failure] or its cause chain is a NetEase rate-limit rejection. */
    fun isRateLimitFailure(failure: Throwable?): Boolean {
        var cur = failure
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is NeteaseException && (cur.kind == NeteaseException.Kind.RATE_LIMITED || cur.code in setOf(405, 406, 429))) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    /** Injected on-device feedback snapshot provider (set by app layer; null in tests/TV). */
    @Volatile
    var feedbackProvider: (() -> FeedbackSnapshot)? = null

    private fun currentFeedbackSnapshot(): FeedbackSnapshot =
        runCatching { feedbackProvider?.invoke() }.getOrNull() ?: FeedbackSnapshot()

    private val gateway: NeteaseGateway get() = NeteaseService.gateway()

    private class DailyIdsSnapshot(val revision: Long, val atMs: Long, val ids: Set<String>)
    private class CachedTasteSnapshot(
        val uid: Long,
        val revision: Long,
        val atMs: Long,
        val recent: List<Song>,
        val likedIds: List<Long>,
        val likedSampleSongs: List<Song>,
        val daily: List<Song>,
        val forYou: List<Song>,
    ) {
        val likedIdStrings: Set<String> = likedIds.mapTo(HashSet()) { it.toString() }
        val dailyAndForYou: List<Song> = (daily + forYou).distinctBy { it.videoId }
        val profile: NeteaseRecommendations.TasteProfile = NeteaseRecommendations.buildTasteProfile(
            liked = likedSampleSongs,
            recent = recent.take(TASTE_PROFILE_RECENT_LIMIT),
            daily = dailyAndForYou,
        )
    }
    private class CachedStyleList(val atMs: Long, val raw: JsonObject)
    private class CachedMoodQueue(
        val uid: Long?,
        val revision: Long,
        val atMs: Long,
        val shelves: List<HomeShelf>,
    )

    @Volatile private var recentDailyIds: DailyIdsSnapshot? = null
    private val cacheStateLock = Any()
    @Volatile private var lastCacheAccountKey: Pair<Long?, Long>? = null
    @Volatile private var tasteCache: CachedTasteSnapshot? = null
    private val tasteCacheMutex = Mutex()
    @Volatile private var styleListCache: CachedStyleList? = null
    private val styleListCacheMutex = Mutex()
    private val moodQueueCache = ConcurrentHashMap<String, CachedMoodQueue>()

    fun clearRecommendationCaches() {
        synchronized(cacheStateLock) {
            lastCacheAccountKey = null
            tasteCache = null
            styleListCache = null
            moodQueueCache.clear()
        }
    }

    internal fun sampleLikedIds(ids: List<Long>): List<Long> = ids.take(TASTE_SAMPLE_LIKED_LIMIT)

    private fun syncCacheAccount(uid: Long?, revision: Long) {
        val key = uid to revision
        if (lastCacheAccountKey == key) return
        synchronized(cacheStateLock) {
            if (lastCacheAccountKey != key) {
                tasteCache = null
                moodQueueCache.clear()
                lastCacheAccountKey = key
            }
        }
    }

    private suspend fun cachedStyleList(
        client: NeteaseGateway,
        nowMs: Long = System.currentTimeMillis(),
    ): JsonObject? {
        styleListCache?.takeIf { nowMs - it.atMs < STYLE_LIST_CACHE_TTL_MS }?.let { return it.raw }
        return styleListCacheMutex.withLock {
            styleListCache?.takeIf { nowMs - it.atMs < STYLE_LIST_CACHE_TTL_MS }?.let { return@withLock it.raw }
            val raw = runCatchingCancellable {
                withTimeoutOrNull(MOOD_DETAIL_TIMEOUT_MS) { client.styleList() }
            }.getOrNull() ?: return@withLock null
            if (NeteaseParsing.styleTagRefs(raw).isNotEmpty()) {
                styleListCache = CachedStyleList(nowMs, raw)
            }
            raw
        }
    }

    private suspend fun loadTasteSnapshot(
        client: NeteaseGateway,
        nowMs: Long = System.currentTimeMillis(),
    ): CachedTasteSnapshot? {
        client.sessions.ready.await()
        val state = client.sessions.state.value
        val uid = state.profile?.uid?.takeIf { state.loggedIn && !state.stale && it > 0 }
        val revision = state.revision
        syncCacheAccount(uid, revision)
        if (uid == null) return null

        tasteCache?.takeIf {
            it.uid == uid && it.revision == revision && nowMs - it.atMs < TASTE_CACHE_TTL_MS
        }?.let { return it }

        return tasteCacheMutex.withLock {
            val freshState = client.sessions.state.value
            val freshUid = freshState.profile?.uid?.takeIf { freshState.loggedIn && !freshState.stale && it > 0 }
            val freshRev = freshState.revision
            syncCacheAccount(freshUid, freshRev)
            if (freshUid == null) return@withLock null
            tasteCache?.takeIf {
                it.uid == freshUid && it.revision == freshRev && nowMs - it.atMs < TASTE_CACHE_TTL_MS
            }?.let { return@withLock it }

            val (snapshot, shouldCache) = coroutineScope {
                val recentJob = async<List<Song>?> {
                    runCatchingCancellable {
                        withTimeoutOrNull(TASTE_TIMEOUT_MS) { fetchRecentSongsOrNull(TASTE_RECENT_LIMIT, client) }
                    }.getOrNull()
                }
                val likedJob = async<Pair<List<Long>, List<Song>?>?> {
                    val ids = runCatchingCancellable {
                        withTimeoutOrNull(TASTE_TIMEOUT_MS) { fetchLikedIdsOrNull(client) }
                    }.getOrNull() ?: return@async null
                    val sampleIds = sampleLikedIds(ids)
                    val sample = if (sampleIds.isEmpty()) {
                        emptyList<Song>()
                    } else {
                        runCatchingCancellable {
                            withTimeoutOrNull(TASTE_TIMEOUT_MS) { fetchSongsByIdsOrNull(sampleIds, client) }
                        }.getOrNull() ?: return@async ids to null
                    }
                    ids to sample
                }
                val dailyJob = async<JsonObject?> {
                    runCatchingCancellable {
                        withTimeoutOrNull(TASTE_TIMEOUT_MS) { client.daily() }
                    }.getOrNull()
                }
                val recentOrNull = recentJob.await()
                val likedPair = likedJob.await()
                val dailyRaw = dailyJob.await()
                val recent = recentOrNull ?: emptyList<Song>()
                val likedIdList = likedPair?.first ?: emptyList<Long>()
                val likedSample = likedPair?.second ?: emptyList<Song>()
                val daily = dailyRaw?.let { songsOf(it.array("daily")) }.orEmpty()
                val forYou = dailyRaw?.let { songsOf(it.array("forYou")) }.orEmpty()
                val built = CachedTasteSnapshot(
                    uid = freshUid,
                    revision = freshRev,
                    atMs = nowMs,
                    recent = recent,
                    likedIds = likedIdList,
                    likedSampleSongs = likedSample,
                    daily = daily,
                    forYou = forYou,
                )
                val complete = recentOrNull != null &&
                    likedPair != null &&
                    likedPair.second != null &&
                    dailyRaw != null &&
                    (daily.isNotEmpty() || forYou.isNotEmpty())
                val nonEmpty = recent.isNotEmpty() || likedIdList.isNotEmpty() || daily.isNotEmpty() || forYou.isNotEmpty()
                built to (complete && nonEmpty)
            }
            if (shouldCache) {
                synchronized(cacheStateLock) {
                    if (lastCacheAccountKey == (freshUid to freshRev)) {
                        tasteCache = snapshot
                    }
                }
            }
            snapshot
        }
    }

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

    private suspend fun recommendedPlaylists(
        limit: Int = 20,
        client: NeteaseGateway = gateway,
    ): List<ShelfItem> {
        val out = linkedMapOf<String, ShelfItem>()
        fun add(raw: JsonObject?) {
            raw?.let { NeteaseParsing.parsePlaylistItems(it) }.orEmpty().forEach { item ->
                out.putIfAbsent(item.browseId ?: item.title, item)
            }
        }
        add(runCatching { client.recommendResource() }.getOrNull())
        if (out.size < 6) add(runCatching { client.personalizedPlaylists(limit) }.getOrNull())
        if (out.size < 6) add(runCatching { client.toplist() }.getOrNull())
        return out.values.take(limit)
    }

    private suspend fun publicNewSongs(limit: Int = 30, client: NeteaseGateway = gateway): List<Song> =
        runCatching { NeteaseParsing.parseSongList(client.personalizedNewSongs(limit)) }.getOrDefault(emptyList())

    private suspend fun topChartSongs(limit: Int = 30, client: NeteaseGateway = gateway): List<Song> {
        val top = runCatching { client.toplist() }.getOrNull() ?: return emptyList()
        val playlists = (top["list"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        for (playlist in playlists.take(4)) {
            val id = playlist.long("id").takeIf { it > 0 } ?: continue
            val detail = runCatching { client.playlistDetail(id.toString()) }.getOrNull() ?: continue
            val songs = playlistSongs(detail.obj("playlist"), client)
            if (songs.isNotEmpty()) return songs.take(limit)
        }
        return emptyList()
    }

    private suspend fun fetchSongsByIdsOrNull(ids: List<Long>, client: NeteaseGateway): List<Song>? {
        if (ids.isEmpty()) return emptyList<Song>()
        val out = mutableListOf<Song>()
        for (chunk in ids.chunked(500)) {
            currentCoroutineContext().ensureActive()
            val songs = runCatchingCancellable { songsOf(client.songDetail(chunk).array("songs")) }
                .getOrNull() ?: return null
            out += songs
        }
        return out
    }

    private suspend fun songsByIds(ids: List<Long>, client: NeteaseGateway = gateway): List<Song> {
        if (ids.isEmpty()) return emptyList<Song>()
        return ids.chunked(500).flatMap { chunk ->
            currentCoroutineContext().ensureActive()
            runCatchingCancellable { songsOf(client.songDetail(chunk).array("songs")) }.getOrDefault(emptyList<Song>())
        }
    }

    private suspend fun playlistSongs(
        playlist: JsonObject,
        client: NeteaseGateway = gateway,
        maxTracks: Int? = null,
    ): List<Song> {
        val tracks = playlist.array("tracks").filterIsInstance<JsonObject>()
        if (tracks.isNotEmpty()) {
            val limited = if (maxTracks != null) tracks.take(maxTracks.coerceAtLeast(0)) else tracks
            return songsOf(limited)
        }
        val rawIds = playlist.array("trackIds").filterIsInstance<JsonObject>()
            .mapNotNull { it.long("id").takeIf { value -> value > 0 } }
        val ids = if (maxTracks != null) rawIds.take(maxTracks.coerceAtLeast(0)) else rawIds
        return songsByIds(ids, client)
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
        return NeteaseRecommendations.rankQuickPicks(
            candidates = candidates,
            feedback = currentFeedbackSnapshot(),
            nowMs = System.currentTimeMillis(),
            limit = 30,
        )
    }

    suspend fun moodAndGenres(): List<MoodGenreSection> {
        val sections = mutableListOf<MoodGenreSection>()
        cachedStyleList(gateway)?.let { raw ->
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
        client: NeteaseGateway = NeteaseService.gateway(),
    ): List<HomeShelf> {
        if (browseId.startsWith(NeteaseParsing.CHART_PREFIX)) {
            val id = browseId.removePrefix(NeteaseParsing.CHART_PREFIX)
            val raw = runCatching { client.playlistDetail(id) }.getOrNull() ?: return emptyList()
            val playlist = raw.obj("playlist")
            val songs = playlistSongs(playlist, client)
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
            val raw = runCatching { client.styleSongs(tagId, size = 50) }.getOrNull() ?: return emptyList()
            val detail = runCatching { client.styleDetail(tagId) }.getOrNull()?.obj("data")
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
        // NetEase tag/playlist recipe anchored to the listener's taste profile.
        val query = if (browseId == TopPickMood.CATEGORY_BROWSE_ID || mood != null) {
            NeteaseMoodCatalog.queryForMood(mood) ?: NeteaseMoodCatalog.queryForParams(params)
        } else {
            NeteaseMoodCatalog.queryForParams(params)
        } ?: return emptyList()
        return moodShelves(query, client)
    }

    internal suspend fun moodShelves(
        query: NeteaseMoodQuery,
        client: NeteaseGateway = NeteaseService.gateway(),
        nowMs: Long = System.currentTimeMillis(),
        forceRefresh: Boolean = false,
    ): List<HomeShelf> = coroutineScope {
        client.sessions.ready.await()
        val state = client.sessions.state.value
        val uid = state.profile?.uid?.takeIf { state.loggedIn && !state.stale && it > 0 }
        val revision = state.revision
        syncCacheAccount(uid, revision)
        val cacheKey = "${uid ?: "anon"}:${query.mood}"
        if (!forceRefresh) {
            moodQueueCache[cacheKey]?.takeIf {
                it.uid == uid && it.revision == revision && nowMs - it.atMs < MOOD_QUEUE_CACHE_TTL_MS
            }?.let { return@coroutineScope it.shelves }
        }

        val styleJob = async {
            val styleRaw = cachedStyleList(client, nowMs)
            val matchedTag = styleRaw?.let { NeteaseParsing.matchStyleTags(it, query.tagNames, limit = 1) }
                ?.firstOrNull()
                ?: return@async emptyList<String>() to emptyList<Song>()
            currentCoroutineContext().ensureActive()
            val raw = runCatchingCancellable {
                withTimeoutOrNull(MOOD_DETAIL_TIMEOUT_MS) { client.styleSongs(matchedTag.id, size = 50) }
            }.getOrNull() ?: return@async emptyList<String>() to emptyList<Song>()
            val list = NeteaseParsing.parseSongList(raw).distinctBy { it.videoId }
            if (list.isEmpty()) emptyList<String>() to emptyList<Song>()
            else listOf(matchedTag.name) to list
        }
        // Strictly search playlists (type = 1000); never search track titles by mood word (type = 1).
        val playlistsJob = async {
            val pool = linkedMapOf<String, ShelfItem>()
            for (term in query.searchTerms.take(2)) {
                currentCoroutineContext().ensureActive()
                val raw = runCatchingCancellable {
                    withTimeoutOrNull(MOOD_DETAIL_TIMEOUT_MS) { client.search(term, 1000, 12) }
                }.getOrNull() ?: continue
                NeteaseParsing.parsePlaylistItems(raw.obj("result")).forEach { item ->
                    item.browseId?.let { id -> pool.putIfAbsent(id, item) }
                }
                if (pool.size >= MOOD_SEARCH_ENOUGH_CANDIDATES) break
            }
            pool.values.take(MOOD_PLAYLIST_CANDIDATES)
        }
        val tasteJob = async {
            if (uid != null) loadTasteSnapshot(client, nowMs) else null
        }

        val (matchedTagNames, styleSongs) = styleJob.await()
        val candidates = playlistsJob.await()
        val taste = tasteJob.await()
        val recent = taste?.recent.orEmpty()
        val liked = taste?.likedSampleSongs.orEmpty()
        val daily = taste?.dailyAndForYou.orEmpty()
        val profile = taste?.profile ?: NeteaseRecommendations.TasteProfile()

        // Pre-order candidates lightly by mood-term title hit (stable), then fetch details for top candidates.
        val toInspect = candidates
            .mapIndexed { index, item ->
                val hit = query.tagNames.count { tag -> tag.isNotBlank() && item.title.contains(tag, ignoreCase = true) }
                Triple(item, hit, index)
            }
            .sortedWith(compareByDescending<Triple<ShelfItem, Int, Int>> { it.second }.thenBy { it.third })
            .map { it.first }
            .take(MOOD_PLAYLISTS_TO_SCORE)

        val fetchedPlaylists = toInspect.map { item ->
            async {
                val id = item.browseId?.let(::numericId) ?: return@async null
                runCatchingCancellable {
                    withTimeoutOrNull(MOOD_DETAIL_TIMEOUT_MS) {
                        val raw = client.playlistDetail(id)
                        val playlist = raw.obj("playlist")
                        val tags = playlist.array("tags").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        val songs = playlistSongs(playlist, client, maxTracks = MOOD_PLAYLIST_MAX_TRACKS)
                        if (songs.isEmpty()) null else NeteaseRecommendations.MoodPlaylistCandidate(item, tags, songs)
                    }
                }.getOrNull()
            }
        }.awaitAll().filterNotNull()

        val moodFeedback = currentFeedbackSnapshot()
        val rankedPlaylists = NeteaseRecommendations.rankMoodPlaylists(
            candidates = fetchedPlaylists,
            profile = profile,
            moodTagNames = query.tagNames,
            feedback = moodFeedback,
            nowMs = nowMs,
        )
        val personalSongs = (liked + daily).distinctBy { it.videoId }
        val assembled = NeteaseRecommendations.assembleMoodQueue(
            rankedPlaylists = rankedPlaylists,
            styleSongs = styleSongs,
            personalSongs = personalSongs,
            profile = profile,
            maxPerArtist = 2,
            limit = MOOD_QUEUE_LIMIT,
            feedback = moodFeedback,
            nowMs = nowMs,
        )
        if (assembled.isEmpty()) return@coroutineScope emptyList<HomeShelf>()

        val topTitle = rankedPlaylists.firstOrNull()?.item?.title?.takeIf { !profile.isEmpty && it.isNotBlank() }
        val shelfTitle = topTitle ?: matchedTagNames.firstOrNull() ?: query.label
        val shelfSubtitle = if (shelfTitle == query.label) {
            matchedTagNames.firstOrNull().orEmpty()
        } else {
            query.label
        }
        val result = listOf(
            HomeShelf(
                title = shelfTitle,
                subtitle = shelfSubtitle,
                items = assembled.map { it.toShelfItem(query.label) },
                layout = ShelfLayout.LIST,
            ),
        )
        moodQueueCache[cacheKey] = CachedMoodQueue(uid = uid, revision = revision, atMs = nowMs, shelves = result)
        result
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

    private suspend fun fetchLikedIdsOrNull(client: NeteaseGateway): List<Long>? {
        client.sessions.ready.await()
        val expected = client.sessions.state.value
        if (!expected.loggedIn || expected.stale) return null
        val uid = expected.profile?.uid?.toString() ?: return null
        val raw = runCatchingCancellable { client.likelist(uid) }.getOrNull() ?: return null
        val array = (raw["ids"] ?: raw["data"]) as? JsonArray ?: return null
        return array.mapNotNull { (it as? JsonPrimitive)?.longOrNull ?: (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull() }
    }

    suspend fun likedIds(client: NeteaseGateway = NeteaseService.gateway()): List<Long> =
        fetchLikedIdsOrNull(client) ?: emptyList<Long>()

    /**
     * Liked song ids already in memory from the current account's cached taste
     * snapshot. Never touches network or disk — used for instant Discovery cache filtering.
     */
    fun cachedKnownLikedIds(): Set<String> = runCatching {
        val cached = tasteCache ?: return@runCatching emptySet()
        val state = NeteaseService.gateway().sessions.state.value
        val uid = state.profile?.uid?.takeIf { state.loggedIn && !state.stale } ?: return@runCatching emptySet()
        if (cached.uid == uid && cached.revision == state.revision) cached.likedIdStrings else emptySet()
    }.getOrDefault(emptySet())

    suspend fun likedSongs(client: NeteaseGateway = NeteaseService.gateway()): List<Song> =
        songsByIds(likedIds(client), client)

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

    private suspend fun fetchRecentSongsOrNull(limit: Int, client: NeteaseGateway): List<Song>? {
        val raw = runCatchingCancellable { client.recent(limit) }.getOrNull() ?: return null
        return songsOf(raw.array("songs"))
    }

    suspend fun recentSongs(limit: Int = 50, client: NeteaseGateway = gateway): List<Song> =
        fetchRecentSongsOrNull(limit, client) ?: emptyList<Song>()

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

    suspend fun browseSongs(
        browseId: String,
        client: NeteaseGateway = NeteaseService.gateway(),
    ): YtMusicRepository.SongPage = withContext(Dispatchers.IO) {
        when {
            browseId == MIX_SUPERMIX -> {
                val songs = personalMix(client)
                YtMusicRepository.SongPage(
                    songs = songs,
                    continuation = null,
                    owned = false,
                    header = InnertubeParser.BrowseHeader(
                        "Personal Station",
                        "每日推荐 · 私人 FM · 喜欢与常听",
                        songs.firstOrNull()?.thumbnailUrl,
                    ),
                )
            }
            browseId == MIX_DISCOVER -> {
                val songs = discoveryMix(client)
                YtMusicRepository.SongPage(
                    songs = songs,
                    continuation = null,
                    owned = false,
                    header = InnertubeParser.BrowseHeader(
                        "Discovery Station",
                        "基于你的口味探索未听过的新歌",
                        songs.firstOrNull()?.thumbnailUrl,
                    ),
                )
            }
            browseId == MIX_NEW_RELEASE -> {
                val songs = newReleaseMix(client)
                YtMusicRepository.SongPage(
                    songs = songs,
                    continuation = null,
                    owned = false,
                    header = InnertubeParser.BrowseHeader(
                        "New Release Mix",
                        "你常听与关注歌手的新歌",
                        songs.firstOrNull()?.thumbnailUrl,
                    ),
                )
            }
            isPlaylistLiked(browseId) -> {
                val songs = likedSongs(client)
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
                val raw = client.album(id)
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
                val raw = client.artist(id)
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
                val raw = client.playlistDetail(id)
                val playlist = raw.obj("playlist")
                val songs = playlistSongs(playlist, client)
                val uid = client.sessions.state.value.profile?.uid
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

    suspend fun allSongs(browseId: String, client: NeteaseGateway = NeteaseService.gateway()): List<Song> =
        browseSongs(browseId, client).songs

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
    suspend fun radio(videoId: String, client: NeteaseGateway = gateway): List<Song> {
        val seed = runCatching {
            val id = videoId.toLongOrNull()?.takeIf { it > 0 } ?: return@runCatching null
            songsOf(client.songDetail(listOf(id)).array("songs")).firstOrNull()
        }.getOrNull()
        val related = linkedMapOf<String, Song>()
        fun add(list: List<Song>) {
            list.forEach { item ->
                if (item.videoId != videoId && item.title.isNotBlank()) related.putIfAbsent(item.videoId, item)
            }
        }
        val loggedIn = client.sessions.state.value.let { it.loggedIn && !it.stale }
        // Only the logged-in "listen from this song" endpoint is anchored to the seed.
        // The anonymous /api/v1/radio/get (also privateRadio) ignores it completely and
        // returns an unrelated FM track, which used to land first in AutoPlay's queue.
        if (loggedIn) {
            runCatching { client.radio(videoId, count = 30) }.getOrNull()
                ?.let { add(NeteaseParsing.parseSongList(it)) }
        }
        if (related.size < 5) {
            runCatching { client.simiSong(videoId, 30) }.getOrNull()
                ?.let { add(NeteaseParsing.parseSongList(it)) }
        }
        if (related.size < 5 && seed != null && seed.title.isNotBlank()) {
            val query = listOf(seed.title, seed.artist).filter { it.isNotBlank() }.joinToString(" ")
            runCatching { songsOf(client.search(query, 1, 30).obj("result").array("songs")) }.getOrDefault(emptyList()).let(::add)
        }
        if (related.size < 5) add(publicNewSongs(30, client))
        if (related.size < 5) add(runCatching { topChartSongs(30, client) }.getOrDefault(emptyList()))
        return (listOfNotNull(seed) + related.values).distinctBy { it.videoId }
    }

    /**
     * Resolves a [WatchTarget] into a playable NetEase queue:
     * - `RDAMVM<id>` (or blank playlist with `videoId`) → seed-anchored song radio
     * - `ncmart-shuffle:<id>` → artist catalogue shuffled
     * - `ncmart-radio:<id>` → artist top tracks blended with similar songs/artists
     * - `ncm-mix:*` → personalized Supermix / Discovery / New Release mixes
     * - everything else → regular playlist / album / artist browse queue
     */
    suspend fun watchQueue(
        target: WatchTarget,
        client: NeteaseGateway = NeteaseService.gateway(),
    ): List<Song> {
        val pid = target.playlistId
        return when {
            pid.startsWith(YT_RADIO_PREFIX) -> {
                val songId = target.videoId?.takeIf(String::isNotBlank)
                    ?: pid.removePrefix(YT_RADIO_PREFIX)
                radio(songId, client)
            }
            pid.startsWith(ARTIST_SHUFFLE_PREFIX) -> {
                val artistId = numericId(pid.removePrefix(ARTIST_SHUFFLE_PREFIX)) ?: error("无效歌手 ID")
                artistShuffle(artistId, client)
            }
            pid.startsWith(ARTIST_RADIO_PREFIX) -> {
                val artistId = numericId(pid.removePrefix(ARTIST_RADIO_PREFIX)) ?: error("无效歌手 ID")
                artistRadio(artistId, client)
            }
            pid == MIX_SUPERMIX -> personalMix(client)
            pid == MIX_DISCOVER -> discoveryMix(client)
            pid == MIX_NEW_RELEASE -> newReleaseMix(client)
            pid.isBlank() && !target.videoId.isNullOrBlank() -> radio(target.videoId!!, client)
            else -> allSongs(pid, client)
        }
    }

    private suspend fun artistShuffle(artistId: String, client: NeteaseGateway): List<Song> =
        songsOf(client.artist(artistId).array("songs"))
            .distinctBy { it.videoId }
            .shuffled()

    private suspend fun artistRadio(artistId: String, client: NeteaseGateway): List<Song> = coroutineScope {
        val ownSongs = runCatching { songsOf(client.artist(artistId).array("songs")) }
            .getOrDefault(emptyList())
            .distinctBy { it.videoId }
        val seedSongs = ownSongs.take(10).shuffled().take(3)
        val simiSongsJob = seedSongs.map { seed ->
            async {
                runCatching { NeteaseParsing.parseSongList(client.simiSong(seed.videoId, 15)) }
                    .getOrDefault(emptyList())
            }
        }
        val similarArtistsJob = async {
            runCatching { NeteaseParsing.parseArtistItems(client.simiArtist(artistId)) }
                .getOrDefault(emptyList())
                .filter { it.browseId != ARTIST_PREFIX + artistId }
                .take(3)
        }
        val simiArtistSongs = similarArtistsJob.await().map { artist ->
            async {
                val id = artist.browseId?.let(::numericId) ?: return@async emptyList<Song>()
                runCatching { songsOf(client.artist(id, limit = 10).array("songs")).take(5) }
                    .getOrDefault(emptyList())
            }
        }.awaitAll().flatten()
        val simiSongs = simiSongsJob.awaitAll().flatten()
        val ownSample = ownSongs.shuffled().take(15)
        val blended = (ownSample + simiSongs + simiArtistSongs).distinctBy { it.videoId }
        val lead = ownSample.firstOrNull()
        val rest = NeteaseRecommendations.capPerArtist(
            songs = blended.filter { it.videoId != lead?.videoId }.shuffled(),
            maxPerArtist = 3,
            limit = 59,
        )
        listOfNotNull(lead) + rest
    }

    internal suspend fun personalMix(
        client: NeteaseGateway = NeteaseService.gateway(),
        nowMs: Long = System.currentTimeMillis(),
    ): List<Song> = personalMixScored(client, nowMs).map { it.song }

    private suspend fun personalMixScored(
        client: NeteaseGateway,
        nowMs: Long,
        random: Random = Random.Default,
    ): List<ScoredCandidate> = coroutineScope {
        val taste = loadTasteSnapshot(client, nowMs)
        val daily: List<Song>
        val forYou: List<Song>
        val liked: List<Song>
        val recent: List<Song>
        if (taste != null) {
            daily = taste.daily
            forYou = taste.forYou
            liked = taste.likedSampleSongs
            recent = taste.recent.take(TASTE_PROFILE_RECENT_LIMIT)
        } else {
            val dailyRaw = runCatchingCancellable {
                withTimeoutOrNull(MOOD_DETAIL_TIMEOUT_MS) { client.daily() }
            }.getOrNull()
            daily = dailyRaw?.let { songsOf(it.array("daily")) }.orEmpty()
            forYou = dailyRaw?.let { songsOf(it.array("forYou")) }.orEmpty()
            liked = emptyList<Song>()
            recent = emptyList<Song>()
        }

        // Seed-similarity expansion feeds the FOR_YOU_AND_SIMI bucket beyond raw FM.
        val simiSeeds = (forYou.take(2).ifEmpty { recent.take(2) } + liked.take(1)).distinctBy { it.videoId }.take(2)
        val simiPairs = simiSeeds.map { seed ->
            async {
                val songs = runCatchingCancellable {
                    withTimeoutOrNull(MOOD_DETAIL_TIMEOUT_MS) {
                        NeteaseParsing.parseSongList(client.simiSong(seed.videoId, 12))
                    }
                }.getOrNull().orEmpty()
                seed.videoId to songs
            }
        }.awaitAll()
        val simiAndRadio = ArrayList<Song>()
        val simiSourcesById = HashMap<String, MutableSet<String>>()
        for ((seedId, songs) in simiPairs) {
            for (s in songs) {
                simiAndRadio += s
                simiSourcesById.getOrPut(s.videoId) { HashSet() }.add("simi:$seedId")
            }
        }

        val feedback = currentFeedbackSnapshot()
        val explorePool = (forYou.drop(8) + simiAndRadio.drop(15)).distinctBy { it.videoId }
        val scored = NeteaseRecommendations.assemblePersonalMixScored(
            daily = daily,
            forYou = forYou,
            liked = liked,
            recent = recent,
            simiAndRadio = simiAndRadio.distinctBy { it.videoId },
            exploreSongs = explorePool,
            feedback = feedback,
            nowMs = nowMs,
            random = random,
            simiSourcesById = simiSourcesById,
        )
        if (scored.isNotEmpty()) return@coroutineScope scored
        val fallback = publicNewSongs(30, client).ifEmpty { topChartSongs(30, client) }
        fallback.map {
            ScoredCandidate(song = it, score = 0.5, sources = setOf("chart"), reasonTag = "fallback")
        }
    }

    internal suspend fun discoveryMix(
        client: NeteaseGateway = NeteaseService.gateway(),
        nowMs: Long = System.currentTimeMillis(),
    ): List<Song> = discoveryMixScored(client, nowMs).map { it.song }

    private suspend fun discoveryMixScored(
        client: NeteaseGateway,
        nowMs: Long,
        random: Random = Random.Default,
    ): List<ScoredCandidate> = coroutineScope {
        val taste = loadTasteSnapshot(client, nowMs)
        val loggedIn = taste != null
        val recent: List<Song>
        val likedIdStrings: Set<String>
        val likedSample: List<Song>
        val daily: List<Song>
        val forYou: List<Song>
        if (taste != null) {
            recent = taste.recent
            likedIdStrings = taste.likedIdStrings
            likedSample = taste.likedSampleSongs
            daily = taste.daily
            forYou = taste.forYou
        } else {
            val dailyRaw = runCatchingCancellable {
                withTimeoutOrNull(MOOD_DETAIL_TIMEOUT_MS) { client.daily() }
            }.getOrNull()
            recent = emptyList<Song>()
            likedIdStrings = emptySet<String>()
            likedSample = emptyList<Song>()
            daily = dailyRaw?.let { songsOf(it.array("daily")) }.orEmpty()
            forYou = dailyRaw?.let { songsOf(it.array("forYou")) }.orEmpty()
        }

        val feedback = currentFeedbackSnapshot()
        val tasteSets = taste?.profile?.toTasteSets() ?: TasteSets()
        val excluded = recent.mapTo(HashSet()) { it.videoId } + likedIdStrings
        val seeds = RecommendationEngine.selectDiscoverySeeds(
            liked = likedSample,
            recent = recent.take(50),
            snapshot = feedback,
            nowMs = nowMs,
            count = 4,
            poolSize = 12,
            taste = tasteSets,
            random = random,
        )

        val sourceTags = ConcurrentHashMap<String, MutableSet<String>>()
        val seedHitsBySong = ConcurrentHashMap<String, MutableSet<String>>()
        val expanded = seeds.map { seed ->
            async {
                val simi = runCatchingCancellable {
                    withTimeoutOrNull(MOOD_DETAIL_TIMEOUT_MS) {
                        NeteaseParsing.parseSongList(client.simiSong(seed.videoId, 20))
                    }
                }.getOrNull().orEmpty()
                val seedRadio = if (loggedIn) {
                    runCatchingCancellable {
                        withTimeoutOrNull(MOOD_DETAIL_TIMEOUT_MS) {
                            NeteaseParsing.parseSongList(client.radio(seed.videoId, count = 20))
                        }
                    }.getOrNull().orEmpty()
                } else {
                    emptyList<Song>()
                }
                for (s in simi) {
                    sourceTags.getOrPut(s.videoId) { ConcurrentHashMap.newKeySet() }.add("simi:${seed.videoId}")
                    seedHitsBySong.getOrPut(s.videoId) { ConcurrentHashMap.newKeySet() }.add(seed.videoId)
                }
                for (s in seedRadio) {
                    sourceTags.getOrPut(s.videoId) { ConcurrentHashMap.newKeySet() }.add("radio:${seed.videoId}")
                    seedHitsBySong.getOrPut(s.videoId) { ConcurrentHashMap.newKeySet() }.add(seed.videoId)
                }
                simi + seedRadio
            }
        }.awaitAll().flatten()

        for (song in forYou) sourceTags.getOrPut(song.videoId) { ConcurrentHashMap.newKeySet() }.add("forYou")
        for (song in daily) sourceTags.getOrPut(song.videoId) { ConcurrentHashMap.newKeySet() }.add("daily")

        val candidates = expanded + forYou + daily
        val filtered = NeteaseRecommendations.assembleDiscoveryScored(
            candidates = candidates,
            excludedIds = excluded,
            feedback = feedback,
            nowMs = nowMs,
            random = random,
            sourceTagsById = sourceTags,
            seedHitsById = seedHitsBySong.mapValues { it.value.size },
            seedsById = seedHitsBySong.mapValues { entry -> entry.value.map { "seed:$it" }.toSet() },
        )
        if (filtered.isNotEmpty()) return@coroutineScope filtered
        // Last-resort fallback never relaxes excludedIds (Spec §3.4 strict contract).
        val fallbackSongs = (publicNewSongs(40, client) + topChartSongs(40, client))
        NeteaseRecommendations.assembleDiscoveryScored(
            candidates = fallbackSongs,
            excludedIds = excluded,
            feedback = feedback,
            nowMs = nowMs,
            random = random,
            sourceTagsById = fallbackSongs.associate { it.videoId to setOf("newRelease", "chart") },
        )
    }

    /** Output of a fresh on-device station generation, used by RecommendationPrefetcher. */
    data class GeneratedStation(
        val songs: List<Song>,
        val reasons: Map<String, String> = emptyMap(),
    )

    /**
     * Generates one of the pre-generation station slots by key (Spec §4.1):
     * `personal`, `discovery`, `new_release`, `quick_picks`, `mood:<NAME>`.
     * Always computes fresh queues from source APIs (bypassing mood shelf's 10-min
     * in-memory cache) so callers own caching and TTL policy.
     */
    suspend fun generateStation(
        stationKey: String,
        client: NeteaseGateway = NeteaseService.gateway(),
        random: Random = Random.Default,
    ): GeneratedStation {
        val nowMs = System.currentTimeMillis()
        return when {
            stationKey == "personal" -> {
                val scored = personalMixScored(client, nowMs, random)
                GeneratedStation(scored.map { it.song }, scored.associate { it.song.videoId to it.reasonTag })
            }
            stationKey == "discovery" -> {
                val scored = discoveryMixScored(client, nowMs, random)
                GeneratedStation(scored.map { it.song }, scored.associate { it.song.videoId to it.reasonTag })
            }
            stationKey == "new_release" -> {
                val songs = newReleaseMix(client, nowMs, random)
                GeneratedStation(songs, songs.associate { it.videoId to "new_release" })
            }
            stationKey == "quick_picks" -> {
                val songs = quickPicks(emptySet())
                GeneratedStation(songs, songs.associate { it.videoId to "quick_picks" })
            }
            stationKey.startsWith("mood:") -> {
                val moodName = stationKey.removePrefix("mood:")
                val mood = TopPickMood.entries.firstOrNull { it.name == moodName }
                    ?: return GeneratedStation(emptyList())
                val query = NeteaseMoodCatalog.queryForMood(mood.name)
                    ?: return GeneratedStation(emptyList())
                val shelves = moodShelves(query, client, nowMs, forceRefresh = true)
                val songs = shelves.flatMap { shelf ->
                    shelf.items.mapNotNull { item ->
                        val id = item.videoId ?: return@mapNotNull null
                        Song(
                            videoId = id,
                            title = item.title,
                            artist = item.subtitle,
                            thumbnailUrl = item.thumbnailUrl,
                            durationText = item.durationText,
                        )
                    }
                }.distinctBy { it.videoId }
                GeneratedStation(songs, songs.associate { it.videoId to "mood_${mood.name.lowercase()}" })
            }
            else -> GeneratedStation(emptyList())
        }
    }

    internal suspend fun newReleaseMix(
        client: NeteaseGateway = NeteaseService.gateway(),
        nowMs: Long = System.currentTimeMillis(),
        random: Random = Random.Default,
    ): List<Song> = coroutineScope {
        val taste = loadTasteSnapshot(client, nowMs)
        val uid = taste?.uid
        val recent = taste?.recent?.take(TASTE_PROFILE_RECENT_LIMIT).orEmpty()
        val liked = taste?.likedSampleSongs.orEmpty()
        val dailyJob = async {
            if (taste != null) {
                taste.daily
            } else {
                runCatchingCancellable {
                    withTimeoutOrNull(NEW_RELEASE_TIMEOUT_MS) { client.daily() }
                }.getOrNull()?.let { songsOf(it.array("daily")) }.orEmpty()
            }
        }
        val publicNewJob = async {
            runCatchingCancellable {
                withTimeoutOrNull(NEW_RELEASE_TIMEOUT_MS) { publicNewSongs(30, client) }
            }.getOrNull().orEmpty()
        }
        val followedIdsJob = async {
            if (uid != null) {
                val cached = NeteaseArtistCache.items(uid).map { it.id.toString() }
                if (cached.isNotEmpty()) cached
                else runCatchingCancellable {
                    withTimeoutOrNull(NEW_RELEASE_TIMEOUT_MS) {
                        NeteaseParsing.parseArtistSublist(client.artistSublist(limit = 50, offset = 0))
                            .items.map { it.id.toString() }
                    }
                }.getOrNull().orEmpty()
            } else {
                emptyList<String>()
            }
        }

        val followedIds = followedIdsJob.await()
        val recentArtistIds = recent
            .mapNotNull { it.artistId?.let(::numericId) }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .map { it.key }
        val targetArtistIds = (recentArtistIds + followedIds).distinct().take(NEW_RELEASE_TARGET_ARTISTS)

        val releaseCutoffMs = nowMs - NEW_RELEASE_MAX_AGE_MS
        val newestAlbums = targetArtistIds.map { artistId ->
            async {
                val raw = runCatchingCancellable {
                    withTimeoutOrNull(NEW_RELEASE_TIMEOUT_MS) { client.artistAlbums(artistId, limit = 5) }
                }.getOrNull() ?: return@async emptyList<String>()
                raw.array("hotAlbums")
                    .filterIsInstance<JsonObject>()
                    .filter { it.long("publishTime") >= releaseCutoffMs }
                    .sortedByDescending { it.long("publishTime") }
                    .take(2)
                    .mapNotNull { it.long("id").takeIf { id -> id > 0 }?.toString() }
            }
        }.awaitAll().flatten().distinct().take(NEW_RELEASE_TARGET_ALBUMS)

        val artistNewTracks = newestAlbums.map { albumId ->
            async {
                val raw = runCatchingCancellable {
                    withTimeoutOrNull(NEW_RELEASE_TIMEOUT_MS) { client.album(albumId) }
                }.getOrNull() ?: return@async emptyList<Song>()
                val songs = songsOf(raw.array("songs").takeIf { it.isNotEmpty() } ?: raw.obj("album").array("songs"))
                songs.take(3)
            }
        }.awaitAll().flatten()

        val daily = dailyJob.await()
        val publicNew = publicNewJob.await()
        val preferredArtistKeys = buildSet {
            recent.forEach { addAll(NeteaseRecommendations.artistKeys(it)) }
            liked.forEach { addAll(NeteaseRecommendations.artistKeys(it)) }
            followedIds.forEach { add(ARTIST_PREFIX + it) }
        }
        NeteaseRecommendations.assembleNewReleaseQueue(
            artistNewTracks = artistNewTracks,
            fallbackNewTracks = (daily + publicNew).distinctBy { it.videoId },
            preferredArtistKeys = preferredArtistKeys,
            feedback = currentFeedbackSnapshot(),
            nowMs = nowMs,
            random = random,
        )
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
            .filterIsInstance<JsonObject>()
            .sortedByDescending { it.long("publishTime") }
            .mapNotNull(::albumItem)
        val similarRaw = runCatching { client.simiArtist(id) }.getOrNull()
        val similarArtists = similarRaw?.let { NeteaseParsing.parseArtistItems(it) }
            .orEmpty()
            .filter { it.browseId != ARTIST_PREFIX + id }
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
        val sections = buildList {
            if (albums.isNotEmpty()) add(HomeShelf("专辑", albums))
            if (similarArtists.isNotEmpty()) add(HomeShelf("相似歌手", similarArtists))
        }
        return ArtistPage(
            songs = songs,
            moreSongsBrowseId = null,
            sections = sections,
            thumbnailUrl = thumbnail,
            name = name,
            description = desc,
            subscription = SubscriptionState(id, subscribed = subscribed),
            radio = WatchTarget(playlistId = ARTIST_RADIO_PREFIX + id),
            shuffle = WatchTarget(playlistId = ARTIST_SHUFFLE_PREFIX + id),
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

    suspend fun mixedForYou(client: NeteaseGateway = NeteaseService.gateway()): List<ShelfItem> {
        val covers = runCatching { recommendedPlaylists(3, client) }.getOrDefault(emptyList())
            .map { it.thumbnailUrl }
        return listOf(
            ShelfItem(
                title = "Personal Station",
                subtitle = "每日推荐 · 私人 FM · 喜欢与常听",
                thumbnailUrl = covers.getOrNull(0),
                videoId = null,
                browseId = MIX_SUPERMIX,
            ),
            ShelfItem(
                title = "Discovery Station",
                subtitle = "基于你的口味探索未听过的新歌",
                thumbnailUrl = covers.getOrNull(1),
                videoId = null,
                browseId = MIX_DISCOVER,
            ),
            ShelfItem(
                title = "New Release Mix",
                subtitle = "你常听与关注歌手的新歌",
                thumbnailUrl = covers.getOrNull(2),
                videoId = null,
                browseId = MIX_NEW_RELEASE,
            ),
        )
    }

    suspend fun mixedForYouKeyed(client: NeteaseGateway = NeteaseService.gateway()): List<KeyedMix> =
        mixedForYou(client).map { item ->
            val key = when (item.browseId) {
                MIX_SUPERMIX -> "My Supermix"
                MIX_DISCOVER -> "Discover Mix"
                MIX_NEW_RELEASE -> "New Release Mix"
                else -> item.title
            }
            KeyedMix(item, key)
        }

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
