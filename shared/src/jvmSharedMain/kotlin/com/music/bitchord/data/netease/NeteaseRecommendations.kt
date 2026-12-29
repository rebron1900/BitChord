package com.music.bitchord.data.netease

import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.recommend.FeedbackSnapshot
import com.music.bitchord.data.recommend.PersonalBucket
import com.music.bitchord.data.recommend.RankCandidate
import com.music.bitchord.data.recommend.RecommendationEngine
import com.music.bitchord.data.recommend.ScoredCandidate
import com.music.bitchord.data.recommend.StationMode
import com.music.bitchord.data.recommend.TasteSets
import java.util.Locale
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Pure taste-matching, filtering and diversity helpers for NetEase recommendations
 * (Personal/Discovery/New Release mixes, Quick Picks and Find Your Mood queues).
 *
 * Algorithm v2 delegates scoring, consensus, calibration, MMR spacing and fatigue
 * to [RecommendationEngine]; legacy positional signatures stay intact.
 */
internal object NeteaseRecommendations {

    data class TasteProfile(
        val likedSongIds: Set<String> = emptySet(),
        val recentSongIds: Set<String> = emptySet(),
        val dailySongIds: Set<String> = emptySet(),
        val likedArtistKeys: Set<String> = emptySet(),
        val recentArtistKeys: Set<String> = emptySet(),
        val dailyArtistKeys: Set<String> = emptySet(),
    ) {
        val tasteArtistKeys: Set<String> get() = likedArtistKeys + recentArtistKeys
        val allArtistKeys: Set<String> get() = likedArtistKeys + recentArtistKeys + dailyArtistKeys
        val isEmpty: Boolean
            get() = likedSongIds.isEmpty() &&
                recentSongIds.isEmpty() &&
                dailySongIds.isEmpty() &&
                likedArtistKeys.isEmpty() &&
                recentArtistKeys.isEmpty() &&
                dailyArtistKeys.isEmpty()

        fun toTasteSets(): TasteSets = TasteSets(
            likedSongIds = likedSongIds,
            recentSongIds = recentSongIds,
            dailySongIds = dailySongIds,
            likedArtistKeys = likedArtistKeys,
            recentArtistKeys = recentArtistKeys,
            dailyArtistKeys = dailyArtistKeys,
        )
    }

    data class MoodPlaylistCandidate(
        val item: ShelfItem,
        val tags: List<String>,
        val songs: List<Song>,
    )

    fun artistKey(song: Song): String = RecommendationEngine.artistKey(song)

    fun artistKeys(song: Song): Set<String> = RecommendationEngine.artistKeys(song)

    fun buildTasteProfile(
        liked: List<Song>,
        recent: List<Song>,
        daily: List<Song>,
    ): TasteProfile = TasteProfile(
        likedSongIds = liked.mapTo(HashSet()) { it.videoId },
        recentSongIds = recent.mapTo(HashSet()) { it.videoId },
        dailySongIds = daily.mapTo(HashSet()) { it.videoId },
        likedArtistKeys = liked.flatMapTo(HashSet()) { artistKeys(it) },
        recentArtistKeys = recent.flatMapTo(HashSet()) { artistKeys(it) },
        dailyArtistKeys = daily.flatMapTo(HashSet()) { artistKeys(it) },
    )

    /** Deduplicates by videoId while limiting how many tracks one artist may contribute. */
    fun capPerArtist(
        songs: List<Song>,
        maxPerArtist: Int,
        limit: Int,
    ): List<Song> {
        if (songs.isEmpty() || limit <= 0) return emptyList()
        val deduped = songs.distinctBy { it.videoId }
        val counts = HashMap<String, Int>()
        val kept = mutableListOf<Song>()
        val cap = maxPerArtist.coerceAtLeast(1)
        for (song in deduped) {
            if (kept.size >= limit) break
            val key = artistKey(song)
            val used = if (key.isEmpty()) 0 else counts[key] ?: 0
            if (used >= cap) continue
            if (key.isNotEmpty()) counts[key] = used + 1
            kept += song
        }
        return kept
    }

