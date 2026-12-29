package com.music.bitchord.data.recommend

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.TopPickMood
import java.time.LocalDateTime
import java.util.Locale
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Pure, on-device hybrid recommendation engine (algorithm version 2).
 *
 * Combines implicit-feedback confidence (Hu, Koren & Volinsky 2008), sequential
 * skip penalties (Spotify Sequential Skip Prediction, WSDM Cup 2019), multi-seed
 * consensus, calibrated bucket quotas (Steck, RecSys 2018), MMR diversity with
 * artist/album spacing (Carbonell & Goldstein 1998; Anderson et al. 2020),
 * Beta-Thompson Sampling exploration (McInerney et al., BaRT, RecSys 2018) and
 * first-three hook selection with exposure cooldown (Bonnin & Jannach 2014).
 *
 * Has no Android, Compose or network dependency so every rule is JVM-testable.
 */
object RecommendationEngine {

    const val ALGORITHM_VERSION: Int = 2

    /** Short-term taste / session intent: 3 days. */
    const val SHORT_HALF_LIFE_MS: Long = 3L * 24L * 60L * 60L * 1000L

    /** Long-term taste / artist affinity: 30 days. */
    const val LONG_HALF_LIFE_MS: Long = 30L * 24L * 60L * 60L * 1000L

    /** Exposure cooldown / fatigue: 1 day. */
    const val FATIGUE_HALF_LIFE_MS: Long = 24L * 60L * 60L * 1000L

    const val DAY_MS: Long = 24L * 60L * 60L * 1000L
    const val EARLY_SKIP_MAX_MS: Long = 25_000L
    const val INSTANT_SKIP_MIN_MS: Long = 1_500L
    const val SKIP_SUPPRESSION_WINDOW_MS: Long = 7L * DAY_MS
    const val FAVORITES_COOLDOWN_MS: Long = 3L * DAY_MS

    const val ARTIST_GAP_DEFAULT: Int = 3
    const val ARTIST_GAP_DISCOVERY: Int = 4
    const val ALBUM_GAP_DEFAULT: Int = 4

    const val LAMBDA_PERSONAL: Double = 0.72
    const val LAMBDA_DISCOVERY: Double = 0.62
    const val LAMBDA_MOOD: Double = 0.68
    const val LAMBDA_NEW_RELEASE: Double = 0.75
    const val LAMBDA_QUICK_PICKS: Double = 0.70

    val PERSONAL_BUCKET_RATIOS: Map<PersonalBucket, Double> = linkedMapOf(
        PersonalBucket.DAILY to 0.35,
        PersonalBucket.FOR_YOU_AND_SIMI to 0.25,
        PersonalBucket.FAVORITES_REVISIT to 0.25,
        PersonalBucket.EXPLORE to 0.15,
    )

    /** True half-life decay `2^(-Δt / T_1/2)`; non-positive elapsed time is identity. */
    fun halfLifeWeight(deltaMs: Long, halfLifeMs: Long): Double {
        if (deltaMs <= 0L || halfLifeMs <= 0L) return 1.0
        return 2.0.pow(-deltaMs.toDouble() / halfLifeMs.toDouble())
    }

    /** Alias kept for readability at call sites. */
    fun decayWeight(deltaMs: Long, halfLifeMs: Long): Double = halfLifeWeight(deltaMs, halfLifeMs)

    // ---- Artist keys -------------------------------------------------------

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

    // ---- Implicit feedback model -------------------------------------------

    /** Positive implicit weight: completes + likes + bounded listening time. */
    fun positiveWeight(signal: TrackSignal?, liked: Boolean): Double {
        if (signal == null) return if (liked) 2.5 else 0.0
        return signal.completes * 1.2 +
            (if (liked) 2.5 else 0.0) +
            (signal.playMs / 240_000.0).coerceIn(0.0, 1.5)
    }

    /** Negative implicit weight from early and mid skips. */
    fun negativeWeight(signal: TrackSignal?): Double {
        if (signal == null) return 0.0
        return signal.earlySkips * 1.6 + signal.midSkips * 0.6
    }

    /** Smoothed implicit preference rate in `(0, 1)`; cold start is `0.5`. */
    fun implicitRate(signal: TrackSignal?, liked: Boolean): Double {
        val pos = positiveWeight(signal, liked)
        val neg = negativeWeight(signal)
        return (pos + 1.0) / (pos + neg + 2.0)
    }

