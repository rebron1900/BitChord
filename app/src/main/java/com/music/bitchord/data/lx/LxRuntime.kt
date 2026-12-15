package com.music.bitchord.data.lx

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/** Runs the LX bridge and source script using the app's in-process QuickJS sandbox. */
class LxRuntime(
    context: Context,
    private val http: LxHttpClient = LxHttpClient(),
) : java.io.Closeable {
    private val app = context.applicationContext
    private val lock = Mutex()
    private val connectionLock = Any()
    private var sandbox: LxQuickJsSandbox? = null
    private var closed = false
    private var activeId = ""
    private var initialized: JsonObject? = null
    internal var failureObserver: ((String) -> Unit)? = null

    private val crypto by lazy { app.assets.open("lx/crypto-js.js").bufferedReader().use { it.readText() } }
    private val host by lazy { app.assets.open("lx/host.js").bufferedReader().use { it.readText() } }

    private data class PumpOutcome(val payload: JsonObject, val lastErrorHttpStatus: Int? = null)

    suspend fun inspect(info: LxSourceInfo, script: String): List<LxCapability> = lock.withLock {
        try {
            ensure(info, script)
            lxCapabilities(requireNotNull(initialized))
        } catch (_: TimeoutCancellationException) {
            reset(); currentCoroutineContext().ensureActive()
            throw LxSourceException("落雪音源初始化超时，请重试或更换音源", reason = LxFailureReason.TIMEOUT)
        } catch (cancelled: CancellationException) {
            reset(); throw cancelled
        } catch (failure: Exception) {
            reset(); throw readable(failure)
        }
    }

    suspend fun resolve(
        info: LxSourceInfo,
        script: String,
        data: JsonObject,
        keepAliveOnReject: Boolean = false,
    ): String = lock.withLock {
        try {
            ensure(info, script)
            evaluate("__cm_lx.start($data); 'ok'")
            val outcome = pump(forInitialization = false)
            val answer = outcome.payload
            if (answer["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                val rawMessage = answer["message"]?.jsonPrimitive?.contentOrNull
                runCatching { failureObserver?.invoke(rawMessage.orEmpty().take(256)) }
                val reason = lxClassifyFailureReason(rawMessage, outcome.lastErrorHttpStatus)
                throw LxSourceException("音源未能解析这首歌曲，请重试或切换音源", qualityUnavailable = true, reason = reason)
            }
            val value = answer["value"] as? JsonPrimitive
            if (value?.isString != true || value.content.length > 8192) {
                throw LxSourceException(
                    "音源没有返回有效的播放链接",
                    qualityUnavailable = keepAliveOnReject,
                    reason = lxClassifyFailureReason(null, outcome.lastErrorHttpStatus),
                )
            }
            http.url(value.content).toString()
        } catch (_: TimeoutCancellationException) {
            reset(); currentCoroutineContext().ensureActive()
            throw LxSourceException("落雪音源解析超时，请重试或更换音源", reason = LxFailureReason.TIMEOUT)
        } catch (cancelled: CancellationException) {
            reset(); throw cancelled
        } catch (failure: LxSourceException) {
            if (!(keepAliveOnReject && failure.qualityUnavailable)) reset()
            throw failure
        } catch (failure: Exception) {
            reset(); throw readable(failure)
        }
    }

    private suspend fun ensure(info: LxSourceInfo, script: String) {
        if (activeId == info.id && initialized != null) return
        reset()
        val engine = withTimeout(10_000) { LxQuickJsSandbox.connect(app) }
        synchronized(connectionLock) {
            if (closed) {
                engine.close()
                throw CancellationException("LX runtime closed")
            }
            sandbox = engine
        }
        evaluate(crypto)
        evaluate(host)
        val metadata = buildJsonObject {
            put("name", info.name); put("description", info.description); put("author", info.author)
            put("version", info.version); put("homepage", info.homepage); put("rawScript", script)
        }
        val seed = JsonPrimitive(Base64.getEncoder().encodeToString(ByteArray(65536).also { SecureRandom().nextBytes(it) }))
        evaluate("__cm_lx.setup($metadata,$seed,${SystemClock.elapsedRealtime()}); 'ok'")
        evaluate("try { (new Function(${JsonPrimitive(script)})).call(globalThis); } catch(e) { __cm_lx.fail(e); } 'ok'")
        initialized = pump(forInitialization = true).payload
        lxCapabilities(requireNotNull(initialized))
        activeId = info.id
    }

    /**
     * Flushes the microtask queue into a global and returns its string value.
     * Null means the microtask had not run yet; the caller retries the pump loop.
     */
    private suspend fun readLxState(): String? {
        evaluate(
            "globalThis.__cm_lx_state = undefined; " +
                "Promise.resolve().then(function(){ " +
                "globalThis.__cm_lx_state = __cm_lx.take(${SystemClock.elapsedRealtime()}); " +
                "}).catch(function(e){ globalThis.__cm_lx_state = JSON.stringify({failure:String(e)}); }); 'ok'",
        )
        var value: String? = null
        for (attempt in 0 until 20) {
            val candidate = evaluate(
                "typeof globalThis.__cm_lx_state === 'string' ? globalThis.__cm_lx_state : ''",
            )
            if (candidate.isNotBlank()) {
                value = candidate
                break
            }
            delay(2)
        }
        evaluate("globalThis.__cm_lx_state = undefined; 'ok'")
        return value
    }

    suspend fun closeSafely() = lock.withLock { reset() }

    private suspend fun evaluate(code: String): String = withTimeout(15_000) {
        val engine = synchronized(connectionLock) { sandbox ?: throw CancellationException("LX sandbox closed") }
        engine.evaluate(code)
    }

    private suspend fun pump(forInitialization: Boolean): PumpOutcome = withTimeout(25_000) {
        coroutineScope {
            val pending = mutableMapOf<Int, kotlinx.coroutines.Deferred<JsonObject>>()
            var count = 0
            var lastErrorHttpStatus: Int? = null
            try {
                while (true) {
                    // quickjs-kt's evaluate() does not await a Promise: it returns
                    // "[object Promise]". Run the Promise into a global, then read that
                    // global in a second evaluation (the same pattern QuickJsExecutor uses).
                    val rawState = readLxState()
                    if (rawState == null) {
                        delay(15)
                        continue
                    }
                    val state = Json.parseToJsonElement(rawState).jsonObject
                    if (state["failure"] !is kotlinx.serialization.json.JsonNull && state["failure"] != null) {
                        failureObserver?.invoke(state["failure"]!!.jsonPrimitive.content.take(256))
                        throw LxSourceException(
                            if (forInitialization) "音源脚本初始化失败，可能不兼容或已失效" else "音源脚本执行失败，请重试或切换音源",
                        )
                    }
                    val done = state[if (forInitialization) "initialized" else "answer"] as? JsonObject
                    if (!forInitialization && done != null) {
                        evaluate("__cm_lx.clearPending(); 'ok'")
                        return@coroutineScope PumpOutcome(done, lastErrorHttpStatus)
                    }
                    (state["cancelled"] as? kotlinx.serialization.json.JsonArray).orEmpty().forEach {
                        pending.remove(it.jsonPrimitive.int)?.cancel()
                    }
                    for (item in (state["requests"] as? kotlinx.serialization.json.JsonArray).orEmpty()) {
                        if (++count > 64 || pending.size >= 8) throw LxSourceException("音源发起的请求过多")
                        val request = item.jsonObject
                        val id = request["id"]!!.jsonPrimitive.int
                        require(id > 0 && id !in pending)
                        pending[id] = async(Dispatchers.IO) {
                            try {
                                val op = request["op"]!!.jsonPrimitive.content
                                val response: kotlinx.serialization.json.JsonElement = when (op) {
                                    "http" -> http.execute(request)
                                    "inflate", "deflate" -> JsonPrimitive(compress(op, request["data"]!!.jsonPrimitive.content))
                                    else -> throw LxSourceException("脚本调用了不支持的接口")
                                }
                                buildJsonObject { put("id", id); put("op", op); put("value", response) }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                buildJsonObject { put("id", id); put("error", "Source request failed") }
                            }
                        }
                    }
                    val complete = pending.filterValues { it.isCompleted }.keys.toList()
                    if (complete.isNotEmpty()) {
                        for (id in complete) {
                            val reply = requireNotNull(pending.remove(id)).await()
                            if (reply["op"]?.jsonPrimitive?.contentOrNull == "http") {
                                val code = (reply["value"] as? JsonObject)?.get("statusCode")?.jsonPrimitive?.intOrNull
                                if (code != null && code !in 200..299) lastErrorHttpStatus = code
                            }
                            evaluate("__cm_lx.reply([$reply]); 'ok'")
                        }
                    } else if (forInitialization && done != null && pending.isEmpty()) {
                        return@coroutineScope PumpOutcome(done, lastErrorHttpStatus)
                    } else {
                        delay(15)
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                throw LxSourceException("音源没有完成请求")
            } finally {
                pending.values.forEach { it.cancel() }
            }
        }
    }

    private fun compress(op: String, value: String): String {
        require(value.length <= LX_MAX_RESPONSE_BYTES * 2)
        val input = Base64.getDecoder().decode(value)
        require(input.size <= LX_MAX_RESPONSE_BYTES)
        val output = if (op == "inflate") {
            InflaterInputStream(input.inputStream()).use { lxReadBounded(it, LX_MAX_RESPONSE_BYTES) }
        } else {
            java.io.ByteArrayOutputStream().also { stream ->
                DeflaterOutputStream(stream).use { it.write(input) }
            }.toByteArray()
        }
        require(output.size <= LX_MAX_RESPONSE_BYTES)
        return Base64.getEncoder().encodeToString(output)
    }

    private fun readable(failure: Exception): LxSourceException = if (failure is LxSourceException) failure
        else LxSourceException("落雪音源执行失败或超出运行限制（${failure.javaClass.simpleName}），请重试或更换音源")

    private fun reset() {
        activeId = ""
        initialized = null
        synchronized(connectionLock) { sandbox.also { sandbox = null } }?.close()
    }

    override fun close() {
        val engine = synchronized(connectionLock) {
            closed = true
            sandbox.also { sandbox = null }
        }
        engine?.close()
    }
}