    fun scoreMoodPlaylist(
        candidate: MoodPlaylistCandidate,
        profile: TasteProfile,
        moodTagNames: List<String>,
        feedback: FeedbackSnapshot = FeedbackSnapshot(),
        nowMs: Long = System.currentTimeMillis(),
    ): Double {
        val sample = candidate.songs.take(100)
        val norm = sqrt(sample.size.coerceAtLeast(10).toDouble())
        val tasteScore = if (profile.isEmpty) {
            0.0
        } else {
            val likedSongHits = sample.count { it.videoId in profile.likedSongIds }
            val recentSongHits = sample.count { it.videoId in profile.recentSongIds }
            val dailySongHits = sample.count { it.videoId in profile.dailySongIds }
            val likedArtistHits = sample.count { song -> artistKeys(song).any { it in profile.likedArtistKeys } }
            val recentArtistHits = sample.count { song -> artistKeys(song).any { it in profile.recentArtistKeys } }
            (
                likedSongHits * 4.0 +
                    recentSongHits * 3.0 +
                    dailySongHits * 2.0 +
                    likedArtistHits * 1.8 +
                    recentArtistHits * 1.5
                ) / norm
        }
        val title = candidate.item.title
        val moodScore = moodTagNames.count { tag ->
            tag.isNotBlank() && (
                title.contains(tag, ignoreCase = true) ||
                    candidate.tags.any { it.contains(tag, ignoreCase = true) }
                )
        } * 0.5
        // v2: continuous artist affinity + penalty for playlists heavy in early-skipped artists.
        val tasteSets = profile.toTasteSets()
        val continuousAffinity = if (sample.isEmpty()) {
            0.0
        } else {
            sample.map { song ->
                RecommendationEngine.artistAffinityScore(artistKeys(song), feedback, nowMs, tasteSets)
            }.average()
        }
        val skipHeavyRatio = if (sample.isEmpty()) {
            0.0
        } else {
            sample.count { song ->
                val keys = artistKeys(song)
                val signal = feedback.tracks[song.videoId]
                RecommendationEngine.isSkipSuppressed(signal, song.videoId in profile.likedSongIds, nowMs) ||
                    keys.any { key ->
                        val a = feedback.artists[key]
                        a != null && a.earlySkips >= 2 && a.earlySkips > a.completes
                    }
            }.toDouble() / sample.size
        }
        return tasteScore + moodScore + continuousAffinity * 2.0 - skipHeavyRatio * 6.0
    }

    fun rankMoodPlaylists(
        candidates: List<MoodPlaylistCandidate>,
        profile: TasteProfile,
        moodTagNames: List<String>,
        feedback: FeedbackSnapshot = FeedbackSnapshot(),
        nowMs: Long = System.currentTimeMillis(),
    ): List<MoodPlaylistCandidate> =
        candidates
            .mapIndexed { index, candidate ->
                Triple(candidate, scoreMoodPlaylist(candidate, profile, moodTagNames, feedback, nowMs), index)
            }
            .sortedWith(compareByDescending<Triple<MoodPlaylistCandidate, Double, Int>> { it.second }.thenBy { it.third })
            .map { it.first }

