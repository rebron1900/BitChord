package com.music.bitchord.data.netease

import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide monotonic counter of NetEase 405 / 406 / 429 rejections seen at the
 * transport layer. Counting at transport ensures rate limits are observed even
 * when upper repository fallbacks intentionally swallow individual exceptions.
 */
object NeteaseRateLimitMonitor {
    private val counter = AtomicLong(0L)

    fun record() {
        counter.incrementAndGet()
    }

    fun count(): Long = counter.get()
}
