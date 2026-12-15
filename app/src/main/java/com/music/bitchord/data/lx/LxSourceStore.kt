package com.music.bitchord.data.lx

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import com.music.bitchord.auth.EncryptedPrefs
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.StreamRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

data class LxSourceHealth(
    val status: LxAvailability = LxAvailability.UNKNOWN,
    val checkedAtMs: Long = 0,
    val message: String? = null,
) {
    fun fresh(now: Long): Boolean = status !in setOf(LxAvailability.UNKNOWN, LxAvailability.CHECKING) &&
        now >= checkedAtMs && now - checkedAtMs < (if (status == LxAvailability.AVAILABLE) 600_000 else 60_000)
}

/** Imported LX Music scripts, persisted in encrypted preferences and kept out of backups. */
class LxSourceStore(
    private val context: Context,
    private val scope: CoroutineScope,
    private val runtime: LxRuntime = LxRuntime(context),
    private val http: LxHttpClient = LxHttpClient(),
) : java.io.Closeable {
    private val prefs: SharedPreferences =
        EncryptedPrefs.open(context, "bitchord_lx_sources", "bitchord_lx_sources_plain")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = ListSerializer(LxStoredSource.serializer())
    private val lock = Mutex()
    private val probeLock = Mutex()
    private val resolveLock = Mutex()

    private var entries: List<LxStoredSource> = emptyList()
    private val _state = MutableStateFlow<List<LxSourceInfo>>(emptyList())
    val state = _state.asStateFlow()
    private val _health = MutableStateFlow<Map<String, LxSourceHealth>>(emptyMap())
    val health = _health.asStateFlow()
    private val _selectedId = MutableStateFlow<String?>(null)
    val selectedId = _selectedId.asStateFlow()
    private val _performance = MutableStateFlow<Map<String, LxSourcePerformance>>(emptyMap())
    val performance = _performance.asStateFlow()
    val ready = CompletableDeferred<Unit>()

    init {
        scope.launch(Dispatchers.IO) {
            try {
                loadLibrary()
                ready.complete(Unit)
            } catch (cancelled: CancellationException) {
                ready.cancel(cancelled)
                throw cancelled
            } catch (error: Exception) {
                ready.completeExceptionally(error)
            }
        }
    }

    private fun loadLibrary() {
        val loaded = runCatching {
            prefs.getString(KEY_SOURCES, null)?.let { raw ->
                json.decodeFromString(serializer, raw)
            }.orEmpty()
                .filter {
                    it.script.toByteArray().size <= LX_MAX_SCRIPT_BYTES &&
                        runCatching { lxScriptInfo(it.script).id == it.info.id }.getOrDefault(false)
                }
                .take(MAX_SOURCES)
                .map { source ->
                    source.copy(info = source.info.copy(
                        capabilities = source.info.capabilities.filter { cap -> cap.qualities.isNotEmpty() },
                    ))
                }
        }.getOrDefault(emptyList())
        entries = loaded
        _state.value = entries.map { it.info }
        _performance.value = entries.associate { it.info.id to it.performance }
        _selectedId.value = prefs.getString(KEY_SELECTED, null)
            ?.takeIf { id -> entries.any { it.info.id == id } }
            ?: entries.firstOrNull()?.info?.id
    }

    suspend fun importFile(uri: Uri): LxSourceInfo = withContext(Dispatchers.IO) {
        require(uri.scheme == "content") { "请选择系统文件选择器中的音源脚本" }
        val script = context.contentResolver.openInputStream(uri)
            ?.use { lxReadBounded(it, LX_MAX_SCRIPT_BYTES).toString(Charsets.UTF_8) }
            ?: throw LxSourceException("无法读取音源文件")
        importScript(script)
    }

    suspend fun importUrl(value: String): LxSourceInfo = withContext(Dispatchers.IO) {
        val url = value.trim()
        val script = http.download(url)
        importScript(script, url)
    }

    suspend fun importScript(script: String, origin: String = ""): LxSourceInfo = withContext(Dispatchers.IO) {
        ready.await()
        lock.withLock {
            val info = lxScriptInfo(script.removePrefix("\uFEFF"), origin)
            entries.firstOrNull { it.info.id == info.id }?.let { return@withLock it.info }
            require(
                entries.size < MAX_SOURCES &&
                    entries.sumOf { it.script.toByteArray().size } + script.toByteArray().size <= 8 * LX_MAX_SCRIPT_BYTES,
            ) { "音源数量或总大小已达上限，请先移除不使用的音源" }
            save(entries + LxStoredSource(info, script.removePrefix("\uFEFF")))
            if (_selectedId.value == null) selectLocked(info.id)
            info
        }
    }

    suspend fun remove(id: String) {
        ready.await()
        withContext(Dispatchers.IO) {
            lock.withLock {
                save(entries.filterNot { it.info.id == id })
                if (_selectedId.value == id) {
                    val next = entries.firstOrNull()?.info?.id
                    if (next != null) selectLocked(next) else {
                        _selectedId.value = null
                        prefs.edit().remove(KEY_SELECTED).apply()
                    }
                }
            }
        }
        runtime.closeSafely()
        _health.update { it - id }
    }

    suspend fun select(id: String) {
        ready.await()
        lock.withLock { selectLocked(id) }
    }

    /** Enables or disables one script without deleting it. */
    suspend fun setEnabled(id: String, enabled: Boolean) {
        ready.await()
        withContext(Dispatchers.IO) {
            lock.withLock {
                val exists = entries.any { it.info.id == id }
                require(exists) { "音源不存在" }
                save(entries.map { source ->
                    if (source.info.id == id) source.copy(info = source.info.copy(enabled = enabled)) else source
                })
            }
        }
    }

    /** Moves a script one place in the user's rotation order (-1 up, +1 down). */
    suspend fun move(id: String, delta: Int) {
        if (delta == 0) return
        ready.await()
        withContext(Dispatchers.IO) {
            lock.withLock {
                val from = entries.indexOfFirst { it.info.id == id }
                require(from >= 0) { "音源不存在" }
                val to = (from + delta).coerceIn(0, entries.lastIndex)
                if (from == to) return@withLock
                val reordered = entries.toMutableList()
                val moved = reordered.removeAt(from)
                reordered.add(to, moved)
                save(reordered)
            }
        }
    }

    /** Runs the availability probe for every imported script, one after another. */
    suspend fun checkAllAvailability(): Map<String, LxSourceHealth> {
        ready.await()
        val ids = entries.map { it.info.id }
        val result = linkedMapOf<String, LxSourceHealth>()
        for (id in ids) result[id] = checkAvailability(id)
        return result
    }

    private fun selectLocked(id: String) {
        require(entries.any { it.info.id == id }) { "音源不存在" }
        _selectedId.value = id
        prefs.edit().putString(KEY_SELECTED, id).apply()
    }

    suspend fun checkAvailability(id: String): LxSourceHealth {
        ready.await()
        val previous = _health.value[id] ?: LxSourceHealth()
        if (_state.value.none { it.id == id } || previous.fresh(SystemClock.elapsedRealtime())) return previous
        return probeLock.withLock {
            val now = SystemClock.elapsedRealtime()
            val latest = _health.value[id] ?: LxSourceHealth()
            if (latest.fresh(now)) return@withLock latest
            _health.update { it + (id to latest.copy(status = LxAvailability.CHECKING)) }
            val result = try {
                probe(id)
            } catch (cancelled: CancellationException) {
                _health.update { it - id }
                throw cancelled
            }
            if (_state.value.any { it.id == id }) _health.update { it + (id to result) }
            result
        }
    }

    private suspend fun probe(id: String): LxSourceHealth {
        fun result(status: LxAvailability, message: String) =
            LxSourceHealth(status, SystemClock.elapsedRealtime(), message)
        return try {
            withTimeout(60_000) {
                val stored = lock.withLock { entries.firstOrNull { it.info.id == id } }
                    ?: return@withTimeout LxSourceHealth()
                val selected = refreshCapabilities(stored)
                if (selected.info.qualities.isEmpty()) {
                    return@withTimeout result(LxAvailability.UNAVAILABLE, "此音源未声明网易云播放接口")
                }
                val audio = resolveLock.withLock {
                    resolveSource(lxProbeSong(), StreamRequest.Best, selected)
                }
                val status = http.probeAudio(audio.url)
                val message = when (status) {
                    LxAvailability.AVAILABLE -> "已解析并读取到音频数据"
                    LxAvailability.LIMITED -> "音频地址返回限流响应"
                    LxAvailability.TIMEOUT -> "音频地址响应超时"
                    else -> "返回的音频地址不可用或不是音频数据"
                }
                result(status, message)
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            result(LxAvailability.TIMEOUT, "检测超时")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: java.net.SocketTimeoutException) {
            result(LxAvailability.TIMEOUT, "网络响应超时")
        } catch (error: LxSourceException) {
            if (error.reason == LxFailureReason.TIMEOUT) result(LxAvailability.TIMEOUT, error.message ?: "检测超时")
            else result(LxAvailability.UNAVAILABLE, error.message ?: "音源检测失败")
        } catch (_: Exception) {
            result(LxAvailability.UNAVAILABLE, "音源解析或网络连接失败")
        }
    }

    suspend fun resolve(
        song: Song,
        request: StreamRequest,
        id: String? = null,
        excludeIds: Set<String> = emptySet(),
    ): LxResolvedStream {
        ready.await()
        val selectedId = id ?: _selectedId.value
        return resolveLock.withLock {
            val candidates = lock.withLock {
                lxOrderedSources(entries, selectedId)
            }.filterNot { it.info.id in excludeIds }
            if (candidates.isEmpty()) {
                throw LxSourceException("没有启用的落雪音源，请在音源设置中启用或导入")
            }
            lxTrySources(candidates) { candidate ->
                val current = refreshCapabilities(candidate)
                if (current.info.qualities.isEmpty()) {
                    throw LxSourceException("此音源未声明网易云播放接口，请切换音源")
                }
                val started = SystemClock.elapsedRealtime()
                try {
                    val audio = resolveSource(song, request, current)
                    val elapsed = SystemClock.elapsedRealtime() - started
                    recordPerformance(current.info.id, elapsed)
                    audio.copy(resolveTimeMs = elapsed)
                } catch (error: LxSourceException) {
                    recordPerformance(current.info.id, null)
                    throw error
                }
            }
        }
    }

    private suspend fun resolveSource(song: Song, request: StreamRequest, source: LxStoredSource): LxResolvedStream {
        val trackRequest = lxTrackRequest(song, request, source.info.capabilities)
        val url = runtime.resolve(source.info, source.script, trackRequest.data)
        return LxResolvedStream(url, trackRequest.quality, source.info.id)
    }

    internal suspend fun inspectCapabilities(id: String): LxSourceInfo {
        ready.await()
        val stored = lock.withLock {
            entries.firstOrNull { it.info.id == id } ?: throw LxSourceException("请选择落雪音源")
        }
        return resolveLock.withLock { refreshCapabilities(stored).info }
    }

    private suspend fun refreshCapabilities(source: LxStoredSource): LxStoredSource {
        val id = source.info.id
        lock.withLock {
            val latest = entries.firstOrNull { it.info.id == id } ?: throw LxSourceException("该音源已移除")
            if (latest.capabilitiesChecked && latest.info.capabilityVersion >= LX_CAPABILITY_VERSION) return latest
        }
        val capabilities = runtime.inspect(source.info, source.script)
        return lock.withLock {
            val latest = entries.firstOrNull { it.info.id == id } ?: throw LxSourceException("该音源已移除")
            if (latest.capabilitiesChecked && latest.info.capabilityVersion >= LX_CAPABILITY_VERSION) return@withLock latest
            val updated = latest.copy(
                info = latest.info.copy(capabilities = capabilities, capabilityVersion = LX_CAPABILITY_VERSION),
                capabilitiesChecked = true,
            )
            save(entries.map { if (it.info.id == id) updated else it })
            updated
        }
    }

    private suspend fun recordPerformance(id: String, elapsedMs: Long?) = withContext(Dispatchers.IO) {
        lock.withLock {
            val source = entries.firstOrNull { it.info.id == id } ?: return@withLock
            val now = System.currentTimeMillis()
            val performance = if (elapsedMs == null) LxSourcePerformance(failedAtMs = now)
            else LxSourcePerformance(elapsedMs.coerceAtLeast(0), now)
            val updated = entries.map { if (it.info.id == id) source.copy(performance = performance) else it }
            runCatching { save(updated) }
        }
    }

    private fun save(value: List<LxStoredSource>) {
        prefs.edit().putString(KEY_SOURCES, json.encodeToString(serializer, value)).apply()
        entries = value
        _state.value = value.map { it.info }
        _performance.value = value.associate { it.info.id to it.performance }
    }

    override fun close() = runtime.close()

    companion object {
        private const val KEY_SOURCES = "lx_sources"
        private const val KEY_SELECTED = "lx_selected"
        private const val MAX_SOURCES = 12

        internal fun lxProbeSong(): Song = Song(
            videoId = "2135426631",
            title = "5:20AM",
            artist = "刀酱",
            thumbnailUrl = null,
            durationText = "2:22",
        )
    }
}

internal fun lxOrderedSources(
    sources: List<LxStoredSource>,
    selected: String?,
    now: Long = System.currentTimeMillis(),
): List<LxStoredSource> {
    return sources.mapIndexed { index, source -> index to source }
        .filter { it.second.info.enabled }
        .sortedWith(
            compareBy<Pair<Int, LxStoredSource>> { it.second.performance.coolingDown(now) }
                .thenBy { if (it.second.info.id == selected) 0 else 1 }
                .thenBy { it.first },
        )
        .map { it.second }
}

/** Process-wide owner of the imported LX source library. */
object LxSources {
    @Volatile private var store: LxSourceStore? = null

    fun init(context: Context): LxSourceStore {
        store?.let { return it }
        synchronized(this) {
            store?.let { return it }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val created = LxSourceStore(context.applicationContext, scope)
            store = created
            return created
        }
    }

    fun storeOrNull(): LxSourceStore? = store

    fun requireStore(): LxSourceStore = store ?: error("LxSources not initialized")
}