    /**
     * v2 Find Your Mood queue: circle-aligned personal anchors capped at
     * `min(maxPersonalAnchors, 12)` (Spec §3.3), then MMR diversity over mood
     * playlist + style candidates with hard artist/album gaps and per-artist caps.
     */
    fun assembleMoodQueue(
        rankedPlaylists: List<MoodPlaylistCandidate>,
        styleSongs: List<Song>,
        personalSongs: List<Song>,
        profile: TasteProfile,
        maxPerArtist: Int = 2,
        limit: Int = 60,
        maxPersonalAnchors: Int = 12,
        feedback: FeedbackSnapshot = FeedbackSnapshot(),
        nowMs: Long = System.currentTimeMillis(),
        random: Random = Random.Default,
    ): List<Song> {
        val topPlaylists = rankedPlaylists.take(3)
        val circleArtists = topPlaylists
            .flatMap { it.songs }
            .flatMapTo(HashSet()) { artistKeys(it) }
        val anchorCap = maxPersonalAnchors.coerceAtLeast(0).coerceAtMost(12)
        val personalAnchors = if (!profile.isEmpty && circleArtists.isNotEmpty() && anchorCap > 0) {
            capPerArtist(
                songs = personalSongs.filter { song -> artistKeys(song).any { it in circleArtists } },
                maxPerArtist = 1,
                limit = anchorCap,
            )
        } else {
            emptyList()
        }
        val tasteSets = profile.toTasteSets()
        val anchorIds = personalAnchors.mapTo(HashSet()) { it.videoId }
        val anchorCandidates = personalAnchors.map { song ->
            RankCandidate(song = song, sources = setOf("moodAnchor"), bucket = PersonalBucket.FAVORITES_REVISIT)
        }
        val anchorScored = anchorCandidates.map {
            RecommendationEngine.toScoredCandidate(it, feedback, nowMs, StationMode.MOOD, tasteSets)
        }
        val selectedAnchors = RecommendationEngine.mmrRerank(
            candidates = anchorScored.shuffled(random),
            limit = personalAnchors.size,
            lambda = RecommendationEngine.LAMBDA_MOOD,
            maxPerArtist = maxPerArtist,
            strictCap = false,
        )

        val anchorArtistCounts = selectedAnchors.groupingBy { artistKey(it.song) }.eachCount()
        val nonAnchorBudget = (limit - selectedAnchors.size).coerceAtLeast(0)

        val topLists = topPlaylists.map { pl ->
            pl.songs.filter { it.videoId !in anchorIds }.map { song ->
                RankCandidate(
                    song = song,
                    sources = setOf("moodPlaylist"),
                    seeds = setOf("playlist:${pl.item.browseId ?: pl.item.title}"),
                )
            }
        }
        val tailLists = rankedPlaylists.drop(3).map { pl ->
            pl.songs.filter { it.videoId !in anchorIds }.map { song ->
                RankCandidate(
                    song = song,
                    sources = setOf("moodPlaylist"),
                    seeds = setOf("playlist:${pl.item.browseId ?: pl.item.title}"),
                )
            }
        }
        val orderedStyle = if (!profile.isEmpty) {
            val (familiar, other) = styleSongs.partition { song -> artistKeys(song).any { it in profile.tasteArtistKeys } }
            familiar + other
        } else {
            styleSongs
        }.filter { it.videoId !in anchorIds }
            .map { RankCandidate(song = it, sources = setOf("style:mood"), bucket = PersonalBucket.EXPLORE) }

        val combined = interleaveCandidates(topLists) + tailLists.flatten() + orderedStyle
        val nonAnchorPool = combined
            .distinctBy { it.song.videoId }
            .filter { c ->
                val key = artistKey(c.song)
                key.isEmpty() || (anchorArtistCounts[key] ?: 0) < maxPerArtist.coerceAtLeast(1)
            }
            .map { RecommendationEngine.toScoredCandidate(it, feedback, nowMs, StationMode.MOOD, tasteSets) }

        val strictNonAnchor = RecommendationEngine.mmrRerank(
            candidates = nonAnchorPool,
            limit = nonAnchorBudget,
            lambda = RecommendationEngine.LAMBDA_MOOD,
            artistGap = RecommendationEngine.ARTIST_GAP_DEFAULT,
            albumGap = RecommendationEngine.ALBUM_GAP_DEFAULT,
            maxPerArtist = maxPerArtist,
            strictCap = true,
        )
        val nonAnchorPicked = if (strictNonAnchor.size >= minOf(nonAnchorBudget, 20) || strictNonAnchor.size >= nonAnchorPool.size) {
            strictNonAnchor
        } else {
            RecommendationEngine.mmrRerank(
                candidates = nonAnchorPool,
                limit = nonAnchorBudget,
                lambda = RecommendationEngine.LAMBDA_MOOD,
                artistGap = 0,
                albumGap = 0,
                maxPerArtist = maxPerArtist * 2,
                strictCap = true,
            )
        }
        val allSelected = selectedAnchors.map { it.copy(bucket = PersonalBucket.FAVORITES_REVISIT) } + nonAnchorPicked
        return RecommendationEngine.mmrRerank(
            candidates = allSelected,
            limit = limit,
            lambda = RecommendationEngine.LAMBDA_MOOD,
            artistGap = RecommendationEngine.ARTIST_GAP_DEFAULT,
            albumGap = RecommendationEngine.ALBUM_GAP_DEFAULT,
            maxPerArtist = null,
            strictCap = false,
        ).map { it.song }
    }