    /** `1 - exp(-0.5 * evidence)` in `[0, 1)`. */
    fun confidence(signal: TrackSignal?, liked: Boolean): Double {
        val events = (signal?.completes ?: 0) + (signal?.earlySkips ?: 0) + (signal?.midSkips ?: 0) +
            (if (liked) 2 else 0)
        return 1.0 - exp(-0.5 * events)
    }

    /** Time-since-play fatigue: 1 right after playing, 0.5 after 24h, ~0.12 after 72h. */
    fun playFatigue(signal: TrackSignal?, nowMs: Long): Double {
        if (signal == null || signal.lastPlayedAtMs <= 0L) return 0.0
        val hours = ((nowMs - signal.lastPlayedAtMs).coerceAtLeast(0L)) / 3_600_000.0
        return exp(-ln(2.0) * hours / 24.0)
    }

    /** Exposure cooldown from being recommended recently, half-life 1 day. */
    fun exposureFatigue(signal: TrackSignal?, nowMs: Long): Double {
        if (signal == null || signal.lastRecommendedAtMs <= 0L) return 0.0
        return halfLifeWeight(nowMs - signal.lastRecommendedAtMs, FATIGUE_HALF_LIFE_MS)
    }

    /** Combined fatigue penalty in `[0, 1]`, dominated by whichever is more recent. */
    fun fatiguePenalty(signal: TrackSignal?, nowMs: Long): Double =
        max(playFatigue(signal, nowMs), exposureFatigue(signal, nowMs))

    fun isExposedOrPlayedWithin(signal: TrackSignal?, nowMs: Long, windowMs: Long = DAY_MS): Boolean {
        if (signal == null) return false
        val sincePlayed = if (signal.lastPlayedAtMs > 0L) nowMs - signal.lastPlayedAtMs else Long.MAX_VALUE
        val sinceRec = if (signal.lastRecommendedAtMs > 0L) nowMs - signal.lastRecommendedAtMs else Long.MAX_VALUE
        return minOf(sincePlayed, sinceRec) < windowMs
    }

    /**
     * Strong negative-feedback suppression: >=2 early skips in the past 7 days,
     * zero completes, and not liked.
     */
    fun isSkipSuppressed(signal: TrackSignal?, liked: Boolean, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (signal == null) return false
        if (signal.earlySkips < 2 || signal.completes != 0 || liked) return false
        return signal.lastEarlySkipAtMs <= 0L || nowMs - signal.lastEarlySkipAtMs <= SKIP_SUPPRESSION_WINDOW_MS
    }

