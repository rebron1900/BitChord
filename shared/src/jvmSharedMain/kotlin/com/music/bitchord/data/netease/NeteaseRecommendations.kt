package com.music.bitchord.data.netease

import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import java.util.Locale
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Pure taste-matching, filtering and diversity helpers for NetEase recommendations
 * (Personal/Discovery/New Release mixes and Find Your Mood queues).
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
    }

    data class MoodPlaylistCandidate(
        val item: ShelfItem,
        val tags: List<String>,
        val songs: List<Song>,
    )

    fun artistKey(song: Song): String {
        val id = song.artistId?.takeIf { it.isNotBlank() }
            ?: song.artists.firstOrNull { !it.browseId.isNullOrBlank() }?.browseId
        if (!id.isNullOrBlank()) return id
        return song.artists.firstOrNull()?.name?.normalizeKey()
            ?.takeIf { it.isNotEmpty() && !isGenericArtistName(it) }
            ?: song.artist.split('/', ',', '、')
                .map { it.normalizeKey() }
                .firstOrNull { it.isNotEmpty() && !isGenericArtistName(it) }
                .orEmpty()
    }

    fun artistKeys(song: Song): Set<String> = buildSet {
        song.artistId?.takeIf { it.isNotBlank() }?.let(::add)
        song.artists.forEach { ref ->
            ref.browseId?.takeIf { it.isNotBlank() }?.let(::add)
            ref.name.normalizeKey().takeIf { it.isNotEmpty() && !isGenericArtistName(it) }?.let(::add)
        }
        if (song.artists.isEmpty() && song.artist.isNotBlank()) {
            song.artist.split('/', ',', '、').forEach { part ->
                part.normalizeKey().takeIf { it.isNotEmpty() && !isGenericArtistName(it) }?.let(::add)
            }
        }
    }

    private fun isGenericArtistName(normalized: String): Boolean = normalized == "various artists"

    private fun String.normalizeKey(): String = trim().lowercase(Locale.ROOT)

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
        return tasteScore + moodScore
    }

    fun rankMoodPlaylists(
        candidates: List<MoodPlaylistCandidate>,
        profile: TasteProfile,
        moodTagNames: List<String>,
    ): List<MoodPlaylistCandidate> =
        candidates
            .mapIndexed { index, candidate ->
                Triple(candidate, scoreMoodPlaylist(candidate, profile, moodTagNames), index)
            }
            .sortedWith(compareByDescending<Triple<MoodPlaylistCandidate, Double, Int>> { it.second }.thenBy { it.third })
            .map { it.first }

    /**
     * Assembles a Find Your Mood queue from taste-ranked mood playlists, a bounded
     * slice of the listener's own liked/daily tracks sharing the mood playlists'
     * artist circle, and style-tag songs as backfill — strictly deduplicated and
     * capped per artist so no single artist dominates.
     */
    fun assembleMoodQueue(
        rankedPlaylists: List<MoodPlaylistCandidate>,
        styleSongs: List<Song>,
        personalSongs: List<Song>,
        profile: TasteProfile,
        maxPerArtist: Int = 2,
        limit: Int = 60,
        maxPersonalAnchors: Int = 12,
    ): List<Song> {
        val topPlaylists = rankedPlaylists.take(3)
        val circleArtists = topPlaylists
            .flatMap { it.songs }
            .flatMapTo(HashSet()) { artistKeys(it) }
        val personalAnchors = if (!profile.isEmpty && circleArtists.isNotEmpty()) {
            capPerArtist(
                songs = personalSongs.filter { song -> artistKeys(song).any { it in circleArtists } },
                maxPerArtist = 1,
                limit = maxPersonalAnchors,
            )
        } else {
            emptyList()
        }
        val primarySongs = interleave(topPlaylists.map { it.songs })
        val tailPlaylistSongs = rankedPlaylists.drop(3).flatMap { it.songs }
        val orderedStyleSongs = if (!profile.isEmpty) {
            val (familiar, other) = styleSongs.partition { song ->
                artistKeys(song).any { it in profile.tasteArtistKeys }
            }
            familiar + other
        } else {
            styleSongs
        }
        val combined = personalAnchors + primarySongs + tailPlaylistSongs + orderedStyleSongs
        val strict = capPerArtist(combined, maxPerArtist = maxPerArtist, limit = limit)
        if (strict.size >= 20 || strict.size >= combined.distinctBy { it.videoId }.size) {
            return strict
        }
        return capPerArtist(combined, maxPerArtist = maxPerArtist * 2, limit = limit)
    }

    private fun interleave(lists: List<List<Song>>): List<Song> {
        if (lists.isEmpty()) return emptyList()
        val maxLen = lists.maxOf { it.size }
        val out = ArrayList<Song>()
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
    ): List<Song> {
        val raw = daily.shuffled(random).take(25) +
            forYou.shuffled(random).take(15) +
            liked.shuffled(random).take(20) +
            recent.shuffled(random).take(15)
        return capPerArtist(raw.distinctBy { it.videoId }.shuffled(random), maxPerArtist = maxPerArtist, limit = limit)
    }

    /**
     * Strictly removes every song in [excludedIds] (listening history + liked tracks),
     * deduplicates, limits per artist, and shuffles.
     */
    fun assembleDiscoveryQueue(
        candidates: List<Song>,
        excludedIds: Set<String>,
        maxPerArtist: Int = 3,
        limit: Int = 60,
        random: Random = Random.Default,
    ): List<Song> {
        val filtered = candidates
            .filter { it.videoId !in excludedIds && it.title.isNotBlank() }
            .distinctBy { it.videoId }
            .shuffled(random)
        return capPerArtist(filtered, maxPerArtist = maxPerArtist, limit = limit)
    }

    fun assembleNewReleaseQueue(
        artistNewTracks: List<Song>,
        fallbackNewTracks: List<Song>,
        preferredArtistKeys: Set<String>,
        maxPerArtist: Int = 3,
        limit: Int = 60,
        random: Random = Random.Default,
    ): List<Song> {
        val (preferredFallback, otherFallback) = fallbackNewTracks.partition { song ->
            artistKeys(song).any { it in preferredArtistKeys }
        }
        val combined = artistNewTracks.shuffled(random) +
            preferredFallback.shuffled(random) +
            otherFallback.shuffled(random)
        return capPerArtist(combined, maxPerArtist = maxPerArtist, limit = limit)
    }
}
