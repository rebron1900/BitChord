package com.music.bitchord.auth

import com.music.bitchord.data.netease.NeteaseArtistCacheVault
import com.music.bitchord.data.netease.NeteaseTokenVault

/** Stores the NetEase session blob in AuthStore's encrypted preferences. */
class NeteaseVault(private val store: AuthStore) : NeteaseTokenVault {
    override fun read(): String? = store.neteaseCredential
    override fun write(value: String) { store.neteaseCredential = value }
}

/** Stores the followed-artist cache in AuthStore's encrypted preferences. */
class NeteaseArtistVault(private val store: AuthStore) : NeteaseArtistCacheVault {
    override fun read(): String? = store.neteaseArtistCache
    override fun write(value: String) { store.neteaseArtistCache = value }
}
