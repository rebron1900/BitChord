package com.music.bitchord.data.netease

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.util.UUID

/** A NetEase account profile as the gateway reports it. */
@Serializable
data class NeteaseProfile(
    val uid: Long,
    val nickname: String,
    val avatarUrl: String = "",
    val backgroundUrl: String = "",
)

/** Persistence for the encrypted NetEase credential blob. */
interface NeteaseTokenVault {
    fun read(): String?
    fun write(value: String)
}

/** In-memory fallback, used on desktop/JVM tests and before the app installs its encrypted vault. */
class MemoryNeteaseTokenVault : NeteaseTokenVault {
    private var value: String? = null
    override fun read(): String? = value
    override fun write(value: String) { this.value = value }
}

data class NeteaseAccountState(
    val profile: NeteaseProfile? = null,
    val loggedIn: Boolean = false,
    val stale: Boolean = false,
    val revision: Long = 0,
)

class NeteaseException(
    message: String,
    val code: Int? = null,
    val kind: Kind = Kind.UNKNOWN,
) : Exception(message) {
    enum class Kind {
        AUTH_REQUIRED, SESSION_CHANGED, FORBIDDEN, NOT_FOUND, RATE_LIMITED,
        SONG_ALREADY_IN_PLAYLIST, SERVER, PARSE, AUDIO_UNAVAILABLE, UNKNOWN,
    }
}

@Serializable
internal data class NeteaseCredential(
    val cookies: Map<String, String> = emptyMap(),
    val profile: NeteaseProfile? = null,
    val deviceId: String = UUID.randomUUID().toString(),
    val stale: Boolean = false,
) {
    override fun toString() = "NeteaseCredential([redacted])"
}

internal class NeteaseSession(val credential: NeteaseCredential, val revision: Long) {
    override fun toString() = "NeteaseSession(revision=$revision, credentials=[redacted])"
}

/**
 * Device-local NetEase login state. Mirrors CurrentMusicX's NeteaseSessionStore but reads and
 * writes through [NeteaseTokenVault], so the shared module stays free of Android APIs.
 */
class NeteaseSessionStore(
    private val vault: NeteaseTokenVault = MemoryNeteaseTokenVault(),
    scope: CoroutineScope,
) {
    private val mutex = Mutex()
    @Volatile private var current = NeteaseCredential()
    val state = MutableStateFlow(NeteaseAccountState())
    val ready = CompletableDeferred<Unit>()

    init {
        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                var restored = false
                current = try {
                    (vault.read()?.let { NeteaseJson.decodeFromString(NeteaseCredential.serializer(), it) }
                        ?: NeteaseCredential()).also { restored = true }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    NeteaseCredential()
                }
                if (restored) {
                    try {
                        vault.write(NeteaseJson.encodeToString(NeteaseCredential.serializer(), current))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Keep the restored session usable in memory.
                    }
                }
                publish(0)
                ready.complete(Unit)
            }
        }.invokeOnCompletion { error -> if (error != null) ready.completeExceptionally(error) }
    }

    private fun publish(revision: Long) {
        state.value = NeteaseAccountState(
            profile = current.profile,
            loggedIn = !current.cookies["MUSIC_U"].isNullOrBlank(),
            stale = current.stale,
            revision = revision,
        )
    }

    internal suspend fun snapshot(): NeteaseSession {
        ready.await()
        return mutex.withLock { NeteaseSession(current, state.value.revision) }
    }

    internal fun check(expected: NeteaseSession) {
        if (state.value.revision != expected.revision) {
            throw NeteaseException("NetEase session changed", kind = NeteaseException.Kind.SESSION_CHANGED)
        }
    }

    internal suspend fun login(
        cookies: Map<String, String>,
        profile: NeteaseProfile,
        expected: NeteaseSession,
        beforeCommit: () -> Unit = {},
    ) {
        require(!cookies["MUSIC_U"].isNullOrBlank() && profile.uid > 0)
        ready.await()
        withContext(Dispatchers.IO) {
            mutex.withLock {
                check(expected)
                beforeCommit()
                val record = NeteaseCredential(cookies, profile, current.deviceId)
                vault.write(NeteaseJson.encodeToString(NeteaseCredential.serializer(), record))
                current = record
                publish(state.value.revision + 1)
            }
        }
    }

    internal suspend fun updateCookies(cookies: Map<String, String>, expected: NeteaseSession) {
        if (cookies.isEmpty()) return
        withContext(Dispatchers.IO) {
            mutex.withLock {
                check(expected)
                val merged = current.cookies + cookies.filterValues { it.isNotBlank() }
                if (merged == current.cookies) return@withLock
                val record = NeteaseCredential(merged, current.profile, current.deviceId, current.stale)
                vault.write(NeteaseJson.encodeToString(NeteaseCredential.serializer(), record))
                val authChanged = current.cookies["MUSIC_U"] != merged["MUSIC_U"]
                current = record
                publish(state.value.revision + if (authChanged) 1 else 0)
            }
        }
    }

    internal suspend fun markStale(expected: NeteaseSession) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                check(expected)
                if (current.stale || !state.value.loggedIn) return@withLock
                val record = NeteaseCredential(current.cookies, current.profile, current.deviceId, stale = true)
                vault.write(NeteaseJson.encodeToString(NeteaseCredential.serializer(), record))
                current = record
                publish(state.value.revision + 1)
            }
        }
    }

    suspend fun clear() {
        ready.await()
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val record = NeteaseCredential(deviceId = current.deviceId)
                vault.write(NeteaseJson.encodeToString(NeteaseCredential.serializer(), record))
                current = record
                publish(state.value.revision + 1)
            }
        }
    }

    /** Parses a raw `Cookie` header (at least `MUSIC_U=...`) for the paste-cookie login path. */
    suspend fun importCookies(rawCookie: String) {
        val cookies = parseCookies(rawCookie)
        val expected = snapshot()
        withContext(Dispatchers.IO) {
            mutex.withLock {
                check(expected)
                val record = NeteaseCredential(cookies, current.profile, current.deviceId)
                vault.write(NeteaseJson.encodeToString(NeteaseCredential.serializer(), record))
                current = record
                publish(state.value.revision + 1)
            }
        }
    }

    companion object {
        internal fun parseCookies(rawCookie: String): Map<String, String> {
            val cleaned = rawCookie.replace("\r", "").replace("\n", "")
                .trim().removePrefix("Cookie:").removePrefix("cookie:")
            val cookies = cleaned.split(';')
                .mapNotNull { part ->
                    val index = part.indexOf('=')
                    if (index <= 0) null else part.substring(0, index).trim() to part.substring(index + 1).trim()
                }
                .filter { (name, value) -> name.isNotBlank() && value.isNotBlank() }
                .toMap()
            require(!cookies["MUSIC_U"].isNullOrBlank()) { "Cookie 中缺少 MUSIC_U" }
            return cookies
        }
    }
}
