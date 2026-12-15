package com.music.bitchord.data.lx

import org.junit.Assert.assertEquals
import org.junit.Test

class LxSourceTest {
    private fun source(
        id: String,
        enabled: Boolean = true,
        resolveMs: Long? = null,
        failedAtMs: Long = 0,
        measuredAtMs: Long = 0,
    ) = LxStoredSource(
        info = LxSourceInfo(id = id, name = id, enabled = enabled),
        script = "// script",
        performance = LxSourcePerformance(resolveMs, measuredAtMs, failedAtMs),
    )

    @Test
    fun selectedAndListOrderBeatHistoricalSpeed() {
        val now = 10_000L
        val sources = listOf(
            source("slow", resolveMs = 900, measuredAtMs = now - 100),
            source("fast", resolveMs = 50, measuredAtMs = now - 100),
            source("cooling", failedAtMs = now - 1_000),
            source("disabled", enabled = false),
        )
        val ordered = lxOrderedSources(sources, selected = "fast", now = now)
        assertEquals(listOf("fast", "slow", "cooling"), ordered.map { it.info.id })

        val withoutSelected = lxOrderedSources(sources, selected = null, now = now)
        assertEquals(listOf("slow", "fast", "cooling"), withoutSelected.map { it.info.id })
    }

    @Test
    fun rawLinksWithSpacesAndUnicodeAreEncoded() {
        val client = LxHttpClient()
        val parsed = client.url("https://example.com/sources/安妮 独家 v7.01.js?name=洛雪 音源")
        assertEquals("example.com", parsed.host)
        assertEquals("/sources/%E5%AE%89%E5%A6%AE%20%E7%8B%AC%E5%AE%B6%20v7.01.js", parsed.encodedPath)
        assertEquals("洛雪 音源", parsed.queryParameter("name"))
    }
}