    private fun interleaveCandidates(lists: List<List<RankCandidate>>): List<RankCandidate> {
        if (lists.isEmpty()) return emptyList()
        val maxLen = lists.maxOf { it.size }
        val out = ArrayList<RankCandidate>()
        for (i in 0 until maxLen) {
            for (list in lists) {
                if (i < list.size) out += list[i]
            }
        }
        return out
    }

    fun assemblePersonalMixQueue(
        daily: List<Song>,
        forYou: List<Song>,
        liked: List<Song>,
        recent: List<Song>,
        maxPerArtist: Int = 3,
        limit: Int = 60,
        random: Random = Random.Default,
        simiAndRadio: List<Song> = emptyList(),
        exploreSongs: List<Song> = emptyList(),
        feedback: FeedbackSnapshot = FeedbackSnapshot(),
        nowMs: Long = System.currentTimeMillis(),
        simiSourcesById: Map<String, Set<String>> = emptyMap(),
    ): List<Song> = assemblePersonalMixScored(
        daily = daily,
        forYou = forYou,
        liked = liked,
        recent = recent,
        maxPerArtist = maxPerArtist,
        limit = limit,
        random = random,
        simiAndRadio = simiAndRadio,
        exploreSongs = exploreSongs,
        feedback = feedback,
        nowMs = nowMs,
        simiSourcesById = simiSourcesById,
    ).map { it.song }

    /**
     * Personal Station v2: 4 calibrated buckets (35/25/25/15) + elastic refill + MMR.
     * FAVORITES_REVISIT only admits tracks cooled for >=3 days (or never played
     * locally); tracks with strong early-skip suppression are excluded up front.
     */
    fun assemblePersonalMixScored(
        daily: List<Song>,
        forYou: List<Song>,
        liked: List<Song>,
        recent: List<Song>,
        maxPerArtist: Int = 3,
        limit: Int = 60,
        random: Random = Random.Default,
        simiAndRadio: List<Song> = emptyList(),
        exploreSongs: List<Song> = emptyList(),
        feedback: FeedbackSnapshot = FeedbackSnapshot(),
        nowMs: Long = System.currentTimeMillis(),
        simiSourcesById: Map<String, Set<String>> = emptyMap(),
    ): List<ScoredCandidate> {
        val taste = buildTasteProfile(liked = liked, recent = recent, daily = daily + forYou).toTasteSets()
        val extraLikedIds = taste.likedSongIds
        val byId = LinkedHashMap<String, RankCandidate>()

        fun put(song: Song, sources: Set<String>, bucket: PersonalBucket) {
            val existing = byId[song.videoId]
            if (existing == null) {
                byId[song.videoId] = RankCandidate(song = song, sources = sources, bucket = bucket)
            } else {
                byId[song.videoId] = existing.copy(sources = existing.sources + sources)
            }
        }

        for (song in daily) {
            if (!isSuppressed(song, feedback, nowMs, extraLikedIds)) put(song, setOf("daily"), PersonalBucket.DAILY)
        }
        for (song in forYou) {
            if (!isSuppressed(song, feedback, nowMs, extraLikedIds)) put(song, setOf("forYou"), PersonalBucket.FOR_YOU_AND_SIMI)
        }
        for (song in simiAndRadio) {
            if (!isSuppressed(song, feedback, nowMs, extraLikedIds)) {
                put(song, simiSourcesById[song.videoId] ?: setOf("simi"), PersonalBucket.FOR_YOU_AND_SIMI)
            }
        }
        val fallbackIds = HashSet<String>()
        val fallbackCandidates = ArrayList<RankCandidate>()
        for (song in liked) {
            val signal = feedback.tracks[song.videoId]
            val lastPlayed = signal?.lastPlayedAtMs ?: 0L
            val cooled = lastPlayed == 0L || nowMs - lastPlayed >= RecommendationEngine.FAVORITES_COOLDOWN_MS
            if (cooled) {
                put(song, setOf("liked"), PersonalBucket.FAVORITES_REVISIT)
            } else if (song.videoId !in byId && fallbackIds.add(song.videoId)) {
                fallbackCandidates += RankCandidate(song, setOf("liked"))
            }
        }
        for (song in exploreSongs) {
            if (!isSuppressed(song, feedback, nowMs, extraLikedIds)) put(song, setOf("explore"), PersonalBucket.EXPLORE)
        }
        // High-completion tracks cooled >=3 days also qualify as revisit anchors.
        for ((id, signal) in feedback.tracks) {
            if (signal.completes >= 3 && !isSuppressedForId(id, signal, feedback, nowMs, extraLikedIds) &&
                nowMs - signal.lastPlayedAtMs >= RecommendationEngine.FAVORITES_COOLDOWN_MS
            ) {
                val match = (daily + forYou + liked + exploreSongs).firstOrNull { it.videoId == id }
                if (match != null) put(match, setOf("highComplete"), PersonalBucket.FAVORITES_REVISIT)
            }
        }
        for (song in recent) {
            if (song.videoId !in byId && song.videoId !in fallbackIds && !isSuppressed(song, feedback, nowMs, extraLikedIds)) {
                fallbackIds += song.videoId
                fallbackCandidates += RankCandidate(song, setOf("recent"))
            }
        }

        val scored = byId.values.map {
            RecommendationEngine.toScoredCandidate(it, feedback, nowMs, StationMode.PERSONAL, taste)
        }
        val fallbackScored = fallbackCandidates.map {
            RecommendationEngine.toScoredCandidate(it, feedback, nowMs, StationMode.PERSONAL, taste)
        }
        return RecommendationEngine.calibratedPersonalRerank(
            scored = scored.shuffled(random),
            limit = limit,
            lambda = RecommendationEngine.LAMBDA_PERSONAL,
            artistGap = RecommendationEngine.ARTIST_GAP_DEFAULT,
            albumGap = RecommendationEngine.ALBUM_GAP_DEFAULT,
            maxPerArtist = maxPerArtist,
            fallback = fallbackScored,
        )
    }

