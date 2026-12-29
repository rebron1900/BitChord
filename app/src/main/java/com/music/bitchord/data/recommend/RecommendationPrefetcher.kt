package com.music.bitchord.data.recommend

import android.content.Context
import com.music.bitchord.data.TopPicks
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.TopPick
import com.music.bitchord.data.model.TopPickKind
import com.music.bitchord.data.model.TopPickMood
import com.music.bitchord.data.netease.NeteaseRepository
import com.music.bitchord.data.netease.NeteaseService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap

/**
 * Four-layer pre-generation engine with disk persistence and instant SWR playback
 * (Spec §4). Runs fully on-device; cached queues hold no credentials and the cache
 * file is excluded from backup and device transfer.
 *
 * Layers:
 *  - T1 startup/login idle warmup: disk cache is readable immediately; once Home
 *    is ready (or 3s timeout) + 1.5s, refresh missing or stale slots in P0→P1→P2
 *    order with `Semaphore(2)` concurrency.
 *  - T2 WorkManager 4h prewarm (see `RecommendationPrewarmWorker`): Wi-Fi/unmetered
 *    + battery-not-low, refreshes missing slots or those with <30min fresh TTL left.
 *  - T3 event-driven refresh: account switch resets cache; >=5 completes/early-skips
 *    or >=3 like changes (>=20min cooldown) refreshes Personal+Discovery only;
 *    >=60% queue consumption (>=10min after generation) pre-generates the next batch.
 *  - T4 click SWR: fresh or usable-stale cache starts playback at ~0ms without the
 *    `building_station` toast; stale triggers a silent single-flight revalidate.
 *
 * Rate limits (405/406/429) set a 30-minute backoff and never overwrite old cache.
 */
