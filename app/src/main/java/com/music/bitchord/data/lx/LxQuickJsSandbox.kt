package com.music.bitchord.data.lx

import android.content.Context
import com.dokar.quickjs.QuickJs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.Closeable

/**
 * QuickJS sandbox for LX Music scripts, backed by BitChord's existing `quickjs-kt-android`
 * dependency. This replaces CurrentMusicX's native JNI + isolated-service stack so no NDK
 * toolchain is required. Memory and evaluation time are bounded the same way as module scripts.
 */
internal class LxQuickJsSandbox private constructor(private val engine: QuickJs) : Closeable {
    private val mutex = Mutex()

    suspend fun evaluate(code: String): String = mutex.withLock {
        withTimeout(15_000) {
            try {
                engine.evaluate<String>(code)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                throw IllegalStateException(failure.message ?: failure.javaClass.simpleName, failure)
            }
        }
    }

    override fun close() {
        runCatching { engine.close() }
    }

    companion object {
        suspend fun connect(context: Context): LxQuickJsSandbox {
            val engine = QuickJs.create(Dispatchers.Default)
            engine.maxStackSize = 512 * 1024L
            engine.memoryLimit = 64L * 1024 * 1024
            engine.evaluationTimeoutMillis = 15_000L
            return LxQuickJsSandbox(engine)
        }
    }
}