    private fun isSuppressed(
        song: Song,
        feedback: FeedbackSnapshot,
        nowMs: Long,
        extraLikedIds: Set<String> = emptySet(),
    ): Boolean =
        RecommendationEngine.isSkipSuppressed(
            feedback.tracks[song.videoId],
            song.videoId in feedback.likedIds || song.videoId in extraLikedIds,
            nowMs,
        )

    private fun isSuppressedForId(
        id: String,
        signal: com.music.bitchord.data.recommend.TrackSignal,
        feedback: FeedbackSnapshot,
        nowMs: Long,
        extraLikedIds: Set<String> = emptySet(),
    ): Boolean =
        RecommendationEngine.isSkipSuppressed(signal, id in feedback.likedIds || id in extraLikedIds, nowMs)

    fun assembleDiscoveryQueue(
        candidates: List<Song>,
        excludedIds: Set<String>,
        maxPerArtist: Int = 3,
        limit: Int = 60,
        random: Random = Random.Default,
        feedback: FeedbackSnapshot = FeedbackSnapshot(),
        nowMs: Long = System.currentTimeMillis(),
        sourceTagsById: Map<String, Set<String>> = emptyMap(),
        seedHitsById: Map<String, Int> = emptyMap(),
        seedsById: Map<String, Set<String>> = emptyMap(),
        maxSeeds: Int = 4,
    ): List<Song> = assembleDiscoveryScored(
        candidates = candidates,
        excludedIds = excludedIds,
        maxPerArtist = maxPerArtist,
        limit = limit,
        random = random,
        feedback = feedback,
        nowMs = nowMs,
        sourceTagsById = sourceTagsById,
        seedHitsById = seedHitsById,
        seedsById = seedsById,
        maxSeeds = maxSeeds,
    ).map { it.song }