    /** Early-skip + artist-level skip pressure normalized to `[0, 1]`. */
    fun skipPenalty(
        signal: TrackSignal?,
        liked: Boolean,
        snapshot: FeedbackSnapshot,
        song: Song? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Double {
        val pos = positiveWeight(signal, liked)
        val neg = negativeWeight(signal)
        val trackSkip = (neg / (pos + neg + 2.0)).coerceIn(0.0, 1.0)
        val artistSignals = song?.let { artistKeys(it) }?.mapNotNull { snapshot.artists[it] }.orEmpty()
        val artistSkip = if (artistSignals.isEmpty()) {
            0.0
        } else {
            artistSignals.map { a ->
                val aPos = a.completes * 1.2 + a.likedCount * 1.5
                val aNeg = a.earlySkips * 1.6 + a.midSkips * 0.6
                (aNeg / (aPos + aNeg + 2.0)).coerceIn(0.0, 1.0)
            }.max()
        }
        val suppressedBoost = if (isSkipSuppressed(signal, liked, nowMs)) 0.5 else 0.0
        return (0.7 * trackSkip + 0.3 * artistSkip + suppressedBoost).coerceIn(0.0, 1.0)
    }

    // ---- Multi-source consensus & relevance --------------------------------

    /** Log-normalized consensus for multi-seed co-occurrence; 1 seed vs 3 seeds diverges sharply. */
    fun consensusScore(seedHits: Int, maxSeeds: Int = 4): Double {
        if (seedHits <= 0) return 0.0
        val denom = ln(1.0 + maxSeeds.coerceAtLeast(1).toDouble())
        return (ln(1.0 + seedHits.toDouble()) / denom).coerceIn(0.0, 1.0)
    }

    fun sourceWeight(sources: Set<String>): Double {
        if (sources.isEmpty()) return 0.4
        var best = 0.4
        for (tag in sources) {
            val w = when {
                tag == "artistNew" || tag == "daily" -> 0.95
                tag == "liked" -> 0.90
                tag == "moodAnchor" || tag == "preferredNew" -> 0.78
                tag == "forYou" -> 0.85
                tag.startsWith("radio") -> 0.75
                tag.startsWith("simi") -> 0.72
                tag.startsWith("style") -> 0.62
                tag == "highComplete" -> 0.80
                tag == "newRelease" -> 0.60
                tag == "moodPlaylist" -> 0.70
                tag == "recent" -> 0.55
                tag.startsWith("playlist") -> 0.52
                tag == "explore" -> 0.50
                tag == "chart" -> 0.45
                else -> 0.50
            }
            if (w > best) best = w
        }
        return best
    }

    /** Continuous artist taste affinity in `[0, 1]` from decayed Beta posteriors and taste sets. */
    fun artistAffinityScore(
        keys: Set<String>,
        snapshot: FeedbackSnapshot,
        nowMs: Long,
        taste: TasteSets = TasteSets(),
    ): Double {
        if (keys.isEmpty()) {
            return 0.5
        }
        val signals = keys.mapNotNull { snapshot.artists[it] }
        val posteriorMean = if (signals.isEmpty()) {
            0.5
        } else {
            signals.maxOf { a ->
                val decay = halfLifeWeight(nowMs - a.lastPlayedAtMs, LONG_HALF_LIFE_MS).let { if (a.lastPlayedAtMs > 0) 0.5 + 0.5 * it else 1.0 }
                val alpha = (1.0 + (a.alpha - 1.0) * decay).coerceAtLeast(0.05)
                val beta = (1.0 + (a.beta - 1.0) * decay).coerceAtLeast(0.05)
                alpha / (alpha + beta)
            }
        }
        val profileMean = keys.maxOfOrNull { key ->
            when {
                key in taste.likedArtistKeys -> 1.0
                key in taste.recentArtistKeys -> 0.80
                key in taste.dailyArtistKeys -> 0.55
                else -> 0.25
            }
        } ?: 0.25
        return (0.65 * posteriorMean + 0.35 * profileMean).coerceIn(0.0, 1.0)
    }

    private fun noveltyBonus(
        signal: TrackSignal?,
        artistKeys: Set<String>,
        snapshot: FeedbackSnapshot,
        taste: TasteSets,
    ): Double {
        val trackNovel = if (signal == null || (signal.completes == 0 && signal.playMs < 30_000L)) 1.0 else 0.3
        val artistUnfamiliar = if (artistKeys.isEmpty() || artistKeys.none { it in taste.allTasteArtists() }) 1.0 else 0.4
        val skipPenaltyHere = if (signal != null && signal.earlySkips >= 2 && signal.completes == 0) 0.4 else 1.0
        return (0.6 * trackNovel + 0.4 * artistUnfamiliar) * skipPenaltyHere
    }

    private fun TasteSets.allTasteArtists(): Set<String> = likedArtistKeys + recentArtistKeys + dailyArtistKeys

    /**
     * Spec §3.3 relevance formula:
     * `0.32 source + 0.24 consensus + 0.22 artistAffinity + 0.14 implicitRate
     *  - 0.28 fatigue - 0.35 skipPenalty + noveltyWeight * novelty`.
     */
    fun scoreCandidate(
        candidate: RankCandidate,
        snapshot: FeedbackSnapshot,
        nowMs: Long,
        mode: StationMode,
        taste: TasteSets = TasteSets(),
        maxSeeds: Int = 4,
    ): Double {
        val song = candidate.song
        val signal = snapshot.tracks[song.videoId]
        val liked = song.videoId in snapshot.likedIds || song.videoId in taste.likedSongIds
        val keys = artistKeys(song)
        val noveltyWeight = when (mode) {
            StationMode.DISCOVERY -> 0.14
            StationMode.PERSONAL, StationMode.QUICK_PICKS -> 0.08
            else -> 0.07
        }
        val preferredBonus = if (candidate.preferredArtist) 0.02 else 0.0
        return 0.32 * sourceWeight(candidate.sources) +
            0.24 * consensusScore(candidate.seedHits, maxSeeds) +
            0.22 * artistAffinityScore(keys, snapshot, nowMs, taste) +
            0.14 * implicitRate(signal, liked) -
            0.28 * fatiguePenalty(signal, nowMs) -
            0.35 * skipPenalty(signal, liked, snapshot, song, nowMs) +
            noveltyWeight * noveltyBonus(signal, keys, snapshot, taste) +
            preferredBonus
    }

    fun toScoredCandidate(
        candidate: RankCandidate,
        snapshot: FeedbackSnapshot,
        nowMs: Long,
        mode: StationMode,
        taste: TasteSets = TasteSets(),
        maxSeeds: Int = 4,
    ): ScoredCandidate {
        val song = candidate.song
        val signal = snapshot.tracks[song.videoId]
        val liked = song.videoId in snapshot.likedIds || song.videoId in taste.likedSongIds
        val score = scoreCandidate(candidate, snapshot, nowMs, mode, taste, maxSeeds)
        return ScoredCandidate(
            song = song,
            score = score,
            sources = candidate.sources,
            seeds = candidate.seeds,
            confidence = confidence(signal, liked),
            exposedWithin24h = isExposedOrPlayedWithin(signal, nowMs, DAY_MS),
            bucket = candidate.bucket,
            reasonTag = reasonTag(candidate),
        )
    }

    private fun reasonTag(candidate: RankCandidate): String = when {
        candidate.bucket == PersonalBucket.FAVORITES_REVISIT -> "liked_revisit"
        candidate.seedHits >= 2 -> "consensus_${candidate.seedHits}"
        candidate.sources.any { it.startsWith("simi:") || it.startsWith("radio:") || it == "forYou" } -> "similar_seed"
        candidate.sources.contains("daily") -> "daily_mix"
        candidate.sources.contains("liked") -> "liked_match"
        candidate.sources.contains("artistNew") || candidate.sources.contains("newRelease") -> "new_release"
        candidate.bucket == PersonalBucket.EXPLORE -> "explore"
        else -> "taste_rank"
    }

    // ---- MMR + spacing + first-3 hook --------------------------------------

    /** Pairwise similarity per Spec §3.4, capped at 1.0. */
    fun similarity(a: ScoredCandidate, b: ScoredCandidate): Double {
        val leadA = artistKey(a.song)
        val leadB = artistKey(b.song)
        var sim = 0.0
        if (leadA.isNotEmpty() && leadA == leadB) {
            sim += 0.75
        } else if (artistKeys(a.song).intersect(artistKeys(b.song)).isNotEmpty()) {
            sim += 0.45
        }
        val albumA = a.song.albumId?.takeIf { it.isNotBlank() }
        val albumB = b.song.albumId?.takeIf { it.isNotBlank() }
        if ((albumA != null && albumA == albumB) ||
            (!a.song.albumName.isNullOrBlank() && a.song.albumName == b.song.albumName)
        ) {
            sim += 0.50
        }
        val seedTagsA = a.seeds.ifEmpty { a.sources.filter { it.startsWith("simi:") || it.startsWith("radio:") }.toSet() }
        val seedTagsB = b.seeds.ifEmpty { b.sources.filter { it.startsWith("simi:") || it.startsWith("radio:") }.toSet() }
        if (seedTagsA.intersect(seedTagsB).isNotEmpty()) sim += 0.20
        return sim.coerceAtMost(1.0)
    }

    /**
     * Greedy MMR reranking with a recent-6 similarity window, front-3 hook bonus
     * and hard artist/album spacing.
     *
     * Spacing semantics: `artistGap = 3` requires at least 3 other tracks between
     * two tracks of the same artist (index distance > 3); same for `albumGap = 4`.
     * When no remaining candidate can satisfy the spacing (or, with [strictCap],
     * the per-artist cap), gaps are relaxed before any track is dropped. With
     * `strictCap = true`, artist quota is never violated and the result may be
     * shorter than [limit]. With `strictCap = false` and `limit >= pool.size`,
     * every distinct input track is returned exactly once, only reordered.
     */
    fun mmrRerank(
        candidates: List<ScoredCandidate>,
        limit: Int,
        lambda: Double,
        artistGap: Int = ARTIST_GAP_DEFAULT,
        albumGap: Int = ALBUM_GAP_DEFAULT,
        windowSize: Int = 6,
        maxPerArtist: Int? = null,
        strictCap: Boolean = false,
    ): List<ScoredCandidate> {
        if (limit <= 0 || candidates.isEmpty()) return emptyList()
        val pool = candidates.distinctBy { it.song.videoId }
        val remaining = pool.toMutableList()
        val selected = ArrayList<ScoredCandidate>(minOf(limit, pool.size))
        val artistCounts = HashMap<String, Int>()
        val effLambda = lambda.coerceIn(0.0, 1.0)
        val cap = maxPerArtist?.coerceAtLeast(1)

        while (selected.size < limit && remaining.isNotEmpty()) {
            val capOk = remaining.filter { c ->
                cap == null || artistKey(c.song).let { key -> key.isEmpty() || (artistCounts[key] ?: 0) < cap }
            }
            if (capOk.isEmpty() && strictCap) break

            val gapOk = capOk.filter { c ->
                satisfiesSpacing(selected, c.song, artistGap, albumGap)
            }
            val poolToScore = when {
                gapOk.isNotEmpty() -> gapOk
                capOk.isNotEmpty() -> capOk
                else -> remaining
            }

            val window = selected.takeLast(windowSize)
            val hookActive = selected.size < 3
            var best: ScoredCandidate? = null
            var bestValue = Double.NEGATIVE_INFINITY
            for (c in poolToScore) {
                val maxSim = if (window.isEmpty()) 0.0 else window.maxOf { similarity(c, it) }
                val hookBonus = if (hookActive) {
                    0.35 * c.confidence + (if (!c.exposedWithin24h) 0.25 else 0.0)
                } else {
                    0.0
                }
                val cooldown = cooldownPenalty(selected, c.song, artistGap, albumGap)
                val value = effLambda * c.score - (1.0 - effLambda) * maxSim - cooldown + hookBonus
                if (value > bestValue) {
                    bestValue = value
                    best = c
                }
            }
            val picked = best ?: break
            remaining.remove(picked)
            selected += picked
            val key = artistKey(picked.song)
            if (key.isNotEmpty()) artistCounts[key] = (artistCounts[key] ?: 0) + 1
        }
        return selected
    }

    private fun satisfiesSpacing(
        selected: List<ScoredCandidate>,
        song: Song,
        artistGap: Int,
        albumGap: Int,
    ): Boolean {
        if (selected.isEmpty()) return true
        val lead = artistKey(song)
        if (lead.isNotEmpty() && artistGap > 0) {
            for (i in selected.indices.reversed()) {
                if (artistKey(selected[i].song) == lead) {
                    val distance = selected.size - i
                    if (distance <= artistGap) return false
                    break
                }
            }
        }
        val albumId = song.albumId?.takeIf { it.isNotBlank() }
        val albumName = song.albumName?.takeIf { it.isNotBlank() }
        if ((albumId != null || albumName != null) && albumGap > 0) {
            for (i in selected.indices.reversed()) {
                val prev = selected[i].song
                val match = (albumId != null && prev.albumId == albumId) ||
                    (albumName != null && prev.albumName == albumName)
                if (match) {
                    val distance = selected.size - i
                    if (distance <= albumGap) return false
                    break
                }
            }
        }
        return true
    }

    private fun cooldownPenalty(
        selected: List<ScoredCandidate>,
        song: Song,
        artistGap: Int,
        albumGap: Int,
    ): Double {
        if (selected.isEmpty()) return 0.0
        var penalty = 0.0
        val lead = artistKey(song)
        if (lead.isNotEmpty() && artistGap > 0) {
            for (i in selected.indices.reversed()) {
                if (artistKey(selected[i].song) == lead) {
                    val d = selected.size - i
                    if (d <= artistGap) penalty += 0.6 * (artistGap + 1 - d) / artistGap.toDouble()
                    break
                }
            }
        }
        val albumId = song.albumId?.takeIf { it.isNotBlank() }
        val albumName = song.albumName?.takeIf { it.isNotBlank() }
        if ((albumId != null || albumName != null) && albumGap > 0) {
            for (i in selected.indices.reversed()) {
                val prev = selected[i].song
                if ((albumId != null && prev.albumId == albumId) || (albumName != null && prev.albumName == albumName)) {
                    val d = selected.size - i
                    if (d <= albumGap) penalty += 0.4 * (albumGap + 1 - d) / albumGap.toDouble()
                    break
                }
            }
        }
        return penalty
    }

    /**
     * Steck (2018) calibrated Personal Station: 35/25/25/15 target bucket quotas,
     * elastic refill from any bucket with surplus when one runs dry, and an MMR
     * ordering pass over the exact selected multiset (no track lost).
     */
    fun calibratedPersonalRerank(
        scored: List<ScoredCandidate>,
        limit: Int = 60,
        ratios: Map<PersonalBucket, Double> = PERSONAL_BUCKET_RATIOS,
        lambda: Double = LAMBDA_PERSONAL,
        artistGap: Int = ARTIST_GAP_DEFAULT,
        albumGap: Int = ALBUM_GAP_DEFAULT,
        maxPerArtist: Int = 3,
        fallback: List<ScoredCandidate> = emptyList(),
    ): List<ScoredCandidate> {
        if (limit <= 0 || (scored.isEmpty() && fallback.isEmpty())) return emptyList()
        val pool = scored.distinctBy { it.song.videoId }
        val poolIds = pool.mapTo(HashSet()) { it.song.videoId }
        val extraPool = fallback.filter { it.song.videoId !in poolIds }.distinctBy { it.song.videoId }
        val buckets = PersonalBucket.entries.associateWith { b ->
            pool.filter { it.bucket == b }.sortedByDescending { it.score }
        }
        val targets = bucketTargets(limit, ratios)
        val chosenById = LinkedHashMap<String, ScoredCandidate>()

        for (b in PersonalBucket.entries) {
            val target = targets[b] ?: 0
            if (target <= 0) continue
            val picked = mmrRerank(
                candidates = buckets[b].orEmpty().filter { it.song.videoId !in chosenById },
                limit = target,
                lambda = lambda,
                artistGap = artistGap,
                albumGap = albumGap,
                maxPerArtist = maxPerArtist,
                strictCap = true,
            )
            picked.forEach { chosenById[it.song.videoId] = it }
        }

        // Elastic refill for under-filled buckets from remaining pool (and fallback pool).
        if (chosenById.size < limit) {
            val remaining = (pool + extraPool).filter { it.song.videoId !in chosenById }.sortedByDescending { it.score }
            for (c in remaining) {
                if (chosenById.size >= limit) break
                chosenById[c.song.videoId] = c
            }
        }

        // MMR ordering pass over the exact chosen multiset; limit == size keeps all of them.
        return mmrRerank(
            candidates = chosenById.values.toList(),
            limit = chosenById.size,
            lambda = lambda,
            artistGap = artistGap,
            albumGap = albumGap,
            maxPerArtist = null,
            strictCap = false,
        )
    }

    internal fun bucketTargets(limit: Int, ratios: Map<PersonalBucket, Double>): Map<PersonalBucket, Int> {
        val result = LinkedHashMap<PersonalBucket, Int>()
        var assigned = 0
        val fractions = ArrayList<Pair<PersonalBucket, Double>>()
        for (b in PersonalBucket.entries) {
            val raw = limit * (ratios[b] ?: 0.0)
            val base = floor(raw).toInt()
            result[b] = base
            assigned += base
            fractions += b to (raw - base)
        }
        fractions.sortedByDescending { it.second }.forEach { (b, _) ->
            if (assigned < limit) {
                result[b] = (result[b] ?: 0) + 1
                assigned++
            }
        }
        return result
    }

    // ---- Discovery seed selection & Thompson Sampling ----------------------

    /**
     * Selects Discovery seeds from liked + recent tracks, excluding tracks with
     * repeated early skips and zero completes. Takes the quality Top [poolSize]
     * (`artistAffinity * implicitRate * recencyDecay`), then draws [count] seeds
     * with artist-diversity and Beta-Thompson Sampling weighting.
     */
    fun selectDiscoverySeeds(
        liked: List<Song>,
        recent: List<Song>,
        snapshot: FeedbackSnapshot,
        nowMs: Long,
        count: Int = 4,
        poolSize: Int = 12,
        taste: TasteSets = TasteSets(),
        random: Random = Random.Default,
    ): List<Song> {
        if (count <= 0) return emptyList()
        val likedIds = snapshot.likedIds + taste.likedSongIds
        val pool = (recent + liked).distinctBy { it.videoId }
            .filter { song ->
                val s = snapshot.tracks[song.videoId]
                val likedFlag = song.videoId in likedIds
                !isSkipSuppressed(s, likedFlag, nowMs) && !(s != null && s.earlySkips >= 2 && s.completes == 0 && !likedFlag)
            }
            .mapIndexed { index, song ->
                val s = snapshot.tracks[song.videoId]
                val likedFlag = song.videoId in likedIds
                val recency = if (s != null && s.lastPlayedAtMs > 0L) {
                    halfLifeWeight(nowMs - s.lastPlayedAtMs, SHORT_HALF_LIFE_MS)
                } else {
                    (1.0 - index.toDouble() / poolSize.coerceAtLeast(1)).coerceIn(0.15, 1.0)
                }
                val quality = artistAffinityScore(artistKeys(song), snapshot, nowMs, taste) *
                    implicitRate(s, likedFlag) * recency
                Triple(song, quality, index)
            }
            .sortedByDescending { it.second }
            .take(poolSize.coerceAtLeast(count))
        if (pool.isEmpty()) return emptyList()

        data class Draw(val song: Song, val weight: Double)
        val draws = pool.map { (song, quality, _) ->
            val keys = artistKeys(song)
            val aSignal = keys.firstNotNullOfOrNull { snapshot.artists[it] }
            val priorAlpha = 1.0 + quality * 4.0
            val priorBeta = 1.0 + (1.0 - quality) * 4.0
            val alpha = aSignal?.alpha?.takeIf { it > 0.0 }?.plus(quality) ?: priorAlpha
            val beta = aSignal?.beta?.takeIf { it > 0.0 } ?: priorBeta
            val theta = sampleBeta(alpha, beta, random)
            Draw(song, quality * (0.35 + theta))
        }.sortedByDescending { it.weight }

        val picked = ArrayList<Song>()
        val usedArtists = HashSet<String>()
        for (d in draws) {
            if (picked.size >= count) break
            val artist = artistKey(d.song)
            if (artist.isEmpty() || usedArtists.add(artist)) {
                picked += d.song
            }
        }
        if (picked.size < count) {
            for (d in draws) {
                if (picked.size >= count) break
                if (picked.none { it.videoId == d.song.videoId }) picked += d.song
            }
        }
        return picked
    }

    // ---- Top Picks mood bandit ---------------------------------------------

    fun suitedMoodsForHour(hour: Int): List<TopPickMood> = when (hour) {
        in 5..8 -> listOf(TopPickMood.ENERGY, TopPickMood.FEEL_GOOD, TopPickMood.FOCUS)
        in 9..11 -> listOf(TopPickMood.FOCUS, TopPickMood.FEEL_GOOD, TopPickMood.ENERGY)
        in 12..16 -> listOf(TopPickMood.FEEL_GOOD, TopPickMood.FOCUS, TopPickMood.ENERGY, TopPickMood.RELAX)
        in 17..19 -> listOf(TopPickMood.ENERGY, TopPickMood.FEEL_GOOD, TopPickMood.RELAX)
        in 20..22 -> listOf(TopPickMood.LOVE, TopPickMood.RELAX, TopPickMood.HEARTBREAK, TopPickMood.FEEL_GOOD)
        else -> listOf(TopPickMood.RELAX, TopPickMood.FEELING_BLUE, TopPickMood.HEARTBREAK, TopPickMood.LOVE)
    }

    /**
     * Mood pick combining time-of-day prior, the listener's real 24h listening
     * histogram (`ListeningStats.hours[24]`) and time-decayed Beta bandits.
     * With no histogram and no bandit history, preserves the legacy 70/30 prior.
     */
    fun moodFor(
        now: LocalDateTime,
        hourHistogram: List<Long>,
        moodBandits: Map<String, MoodBandit>,
        random: Random,
        nowMs: Long = System.currentTimeMillis(),
    ): TopPickMood {
        val suited = suitedMoodsForHour(now.hour)
        val core = TopPickMood.entries.filter { it.isCoreMood }
        if (hourHistogram.size < 24 || hourHistogram.sum() <= 0L) {
            if (moodBandits.isEmpty()) {
                return if (random.nextFloat() < 0.7f) suited.random(random) else core.random(random)
            }
        }
        val total = if (hourHistogram.size >= 24) hourHistogram.sum() else 0L
        val avg = if (total > 0L) total / 24.0 else 1.0
        val current = if (hourHistogram.size >= 24) hourHistogram.getOrElse(now.hour) { 0L } else avg.toLong()
        // Relative activity of THIS hour vs the listener's 24h average. Must modulate
        // per-mood weights differently: a single common multiplier cancels out in roulette
        // normalization (w_i*f / Σw_j*f == w_i / Σw_j).
        val activityRatio = if (avg > 0.0 && hourHistogram.size >= 24) (current / avg).coerceIn(0.2, 3.0) else 1.0
        // Busy listening hours exploit time-of-day suited moods harder (sharper prior,
        // less random exploration); quiet hours flatten the prior and lean on TS exploration.
        val suitedPrior = (1.5 + 3.5 * activityRatio).coerceIn(2.0, 12.0)
        val tsExploreWeight = (1.5 - 0.35 * activityRatio).coerceIn(0.4, 1.5)

        val weights = core.map { mood ->
            val prior = if (mood in suited) suitedPrior else 1.0
            val bandit = moodBandits[mood.name]
            val decay = if (bandit != null && bandit.updatedAtMs > 0L) {
                halfLifeWeight(nowMs - bandit.updatedAtMs, LONG_HALF_LIFE_MS)
            } else {
                1.0
            }
            val alpha = (if (bandit != null) 1.0 + (bandit.alpha - 1.0) * decay else 1.0).coerceAtLeast(0.1)
            val beta = (if (bandit != null) 1.0 + (bandit.beta - 1.0) * decay else 1.0).coerceAtLeast(0.1)
            val ts = sampleBeta(alpha, beta, random)
            prior * (0.5 + tsExploreWeight * ts)
        }
        var roll = random.nextDouble() * weights.sum()
        for (i in core.indices) {
            roll -= weights[i]
            if (roll <= 0.0) return core[i]
        }
        return core.last()
    }

    // ---- Beta / Gamma sampling (pure Kotlin, deterministic under seeded Random) ----

    /** Beta(α, β) sample via two Gamma variates; valid for α, β > 0. */
    fun sampleBeta(alpha: Double, beta: Double, random: Random): Double {
        val a = sampleGamma(alpha.coerceAtLeast(1e-4), random)
        val b = sampleGamma(beta.coerceAtLeast(1e-4), random)
        val sum = a + b
        return if (sum <= 0.0) 0.5 else (a / sum).coerceIn(0.0, 1.0)
    }

    /** Marsaglia & Tsang Gamma sampler (with Boost `k^(1/k)` transform for shape < 1). */
    fun sampleGamma(shape: Double, random: Random): Double {
        val k = shape.coerceAtLeast(1e-4)
        if (k < 1.0) {
            val u = random.nextDouble().coerceAtLeast(1e-12)
            return sampleGamma(k + 1.0, random) * u.pow(1.0 / k)
        }
        val d = k - 1.0 / 3.0
        val c = 1.0 / sqrt(9.0 * d)
        while (true) {
            val x = nextGaussian(random)
            val v0 = 1.0 + c * x
            if (v0 <= 0.0) continue
            val v = v0 * v0 * v0
            val u = random.nextDouble()
            if (u < 1.0 - 0.0331 * (x * x) * (x * x) || ln(u) < 0.5 * x * x + d * (1.0 - v + ln(v))) {
                return d * v
            }
        }
    }

    private fun nextGaussian(random: Random): Double {
        val u1 = random.nextDouble().coerceAtLeast(1e-12)
        val u2 = random.nextDouble()
        return sqrt(-2.0 * ln(u1)) * cos(2.0 * Math.PI * u2)
    }

}