class RecommendationPrefetcher internal constructor(
    private val cacheFile: File?,
    private val accountKeyProvider: () -> String,
    private val generator: suspend (stationKey: String) -> Pair<List<Song>, Map<String, String>>,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val isDataSaver: () -> Boolean = { false },
    private val topMoodsProvider: () -> List<TopPickMood> = { defaultTopMoods() },
    private val rateLimitSignalProvider: () -> Long = { NeteaseRepository.rateLimitSignalCount() },
) {

    data class AccountToken(val accountKey: String, val epoch: Long)

    sealed interface CacheLookup {
        data class Fresh(val entry: CachedQueue) : CacheLookup
        data class Stale(val entry: CachedQueue) : CacheLookup
        data object Miss : CacheLookup
    }

    internal data class SlotPolicy(
        val freshTtlMs: Long,
        val maxStaleMs: Long,
        val priority: Int,
    )

    @Serializable
    private data class StoredTrack(
        val id: String,
        val title: String,
        val artist: String,
        val art: String? = null,
        val duration: String? = null,
        val artistId: String? = null,
        val albumId: String? = null,
        val albumName: String? = null,
        val video: Boolean = false,
        val podcast: Boolean = false,
    ) {
        fun toSong(): Song = Song(
            videoId = id,
            title = title,
            artist = artist,
            thumbnailUrl = art,
            durationText = duration,
            artistId = artistId,
            albumId = albumId,
            albumName = albumName,
            isVideo = video,
            isPodcast = podcast,
        )

        companion object {
            fun from(s: Song) = StoredTrack(
                id = s.videoId,
                title = s.title,
                artist = s.artist,
                art = s.thumbnailUrl,
                duration = s.durationText,
                artistId = s.artistId,
                albumId = s.albumId,
                albumName = s.albumName,
                video = s.isVideo,
                podcast = s.isPodcast,
            )
        }
    }

    @Serializable
    private data class StoredQueue(
        val accountKey: String,
        val stationKey: String,
        val generatedAtMs: Long,
        val freshTtlMs: Long,
        val maxStaleMs: Long,
        val algorithmVersion: Int = ALGORITHM_VERSION,
        val tracks: List<StoredTrack>,
        val consumedRatio: Float = 0f,
        val reasons: Map<String, String> = emptyMap(),
    ) {
        fun toModel() = CachedQueue(
            accountKey = accountKey,
            stationKey = stationKey,
            generatedAtMs = generatedAtMs,
            freshTtlMs = freshTtlMs,
            maxStaleMs = maxStaleMs,
            algorithmVersion = algorithmVersion,
            songs = tracks.map { it.toSong() },
            consumedRatio = consumedRatio,
            reasons = reasons,
        )

        companion object {
            fun from(q: CachedQueue) = StoredQueue(
                accountKey = q.accountKey,
                stationKey = q.stationKey,
                generatedAtMs = q.generatedAtMs,
                freshTtlMs = q.freshTtlMs,
                maxStaleMs = q.maxStaleMs,
                algorithmVersion = q.algorithmVersion,
                tracks = q.songs.map(StoredTrack::from),
                consumedRatio = q.consumedRatio,
                reasons = q.reasons,
            )
        }
    }

    @Serializable
    private data class StoredCacheFile(
        val entries: List<StoredQueue> = emptyList(),
        val rateLimitBackoffUntilMs: Long = 0L,
        val lastP0RefreshAtMs: Long = 0L,
    )

    @Volatile
    private var currentAccountKey: String = safeAccountKey()

    /** Bumped on every account switch / cache reset to invalidate in-flight requests. */
    @Volatile
    private var epoch: Long = 0L

    @Volatile
    private var entries: Map<String, CachedQueue> = emptyMap()

    @Volatile
    private var rateLimitBackoffUntilMs: Long = 0L

    @Volatile
    private var lastP0RefreshAtMs: Long = 0L

    private val entriesLock = Any()
    private val diskLock = Any()
    private val feedbackLock = Any()
    private val slotMutexes = ConcurrentHashMap<String, Mutex>()
    private val revalidatingJobs = ConcurrentHashMap<String, Job>()
    private val consumptionRefillInFlight = java.util.Collections.synchronizedSet(HashSet<String>())
    private val consumptionRefillFailedAtMs = ConcurrentHashMap<String, Long>()

    private var feedbackPlaySignals = 0
    private var feedbackLikeSignals = 0
    private var behavioralRefreshInFlight = false

    // T3 consumption tracking for the currently playing pre-generated station.
    @Volatile
    private var activeStationKey: String? = null

    @Volatile
    private var activeStationIds: Set<String> = emptySet()

    @Volatile
    private var lastPlaybackTickAtMs: Long = 0L

    @Volatile
    private var lastTickIndex: Int = -1

    @Volatile
    private var startupJob: Job? = null

    init {
        loadFromDisk()
    }

    private fun safeAccountKey(): String = runCatching { accountKeyProvider() }.getOrDefault("anon")

    // ---- Account isolation ---------------------------------------------------

    fun currentAccountKey(): String {
        ensureAccountCurrent()
        return currentAccountKey
    }

    /** Drops old account's memory and disk entries immediately when uid/revision changes. */
    fun ensureAccountCurrent() {
        val latest = safeAccountKey()
        if (latest == currentAccountKey) return
        var changed = false
        synchronized(entriesLock) {
            if (latest != currentAccountKey) {
                currentAccountKey = latest
                epoch++
                entries = emptyMap()
                activeStationKey = null
                activeStationIds = emptySet()
                synchronized(feedbackLock) {
                    feedbackPlaySignals = 0
                    feedbackLikeSignals = 0
                }
                changed = true
            }
        }
        if (changed) {
            cancelInFlightJobsForAccountChange()
            runCatching { NeteaseRepository.clearRecommendationCaches() }
            scope.launch { persistToDisk() }
        }
    }

    private fun cancelInFlightJobsForAccountChange() {
        val staleRevalidations = synchronized(revalidatingJobs) {
            val jobs = revalidatingJobs.values.toList()
            revalidatingJobs.clear()
            jobs
        }
        staleRevalidations.forEach { it.cancel() }
        startupJob?.cancel()
        startupJob = null
        consumptionRefillInFlight.clear()
        consumptionRefillFailedAtMs.clear()
    }

    fun clearAccountAndRewarm() {
        synchronized(entriesLock) {
            currentAccountKey = safeAccountKey()
            epoch++
            entries = emptyMap()
            activeStationKey = null
            activeStationIds = emptySet()
            synchronized(feedbackLock) {
                feedbackPlaySignals = 0
                feedbackLikeSignals = 0
            }
        }
        cancelInFlightJobsForAccountChange()
        runCatching { NeteaseRepository.clearRecommendationCaches() }
        scope.launch { persistToDisk() }
        scheduleStartupWarmup()
    }

    // ---- Lookup & TTL --------------------------------------------------------

    internal fun policyFor(stationKey: String): SlotPolicy = when {
        stationKey == STATION_PERSONAL -> SlotPolicy(2L * HOUR_MS, 24L * HOUR_MS, PRIORITY_P0)
        stationKey == STATION_DISCOVERY -> SlotPolicy(4L * HOUR_MS, 24L * HOUR_MS, PRIORITY_P0)
        stationKey == STATION_QUICK_PICKS -> SlotPolicy(2L * HOUR_MS, 12L * HOUR_MS, PRIORITY_P1)
        stationKey == STATION_NEW_RELEASE -> SlotPolicy(12L * HOUR_MS, 48L * HOUR_MS, PRIORITY_P1)
        stationKey.startsWith(STATION_MOOD_PREFIX) -> {
            val moodName = stationKey.removePrefix(STATION_MOOD_PREFIX)
            val topMoodNames = topMoodsProvider().take(3).map { it.name }.toSet()
            SlotPolicy(4L * HOUR_MS, 24L * HOUR_MS, if (moodName in topMoodNames) PRIORITY_P2 else PRIORITY_ON_DEMAND)
        }
        else -> SlotPolicy(DEFAULT_FRESH_TTL_MS, DEFAULT_MAX_STALE_MS, PRIORITY_ON_DEMAND)
    }

    fun lookup(stationKey: String): CacheLookup {
        ensureAccountCurrent()
        val entry = entries[stationKey] ?: return CacheLookup.Miss
        if (entry.accountKey != currentAccountKey || entry.algorithmVersion != ALGORITHM_VERSION) return CacheLookup.Miss
        val age = clock() - entry.generatedAtMs
        return when {
            age < 0L || age < entry.freshTtlMs -> CacheLookup.Fresh(entry)
            age < entry.maxStaleMs -> CacheLookup.Stale(entry)
            else -> CacheLookup.Miss
        }
    }

    /** Returns a fresh or still-usable stale entry; null on miss or beyond maxStale. */
    fun getCachedQueue(stationKey: String): CachedQueue? = when (val res = lookup(stationKey)) {
        is CacheLookup.Fresh -> res.entry
        is CacheLookup.Stale -> res.entry
        CacheLookup.Miss -> null
    }

    fun isInRateLimitBackoff(): Boolean = clock() < rateLimitBackoffUntilMs

    fun rateLimitBackoffUntil(): Long = rateLimitBackoffUntilMs

    // ---- T4: SWR click path --------------------------------------------------

    /**
     * Immediate (synchronous, memory-only) T4 click lookup:
     * - Fresh: returns queue without any network call.
     * - Stale but usable: returns queue immediately AND schedules silent revalidation.
     * - Miss: returns null so caller falls back to live generation + toast.
     */
    fun immediateQueueForSWR(stationKey: String): List<Song>? {
        val res = lookup(stationKey)
        val entry = when (res) {
            is CacheLookup.Fresh -> res.entry
            is CacheLookup.Stale -> res.entry
            CacheLookup.Miss -> return null
        }
        val songs = if (stationKey == STATION_DISCOVERY) {
            filterDiscoveryCachedSongs(entry.songs)
        } else {
            entry.songs
        }
        if (stationKey == STATION_DISCOVERY && songs.size < MIN_DISCOVERY_SWR_QUEUE) {
            // Cache was heavily depleted by new plays/likes since pre-generation:
            // do not treat as a valid SWR hit. Caller falls back to a fresh live
            // Discovery queue (which refills cache), so do NOT also trigger a
            // concurrent background regeneration here.
            return null
        }
        recordExposure(songs)
        if (res is CacheLookup.Stale) triggerRevalidate(stationKey)
        return songs
    }

    /**
     * Second-pass Discovery hard-contract filter on cached queues: removes tracks
     * liked (session overrides, feedback snapshot, cached NetEase likelist) or played
     * since pre-generation, plus tracks strongly suppressed by recent early skips.
     */
    private fun filterDiscoveryCachedSongs(songs: List<Song>): List<Song> {
        if (songs.isEmpty()) return songs
        val now = clock()
        val store = PlaybackFeedbackStore.current()
        val snapshot = store?.snapshot()
        val overrideLikes = runCatching {
            com.music.bitchord.data.LikeState.overrides.value
                .filterValues { it == LikeStatus.LIKE }.keys
        }.getOrDefault(emptySet())
        val liked = (snapshot?.likedIds.orEmpty()) + overrideLikes + NeteaseRepository.cachedKnownLikedIds()
        val playedIds = snapshot?.tracks.orEmpty().entries.asSequence()
            .filter { (_, s) -> s.lastPlayedAtMs > 0L || s.playMs > 0L || s.completes > 0 }
            .map { it.key }
            .toHashSet()
        return songs.filter { song ->
            song.videoId !in liked &&
                song.videoId !in playedIds &&
                !RecommendationEngine.isSkipSuppressed(snapshot?.tracks?.get(song.videoId), song.videoId in liked, now)
        }
    }

    /** Full T4 resolution including live fallback when cache is absent (used on fallback + tests). */
    suspend fun resolveQueue(stationKey: String, liveFallback: suspend () -> List<Song>): List<Song> {
        ensureAccountCurrent()
        val immediate = immediateQueueForSWR(stationKey)
        if (!immediate.isNullOrEmpty()) return immediate
        val requestAccountKey = currentAccountKey
        val requestEpoch = epoch
        val live = liveFallback()
        if (live.isNotEmpty()) {
            storeQueue(stationKey, live, emptyMap(), requestAccountKey, requestEpoch)
        }
        return live
    }

    /** Hook used by `TopPicks.cachedQueueProvider`. */
    fun cachedQueueForPick(pick: TopPick): List<Song>? {
        val key = stationKeyForPick(pick) ?: return null
        return immediateQueueForSWR(key)
    }

    /** Captures account + epoch snapshot before starting a live queue request. */
    fun captureAccountToken(): AccountToken {
        ensureAccountCurrent()
        return AccountToken(currentAccountKey, epoch)
    }

    /** Hook used by `TopPicks.liveQueueListener` after an uncached live generation. */
    fun cacheLiveQueueForPick(pick: TopPick, songs: List<Song>, requestToken: Any?) {
        if (songs.isEmpty() || requestToken !is AccountToken) return
        ensureAccountCurrent()
        val key = stationKeyForPick(pick) ?: return
        val policy = policyFor(key)
        val queue = CachedQueue(
            accountKey = requestToken.accountKey,
            stationKey = key,
            generatedAtMs = clock(),
            freshTtlMs = policy.freshTtlMs,
            maxStaleMs = policy.maxStaleMs,
            songs = songs.distinctBy { it.videoId },
            reasons = emptyMap(),
        )
        putInMemoryAndPersistAsync(queue, requestToken.accountKey, requestToken.epoch)
    }

    private fun triggerRevalidate(stationKey: String) {
        if (isInRateLimitBackoff()) return
        synchronized(revalidatingJobs) {
            revalidatingJobs[stationKey]?.let { if (it.isActive) return }
            lateinit var job: Job
            job = scope.launch {
                try {
                    refreshSlot(stationKey, force = true)
                } finally {
                    synchronized(revalidatingJobs) {
                        if (revalidatingJobs[stationKey] === job) revalidatingJobs.remove(stationKey)
                    }
                }
            }
            revalidatingJobs[stationKey] = job
        }
    }

    private fun recordExposure(songs: List<Song>) {
        if (songs.isEmpty()) return
        val store = PlaybackFeedbackStore.current() ?: return
        runCatching { store.recordRecommended(songs.map { it.videoId }, clock()) }
    }

    // ---- Generation & refresh -----------------------------------------------

    /**
     * Refreshes one slot (single-flight per slot via [Mutex]). Never overwrites an
     * existing cache with an empty result or during a rate-limit backoff window.
     */
    suspend fun refreshSlot(stationKey: String, force: Boolean = false, maxAgeForFreshCheckMs: Long? = null): Boolean {
        ensureAccountCurrent()
        if (isInRateLimitBackoff()) return false
        val policy = policyFor(stationKey)
        val mutex = slotMutexes.getOrPut(stationKey) { Mutex() }
        return mutex.withLock {
            ensureAccountCurrent()
            if (isInRateLimitBackoff()) {
                false
            } else {
                val requestAccountKey = currentAccountKey
                val requestEpoch = epoch
                val existing = entries[stationKey]
                val freshThreshold = maxAgeForFreshCheckMs ?: policy.freshTtlMs
                if (!force && existing != null && existing.accountKey == requestAccountKey && clock() - existing.generatedAtMs < freshThreshold) {
                    true
                } else {
                    val signalsBefore = rateLimitSignalProvider()
                    val outcome = try {
                        val generated = generator(stationKey)
                        GenerationOutcome.Success(generated.first, generated.second)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        GenerationOutcome.Failure(failure)
                    }
                    when (outcome) {
                        is GenerationOutcome.Failure -> {
                            if (NeteaseRepository.isRateLimitFailure(outcome.error)) enterRateLimitBackoff()
                            false
                        }
                        is GenerationOutcome.Success -> {
                            if (rateLimitSignalProvider() > signalsBefore) {
                                // Even if fallback code swallowed a 405/406/429, treat as rate-limited.
                                enterRateLimitBackoff()
                                false
                            } else if (outcome.songs.isEmpty()) {
                                false
                            } else {
                                val queue = CachedQueue(
                                    accountKey = requestAccountKey,
                                    stationKey = stationKey,
                                    generatedAtMs = clock(),
                                    freshTtlMs = policy.freshTtlMs,
                                    maxStaleMs = policy.maxStaleMs,
                                    songs = outcome.songs.distinctBy { it.videoId },
                                    reasons = outcome.reasons,
                                )
                                val stored = withContext(Dispatchers.IO) {
                                    storeQueueNow(queue, requestAccountKey, requestEpoch)
                                }
                                if (stored) {
                                    consumptionRefillFailedAtMs.remove(stationKey)
                                    recordExposure(queue.songs)
                                }
                                stored
                            }
                        }
                    }
                }
            }
        }
    }

    private sealed interface GenerationOutcome {
        data class Success(val songs: List<Song>, val reasons: Map<String, String>) : GenerationOutcome
        data class Failure(val error: Throwable) : GenerationOutcome
    }

    private suspend fun storeQueue(
        stationKey: String,
        songs: List<Song>,
        reasons: Map<String, String>,
        expectedAccountKey: String,
        expectedEpoch: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        val policy = policyFor(stationKey)
        storeQueueNow(
            CachedQueue(
                accountKey = expectedAccountKey,
                stationKey = stationKey,
                generatedAtMs = clock(),
                freshTtlMs = policy.freshTtlMs,
                maxStaleMs = policy.maxStaleMs,
                songs = songs,
                reasons = reasons,
            ),
            expectedAccountKey,
            expectedEpoch,
        )
    }

    /** Returns false (and writes nothing) if account or epoch moved on while generation ran. */
    private fun storeQueueNow(queue: CachedQueue, expectedAccountKey: String, expectedEpoch: Long): Boolean {
        ensureAccountCurrent()
        val stored = synchronized(entriesLock) {
            if (expectedAccountKey != currentAccountKey || expectedEpoch != epoch || queue.accountKey != currentAccountKey) {
                false
            } else {
                entries = entries + (queue.stationKey to queue)
                true
            }
        }
        if (!stored) return false
        persistToDiskBlocking(expectedAccountKey, expectedEpoch)
        return true
    }

    private fun putInMemoryAndPersistAsync(queue: CachedQueue, expectedAccountKey: String, expectedEpoch: Long) {
        val stored = synchronized(entriesLock) {
            if (expectedAccountKey != currentAccountKey || expectedEpoch != epoch || queue.accountKey != currentAccountKey) {
                false
            } else {
                entries = entries + (queue.stationKey to queue)
                true
            }
        }
        if (stored) scope.launch { persistToDisk() }
    }

    // ---- T1 & T2 batches -----------------------------------------------------

    /** T1 startup/login idle warmup: fills missing or past-fresh slots P0 → P1 → P2. */
    suspend fun prewarmStartup(): Int = runPriorityWarmup(nearExpiry = false)

    /** T2 periodic WorkManager warmup: only missing or remaining fresh life <30min. */
    suspend fun prewarmPeriodic(): Int {
        if (isInRateLimitBackoff()) return 0
        return runPriorityWarmup(nearExpiry = true)
    }

    private suspend fun runPriorityWarmup(nearExpiry: Boolean): Int = coroutineScope {
        val topMoods = topMoodsProvider().take(3).map { "$STATION_MOOD_PREFIX${it.name}" }
        val groups = listOf(
            listOf(STATION_PERSONAL, STATION_DISCOVERY),
            // STATION_QUICK_PICKS is intentionally excluded until Home's Quick Picks
            // list actually consumes it (dead warmup wastes NetEase rate budget).
            listOf(STATION_NEW_RELEASE),
            topMoods,
        )
        val semaphore = Semaphore(PREWARM_CONCURRENCY)
        var totalDone = 0
        var p0Completed = false
        for ((groupIndex, keys) in groups.withIndex()) {
            if (isInRateLimitBackoff()) break
            // Skip P2 (moods) when user is actively switching/playing tracks or in data-saver mode.
            if (groupIndex == 2 && (isPlaybackBusyNow() || runCatching { isDataSaver() }.getOrDefault(false))) continue
            val results = keys.map { key ->
                async {
                    semaphore.withPermit {
                        if (isInRateLimitBackoff()) return@withPermit false
                        val policy = policyFor(key)
                        val maxAge = if (nearExpiry) {
                            (policy.freshTtlMs - NEAR_EXPIRY_REMAINING_MS).coerceAtLeast(0L)
                        } else {
                            null
                        }
                        refreshSlot(key, force = false, maxAgeForFreshCheckMs = maxAge)
                    }
                }
            }.awaitAll()
            totalDone += results.count { it }
            if (groupIndex == 0) p0Completed = true
        }
        if (p0Completed) {
            synchronized(feedbackLock) { lastP0RefreshAtMs = clock() }
        }
        totalDone
    }

    private fun isPlaybackBusyNow(): Boolean = clock() - lastPlaybackTickAtMs < PLAYBACK_BUSY_WINDOW_MS

    // ---- T1 scheduling & T3 triggers -----------------------------------------

    /** Called once Home first-page settles (or times out); waits 1.5s before warming. */
    fun onHomeReadyOrTimeout() {
        ensureAccountCurrent()
        if (startupJob?.isActive == true) return
        startupJob = scope.launch {
            delay(STARTUP_AFTER_HOME_DELAY_MS)
            prewarmStartup()
        }
    }

    fun scheduleStartupWarmup() {
        onHomeReadyOrTimeout()
    }

    /** Production hook from PlaybackFeedbackStore engagement events. */
    fun onFeedbackEngagement(isLike: Boolean) {
        recordEngagementSignal(isLike)
        scope.launch { tryBehavioralRefresh() }
    }

    /** Increments local feedback counters synchronously (deterministic for tests). */
    fun recordEngagementSignal(isLike: Boolean) {
        synchronized(feedbackLock) {
            if (isLike) feedbackLikeSignals++ else feedbackPlaySignals++
        }
    }

    /**
     * T3 feedback threshold: >=5 completes/early-skips or >=3 like changes, and
     * >=20min since last P0 refresh -> silently refreshes Personal and Discovery
     * (never New Release). Returns true when a refresh was triggered.
     */
    suspend fun tryBehavioralRefresh(): Boolean {
        if (isInRateLimitBackoff()) return false
        val due = synchronized(feedbackLock) {
            val thresholdHit = feedbackPlaySignals >= FEEDBACK_PLAY_THRESHOLD || feedbackLikeSignals >= FEEDBACK_LIKE_THRESHOLD
            if (!thresholdHit || behavioralRefreshInFlight || clock() - lastP0RefreshAtMs < FEEDBACK_REFRESH_COOLDOWN_MS) {
                false
            } else {
                behavioralRefreshInFlight = true
                true
            }
        }
        if (!due) return false
        return try {
            // Run sequentially under single-flight mutexes to avoid doubling burst load.
            val personalOk = refreshSlot(STATION_PERSONAL, force = true)
            val discoveryOk = refreshSlot(STATION_DISCOVERY, force = true)
            val succeeded = personalOk || discoveryOk
            if (succeeded) {
                synchronized(feedbackLock) {
                    feedbackPlaySignals = 0
                    feedbackLikeSignals = 0
                    lastP0RefreshAtMs = clock()
                }
                withContext(Dispatchers.IO) { persistToDiskBlocking() }
            }
            // On failure / rate-limit backoff keep accumulated counters and cooldown timestamp
            // so the next engagement signal can retry once conditions recover.
            succeeded
        } finally {
            synchronized(feedbackLock) { behavioralRefreshInFlight = false }
        }
    }

    /** T3 playback consumption progress; triggers next-batch generation at >=60%. */
    fun onConsumptionProgress(stationKey: String, consumedRatio: Float, nowMs: Long = clock()): Job? {
        ensureAccountCurrent()
        val entry = entries[stationKey] ?: return null
        if (entry.accountKey != currentAccountKey) return null
        if (entry.consumedRatio >= CONSUMPTION_TRIGGER_RATIO) return null // already refilled this generation
        if (consumedRatio < CONSUMPTION_TRIGGER_RATIO) {
            synchronized(entriesLock) {
                val latest = entries[stationKey] ?: return null
                if (latest.consumedRatio < CONSUMPTION_TRIGGER_RATIO) {
                    entries = entries + (stationKey to latest.copy(consumedRatio = consumedRatio))
                }
            }
            persistToDiskAsync()
            return null
        }
        // Do not trigger while still inside the 10-minute grace window.
        if (nowMs - entry.generatedAtMs < CONSUMPTION_MIN_AGE_MS) return null
        if (isInRateLimitBackoff()) return null
        // Non-rate-limit failures cool down for 5min so weak/offline networks do
        // not rerun full multi-request generation on every 15s playback tick.
        val failedAt = consumptionRefillFailedAtMs[stationKey]
        if (failedAt != null && clock() - failedAt < CONSUMPTION_RETRY_COOLDOWN_MS) return null
        val refillAccountKey = currentAccountKey
        // Single-flight guard without latching consumedRatio >= 0.6 on failure.
        if (!consumptionRefillInFlight.add(stationKey)) return null
        return scope.launch {
            try {
                val refreshed = refreshSlot(stationKey, force = true)
                if (refreshed) {
                    consumptionRefillFailedAtMs.remove(stationKey)
                } else if (!isInRateLimitBackoff() && refillAccountKey == currentAccountKey) {
                    consumptionRefillFailedAtMs[stationKey] = clock()
                } else {
                    consumptionRefillFailedAtMs.remove(stationKey)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                // Success replaces the entry with a fresh CachedQueue (consumedRatio = 0,
                // new generatedAtMs + grace window). Failure/backoff leaves the old entry
                // below 0.6 and releases the in-flight guard so a later tick can retry.
                consumptionRefillInFlight.remove(stationKey)
            }
        }
    }

    /** T3 player tick hook (called from PlaybackService's existing audio sampler). */
    fun onPlaybackTick(songId: String?, currentIndex: Int, queueSize: Int, nowMs: Long = clock()) {
        if (songId == null || queueSize < 4) return
        val previousTickAt = lastPlaybackTickAtMs
        val previousIndex = lastTickIndex
        lastPlaybackTickAtMs = nowMs
        lastTickIndex = currentIndex
        val key = activeStationKey ?: return
        if (songId !in activeStationIds) {
            // User moved on to a queue we did not start tracking: stop attributing its
            // progress to the old station's consumption ratio.
            activeStationKey = null
            activeStationIds = emptySet()
            return
        }
        if (nowMs - previousTickAt < PLAYBACK_TICK_THROTTLE_MS && currentIndex == previousIndex) return
        val ratio = currentIndex.toFloat() / queueSize.toFloat()
        onConsumptionProgress(key, ratio, nowMs)
    }

    /** Called when a cached/pre-generated station starts playing so T3 can track it. */
    fun onStationQueueStarted(stationKey: String?, songs: List<Song>) {
        activeStationKey = stationKey
        activeStationIds = songs.mapTo(HashSet()) { it.videoId }
        lastTickIndex = -1
        lastPlaybackTickAtMs = 0L
        PlaybackFeedbackStore.current()?.activeMoodName = stationKey?.takeIf { it.startsWith(STATION_MOOD_PREFIX) }
            ?.removePrefix(STATION_MOOD_PREFIX)
    }

    // ---- Disk I/O ------------------------------------------------------------

    private fun persistToDiskBlocking(expectedAccountKey: String? = null, expectedEpoch: Long? = null) {
        if (cacheFile == null) return
        persistToDiskBlockingLocked(expectedAccountKey, expectedEpoch)
    }

    private fun persistToDiskBlockingLocked(expectedAccountKey: String? = null, expectedEpoch: Long? = null) {
        val f = cacheFile ?: return
        synchronized(diskLock) {
            // Snapshot INSIDE diskLock so a slower older write can never serialize an
            // earlier snapshot over a newer one.
            val payload = StoredCacheFile(
                entries = entries.values.filter { it.accountKey == currentAccountKey }.map(StoredQueue::from),
                rateLimitBackoffUntilMs = rateLimitBackoffUntilMs,
                lastP0RefreshAtMs = lastP0RefreshAtMs,
            )
            if (expectedAccountKey != null && (expectedAccountKey != currentAccountKey || expectedEpoch != epoch)) {
                return
            }
            runCatching {
                RecommendationDiskIo.writeAtomic(f, json.encodeToString(StoredCacheFile.serializer(), payload))
            }
        }
    }

    private suspend fun persistToDisk() = withContext(Dispatchers.IO) {
        persistToDiskBlockingLocked()
    }

    private fun persistToDiskAsync() {
        scope.launch { persistToDisk() }
    }

    private fun loadFromDisk() {
        val f = cacheFile ?: return
        val text = RecommendationDiskIo.readOrNull(f) ?: return
        val stored = runCatching { json.decodeFromString(StoredCacheFile.serializer(), text) }.getOrNull() ?: return
        rateLimitBackoffUntilMs = stored.rateLimitBackoffUntilMs
        lastP0RefreshAtMs = stored.lastP0RefreshAtMs
        val now = clock()
        entries = stored.entries.asSequence()
            .filter { it.accountKey == currentAccountKey && it.algorithmVersion == ALGORITHM_VERSION }
            .map { it.toModel() }
            .filter { now - it.generatedAtMs < it.maxStaleMs }
            .associateBy { it.stationKey }
    }

    private fun enterRateLimitBackoff() {
        rateLimitBackoffUntilMs = clock() + RATE_LIMIT_BACKOFF_MS
        scope.launch { persistToDisk() }
    }

    fun flushNow() {
        persistToDiskBlockingLocked()
    }

    companion object {
        const val ALGORITHM_VERSION: Int = 2

        const val STATION_PERSONAL = "personal"
        const val STATION_DISCOVERY = "discovery"
        const val STATION_NEW_RELEASE = "new_release"
        const val STATION_QUICK_PICKS = "quick_picks"
        const val STATION_MOOD_PREFIX = "mood:"

        private const val HOUR_MS = 3_600_000L
        private const val NEAR_EXPIRY_REMAINING_MS = 30L * 60L * 1000L
        private const val DEFAULT_FRESH_TTL_MS = 2L * HOUR_MS
        private const val DEFAULT_MAX_STALE_MS = 12L * HOUR_MS
        private const val PREWARM_CONCURRENCY = 2
        private const val PRIORITY_P0 = 0
        private const val PRIORITY_P1 = 1
        private const val PRIORITY_P2 = 2
        private const val PRIORITY_ON_DEMAND = 3

        private const val STARTUP_AFTER_HOME_DELAY_MS = 1_500L
        const val RATE_LIMIT_BACKOFF_MS: Long = 30L * 60L * 1000L
        const val CONSUMPTION_RETRY_COOLDOWN_MS: Long = 5L * 60L * 1000L
        private const val FEEDBACK_PLAY_THRESHOLD = 5
        private const val FEEDBACK_LIKE_THRESHOLD = 3
        private const val FEEDBACK_REFRESH_COOLDOWN_MS = 20L * 60L * 1000L
        private const val CONSUMPTION_TRIGGER_RATIO = 0.6f
        private const val CONSUMPTION_MIN_AGE_MS = 10L * 60L * 1000L
        private const val PLAYBACK_BUSY_WINDOW_MS = 20_000L
        private const val PLAYBACK_TICK_THROTTLE_MS = 15_000L
        private const val MIN_DISCOVERY_SWR_QUEUE = 12

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        @Volatile
        private var active: RecommendationPrefetcher? = null

        @JvmStatic
        fun current(): RecommendationPrefetcher? = active

        @JvmStatic
        fun init(context: Context): RecommendationPrefetcher {
            active?.let { return it }
            return synchronized(this) {
                active ?: run {
                    val appContext = context.applicationContext
                    val feedbackStore = PlaybackFeedbackStore.init(appContext)
                    val instance = RecommendationPrefetcher(
                        cacheFile = File(appContext.filesDir, "recommendation_cache.json"),
                        accountKeyProvider = { neteaseAccountKey() },
                        generator = { key ->
                            val generated = NeteaseRepository.generateStation(key)
                            generated.songs to generated.reasons
                        },
                        isDataSaver = { isDeviceDataSaver(appContext) },
                    )
                    active = instance
                    NeteaseRepository.feedbackProvider = { feedbackStore.snapshot() }
                    TopPicks.feedbackProvider = { feedbackStore.snapshot() }
                    TopPicks.cachedQueueProvider = { pick -> instance.cachedQueueForPick(pick) }
                    TopPicks.liveQueueContextProvider = { instance.captureAccountToken() }
                    TopPicks.liveQueueListener = { pick, songs, token ->
                        instance.cacheLiveQueueForPick(pick, songs, token)
                    }
                    feedbackStore.onEngagement = { isLike -> instance.onFeedbackEngagement(isLike) }
                    RecommendationPrewarmWorker.schedule(appContext)
                    instance
                }
            }
        }

        /** Maps Top Picks cards to NetEase pre-generation slot keys (non-NetEase mixes return null). */
        fun stationKeyForPick(pick: TopPick): String? {
            val pid = pick.watch?.playlistId
            val mood = pick.mood
            return when {
                pick.kind == TopPickKind.PERSONAL_STATION && pid == "ncm-mix:supermix" -> STATION_PERSONAL
                pick.kind == TopPickKind.DISCOVERY_STATION && pid == "ncm-mix:discover" -> STATION_DISCOVERY
                pick.kind == TopPickKind.NEW_RELEASE_MIX && pid == "ncm-mix:new-release" -> STATION_NEW_RELEASE
                pick.kind == TopPickKind.MOOD && mood != null -> "$STATION_MOOD_PREFIX${mood.name}"
                else -> null
            }
        }

        fun topStationKeys(): List<String> = listOf(STATION_PERSONAL, STATION_DISCOVERY, STATION_NEW_RELEASE)

        internal fun defaultTopMoods(now: LocalDateTime = LocalDateTime.now()): List<TopPickMood> =
            (RecommendationEngine.suitedMoodsForHour(now.hour) +
                RecommendationEngine.suitedMoodsForHour((now.hour + 1) % 24))
                .distinct()
                .take(3)

        private fun neteaseAccountKey(): String = try {
            val state = NeteaseService.gateway().sessions.state.value
            val uid = state.profile?.uid?.takeIf { state.loggedIn && !state.stale && it > 0 }
            if (uid != null) "$uid:${state.revision}" else "anon"
        } catch (_: Throwable) {
            "anon"
        }

        private fun isDeviceDataSaver(context: Context): Boolean = try {
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            // Restrict background data / metered mobile network: treat as strict data-saver for P2.
            cm != null && cm.restrictBackgroundStatus == android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        } catch (_: Throwable) {
            false
        }
    }
}