    /**
     * Strictly removes every song in [excludedIds] (listening history + liked tracks)
     * and never relaxes that hard contract even on sparse pools (Spec §3.4, §6).
     */
    fun assembleDiscoveryScored(
        candidates: List<Song>,
        excludedIds: Set<String>,
        maxPerArtist: Int = 3,
        limit: Int = 60,
        random: Random = Random.Default,
        feedback: FeedbackSnapshot = FeedbackSnapshot(),
        nowMs: Long = System.currentTimeMillis(),
        sourceTagsById: Map<String, Set<String>> = emptyMap(),
        seedHitsById: Map<String, Int> = emptyMap(),
        seedsById: Map<String, Set<String>> = emptyMap(),
        maxSeeds: Int = 4,
    ): List<ScoredCandidate> {
        val filtered = candidates
            .asSequence()
            .filter { it.videoId !in excludedIds && it.title.isNotBlank() }
            .distinctBy { it.videoId }
            .filter {
                !RecommendationEngine.isSkipSuppressed(
                    feedback.tracks[it.videoId],
                    it.videoId in feedback.likedIds,
                    nowMs,
                )
            }
            .map { song ->
                val sources = sourceTagsById[song.videoId] ?: setOf("explore")
                RankCandidate(
                    song = song,
                    sources = sources,
                    seedHits = seedHitsById[song.videoId] ?: 0,
                    seeds = seedsById[song.videoId] ?: emptySet(),
                )
            }
            .map { RecommendationEngine.toScoredCandidate(it, feedback, nowMs, StationMode.DISCOVERY, maxSeeds = maxSeeds) }
            .toList()
            .shuffled(random)
        return RecommendationEngine.mmrRerank(
            candidates = filtered,
            limit = limit,
            lambda = RecommendationEngine.LAMBDA_DISCOVERY,
            artistGap = RecommendationEngine.ARTIST_GAP_DISCOVERY,
            albumGap = RecommendationEngine.ALBUM_GAP_DEFAULT,
            maxPerArtist = maxPerArtist,
            strictCap = true,
        )
    }

    fun assembleNewReleaseQueue(
        artistNewTracks: List<Song>,
        fallbackNewTracks: List<Song>,
        preferredArtistKeys: Set<String>,
        maxPerArtist: Int = 3,
        limit: Int = 60,
        random: Random = Random.Default,
        feedback: FeedbackSnapshot = FeedbackSnapshot(),
        nowMs: Long = System.currentTimeMillis(),
    ): List<Song> {
        val artistNewIds = artistNewTracks.mapTo(HashSet()) { it.videoId }
        val (preferredFallback, otherFallback) = fallbackNewTracks
            .filter { it.videoId !in artistNewIds }
            .partition { song -> artistKeys(song).any { it in preferredArtistKeys } }
        val candidates = LinkedHashMap<String, RankCandidate>()
        artistNewTracks.forEach { song ->
            if (song.videoId !in candidates) {
                candidates[song.videoId] = RankCandidate(song = song, sources = setOf("artistNew"))
            }
        }
        preferredFallback.forEach { song ->
            if (song.videoId !in candidates) {
                candidates[song.videoId] = RankCandidate(song = song, sources = setOf("preferredNew"), preferredArtist = true)
            }
        }
        otherFallback.forEach { song ->
            if (song.videoId !in candidates) {
                candidates[song.videoId] = RankCandidate(song = song, sources = setOf("newRelease"))
            }
        }
        val scored = candidates.values
            .map { RecommendationEngine.toScoredCandidate(it, feedback, nowMs, StationMode.NEW_RELEASE) }
            .shuffled(random)
        return RecommendationEngine.mmrRerank(
            candidates = scored,
            limit = limit,
            lambda = RecommendationEngine.LAMBDA_NEW_RELEASE,
            artistGap = RecommendationEngine.ARTIST_GAP_DEFAULT,
            albumGap = RecommendationEngine.ALBUM_GAP_DEFAULT,
            maxPerArtist = maxPerArtist,
            strictCap = true,
        ).map { it.song }
    }

    /** Quick Picks v2: fatigue-aware ranking + MMR + artist spacing, capped at [limit]. */
    fun rankQuickPicks(
        candidates: List<Song>,
        feedback: FeedbackSnapshot = FeedbackSnapshot(),
        nowMs: Long = System.currentTimeMillis(),
        limit: Int = 30,
        random: Random = Random.Default,
    ): List<Song> {
        val scored = candidates.distinctBy { it.videoId }
            .filter { !isSuppressed(it, feedback, nowMs) }
            .map {
                RecommendationEngine.toScoredCandidate(
                    RankCandidate(song = it, sources = setOf("forYou", "daily")),
                    feedback,
                    nowMs,
                    StationMode.QUICK_PICKS,
                )
            }
            .shuffled(random)
        return RecommendationEngine.mmrRerank(
            candidates = scored,
            limit = limit,
            lambda = RecommendationEngine.LAMBDA_QUICK_PICKS,
            artistGap = RecommendationEngine.ARTIST_GAP_DEFAULT,
            albumGap = RecommendationEngine.ALBUM_GAP_DEFAULT,
            maxPerArtist = 3,
            strictCap = false,
        ).map { it.song }
    }
}
