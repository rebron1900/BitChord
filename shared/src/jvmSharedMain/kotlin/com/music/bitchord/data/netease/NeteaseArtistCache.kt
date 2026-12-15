package com.music.bitchord.data.netease

import com.music.bitchord.data.model.ShelfItem
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/** One artist the signed-in NetEase account follows, cached for instant page/library state. */
@Serializable
data class CachedArtistSubscription(
    val id: Long,
    val name: String = "",
    val thumbnailUrl: String? = null,
)

/** Local persistence for followed-artist metadata; the NetEase account stays authoritative. */
interface NeteaseArtistCacheVault {
    fun read(): String?
    fun write(value: String)
}

class MemoryNeteaseArtistCacheVault : NeteaseArtistCacheVault {
    private var value: String? = null
    override fun read(): String? = value
    override fun write(value: String) { this.value = value }
}

@Serializable
private data class CachedArtistFile(
    val accounts: Map<String, List<CachedArtistSubscription>> = emptyMap(),
)

/**
 * Account-scoped cache of followed NetEase artists.
 *
 * NetEase's subscription endpoints are the source of truth; this cache keeps the artist page and
 * library shelf showing the last known state when the subscription list cannot be refreshed, and
 * survives process death through the installed vault.
 */
object NeteaseArtistCache {
    @Volatile private var vault: NeteaseArtistCacheVault = MemoryNeteaseArtistCacheVault()
    private var accounts: MutableMap<Long, LinkedHashMap<Long, CachedArtistSubscription>> = mutableMapOf()
    // Recently opened artist pages, so a follow made before a library refresh still has a name.
    private val known: MutableMap<Long, MutableMap<Long, CachedArtistSubscription>> = mutableMapOf()

    @Synchronized
    fun install(newVault: NeteaseArtistCacheVault) {
        if (vault === newVault) return
        vault = newVault
        known.clear()
        load()
    }

    private fun load() {
        val raw = runCatching { vault.read() }.getOrNull()
        val file = raw?.let {
            runCatching { NeteaseJson.decodeFromString<CachedArtistFile>(it) }.getOrNull()
        } ?: CachedArtistFile()
        val loaded = linkedMapOf<Long, LinkedHashMap<Long, CachedArtistSubscription>>()
        file.accounts.forEach { (key, list) ->
            key.toLongOrNull()?.let { uid ->
                loaded[uid] = list.associateByTo(linkedMapOf()) { it.id }
            }
        }
        accounts = loaded
    }

    private fun save() {
        val file = CachedArtistFile(
            accounts = accounts.mapValues { (_, items) -> items.values.toList() }
                .mapKeys { (uid, _) -> uid.toString() },
        )
        runCatching { vault.write(NeteaseJson.encodeToString(file)) }
    }

    @Synchronized
    fun items(uid: Long): List<CachedArtistSubscription> = accounts[uid]?.values?.toList().orEmpty()

    @Synchronized
    fun isSubscribed(uid: Long, artistId: Long): Boolean = accounts[uid]?.containsKey(artistId) == true

    @Synchronized
    fun replaceAll(uid: Long, items: List<CachedArtistSubscription>) {
        items.forEach { item -> known.getOrPut(uid) { mutableMapOf() }[item.id] = item }
        accounts[uid] = items.associateByTo(linkedMapOf()) { it.id }
        save()
    }

    @Synchronized
    fun setSubscribed(uid: Long, artistId: Long, subscribed: Boolean) {
        if (subscribed) {
            val map = accounts.getOrPut(uid) { linkedMapOf() }
            if (artistId !in map) {
                map[artistId] = known[uid]?.get(artistId) ?: CachedArtistSubscription(artistId)
            }
        } else {
            accounts[uid]?.remove(artistId) ?: return
        }
        save()
    }

    /** Remembers an opened artist page and keeps a followed artist's name/art up to date. */
    @Synchronized
    fun rememberArtist(uid: Long, artistId: Long, name: String, thumbnailUrl: String?) {
        val currentKnown = known.getOrPut(uid) { mutableMapOf() }[artistId] ?: CachedArtistSubscription(artistId)
        val nextKnown = currentKnown.copy(
            name = name.ifBlank { currentKnown.name },
            thumbnailUrl = thumbnailUrl ?: currentKnown.thumbnailUrl,
        )
        known[uid]?.put(artistId, nextKnown)

        val map = accounts[uid] ?: return
        val current = map[artistId] ?: return
        val next = current.copy(
            name = nextKnown.name.ifBlank { current.name },
            thumbnailUrl = nextKnown.thumbnailUrl ?: current.thumbnailUrl,
        )
        if (next == current) return
        map[artistId] = next
        save()
    }

}

fun CachedArtistSubscription.toShelfItem(): ShelfItem = ShelfItem(
    title = name.ifBlank { "歌手" },
    subtitle = "歌手",
    thumbnailUrl = thumbnailUrl,
    videoId = null,
    browseId = NeteaseParsing.ARTIST_PREFIX + id,
)
