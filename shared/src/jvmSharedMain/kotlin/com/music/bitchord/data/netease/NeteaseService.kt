package com.music.bitchord.data.netease

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Process-wide holder for the NetEase client stack, so every repository call shares one session. */
object NeteaseService {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var vault: NeteaseTokenVault = MemoryNeteaseTokenVault()
    @Volatile private var installed: Holder? = null

    private class Holder(val sessions: NeteaseSessionStore, val transport: NeteaseTransport, val gateway: NeteaseGateway)

    /**
     * Installs the persistent (encrypted) vault. Called once from application startup before any
     * repository request; safe to call again with the same vault.
     */
    @Synchronized
    fun install(vault: NeteaseTokenVault): NeteaseGateway {
        if (this.vault !== vault) {
            this.vault = vault
            installed = null
        }
        return gateway()
    }

    @Synchronized
    fun gateway(): NeteaseGateway {
        installed?.let { return it.gateway }
        val sessions = NeteaseSessionStore(vault, scope)
        val transport = NeteaseTransport(sessions)
        return Holder(sessions, transport, NeteaseGateway(transport)).also { installed = it }.gateway
    }

    @Synchronized
    fun sessions(): NeteaseSessionStore = installed?.sessions ?: run { gateway(); installed!!.sessions }
}
