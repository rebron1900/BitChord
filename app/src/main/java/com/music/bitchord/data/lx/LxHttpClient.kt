package com.music.bitchord.data.lx

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class LxAvailability { UNKNOWN, CHECKING, AVAILABLE, UNAVAILABLE, LIMITED, TIMEOUT }

/** A script never receives BitChord's NetEase cookies or any authenticated app client. */
class LxHttpClient(private val allowPrivateForTests: Boolean = false) {
    private val client = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname).also { addresses ->
                if (!allowPrivateForTests && addresses.any(::isPrivate)) throw IOException("音源不能访问本机或局域网地址")
            }
        }).build()

    internal fun url(value: String): HttpUrl {
        val trimmed = value.trim()
        val url = trimmed.toHttpUrlOrNull()
            ?: encodeRawUrl(trimmed).toHttpUrlOrNull()
            ?: throw LxSourceException("音源地址必须是 HTTP 或 HTTPS 链接")
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.toString().length > 8192) {
            throw LxSourceException("音源地址无效")
        }
        if (!allowPrivateForTests && (
                url.host.equals("localhost", true) || url.host.endsWith(".localhost", true) ||
                    url.host.endsWith(".local", true) || isNumericPrivate(url.host)
                )
        ) throw LxSourceException("音源不能访问本机或局域网地址")
        return url
    }

    /**
     * Raw links pasted from file hosts often contain spaces or Chinese characters.
     * OkHttp's HttpUrl parser rejects those outright, so percent-encode only the
     * characters that are not legal in a URI while preserving existing %XX escapes.
     */
    private fun encodeRawUrl(raw: String): String {
        val builder = StringBuilder(raw.length + 16)
        var index = 0
        while (index < raw.length) {
            val ch = raw[index]
            val codePoint = raw.codePointAt(index)
            val chars = Character.charCount(codePoint)
            when {
                ch == '%' -> {
                    val hex = index + 2 < raw.length &&
                        raw[index + 1].isHexDigit() && raw[index + 2].isHexDigit()
                    if (hex) {
                        builder.append(raw, index, index + 3)
                        index += 3
                        continue
                    }
                    builder.append("%25")
                }
                codePoint == ' '.code -> builder.append("%20")
                codePoint < 0x21 || codePoint >= 0x7F ||
                    ch in "<>\"{}|^\u0060" -> {
                    String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).forEach { byte ->
                        val v = byte.toInt() and 0xFF
                        builder.append('%')
                        builder.append(HEX[v ushr 4])
                        builder.append(HEX[v and 0x0F])
                    }
                }
                else -> builder.appendCodePoint(codePoint)
            }
            index += chars
        }
        return builder.toString()
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    suspend fun download(value: String): String {
        val response = exchange(
            Request.Builder().url(url(value)).header("Accept", "text/javascript,text/plain,*/*").build(),
            LX_MAX_SCRIPT_BYTES,
        )
        if (response.code !in 200..299) throw LxSourceException("下载音源失败（HTTP ${response.code}）")
        return response.text.removePrefix("\uFEFF")
    }

    internal suspend fun probeAudio(value: String): LxAvailability {
        val result = exchange(
            Request.Builder().url(url(value)).header("Range", "bytes=0-4095").build(),
            4096, 12000, prefixOnly = true,
        )
        return when (result.code) {
            429 -> LxAvailability.LIMITED
            408, 504 -> LxAvailability.TIMEOUT
            200, 206 -> if (lxAudioPrefix(result.bytes)) LxAvailability.AVAILABLE else LxAvailability.UNAVAILABLE
            else -> LxAvailability.UNAVAILABLE
        }
    }

    private fun jsonText(value: JsonElement?): String =
        if (value is JsonPrimitive && value.isString) value.content else value?.toString().orEmpty()

    internal suspend fun execute(input: JsonObject): JsonObject {
        val options = input["options"] as? JsonObject ?: JsonObject(emptyMap())
        val builder = Request.Builder().url(url(jsonText(input["url"])))
        val headers = options["headers"] as? JsonObject
        require((headers?.size ?: 0) <= 64) { "音源请求头过多" }
        headers?.forEach { (key, value) -> builder.header(key, jsonText(value)) }
        builder.header(
            "User-Agent",
            headers?.entries?.firstOrNull { it.key.equals("User-Agent", true) }?.value?.let(::jsonText)
                ?.takeIf { it.isNotBlank() } ?: "BitChord-LX/2.0.0",
        )
        val method = (options["method"] as? JsonPrimitive)?.contentOrNull?.uppercase(Locale.ROOT) ?: "GET"
        require(method in setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")) { "不支持的音源请求方法" }
        val raw = options["body"]
        val form = options["form"] as? JsonObject
        val formData = options["formData"] as? JsonObject
        val body = when {
            raw != null && raw !is JsonNull -> {
                val text = if (raw is JsonPrimitive && raw.isString) raw.content else raw.toString()
                require(text.toByteArray().size <= LX_MAX_RESPONSE_BYTES)
                text.toRequestBody(
                    headers?.entries?.firstOrNull { it.key.equals("Content-Type", true) }?.value
                        ?.let(::jsonText)?.toMediaTypeOrNull()
                        ?: if (raw is JsonObject || raw is JsonArray) "application/json; charset=utf-8".toMediaTypeOrNull() else null,
                )
            }
            form != null -> FormBody.Builder().apply {
                form.forEach { (k, v) -> add(k, jsonText(v)) }
            }.build()
            formData != null -> MultipartBody.Builder().setType(MultipartBody.FORM).apply {
                formData.forEach { (k, v) -> addFormDataPart(k, jsonText(v)) }
            }.build()
            method in setOf("POST", "PUT", "PATCH") -> ByteArray(0).toRequestBody()
            else -> null
        }
        require(body == null || method !in setOf("GET", "HEAD")) { "GET 请求不能携带请求体" }
        builder.method(method, body)
        val requestedTimeout = (options["timeout"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
            ?.coerceIn(100, 20000) ?: 20000
        val response = exchange(builder.build(), LX_MAX_RESPONSE_BYTES, requestedTimeout)
        val parsed = runCatching { Json.parseToJsonElement(response.text) }.getOrElse { JsonPrimitive(response.text) }
        return buildLxJsonObject {
            put("statusCode", response.code)
            put("statusMessage", response.message)
            put("headers", buildLxJsonObject {
                response.headers.names().forEach { name -> put(name, response.headers[name].orEmpty()) }
            })
            put("body", parsed)
            put("raw", java.util.Base64.getEncoder().encodeToString(response.bytes))
            put("bytes", response.bytes.size)
        }
    }

    private data class Result(val code: Int, val message: String, val headers: Headers, val bytes: ByteArray) {
        val text get() = bytes.toString(Charsets.UTF_8)
    }

    private suspend fun exchange(initial: Request, limit: Int, timeout: Long = 20000, prefixOnly: Boolean = false): Result {
        var request = initial
        repeat(6) { hop ->
            val response = suspendCancellableCoroutine<Result> { continuation ->
                val call = client.newBuilder().callTimeout(timeout, TimeUnit.MILLISECONDS).build().newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: IOException) {
                        if (!continuation.isCancelled) continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: okhttp3.Call, response: Response) {
                        try {
                            val result = response.use {
                                val redirect = response.code in setOf(301, 302, 303, 307, 308) && response.header("Location") != null
                                val body = response.body
                                val bytes = if (redirect || body == null) byteArrayOf() else {
                                    if (!prefixOnly && body.contentLength() > limit) throw LxSourceException("音源响应过大")
                                    body.byteStream().use { stream ->
                                        if (!prefixOnly) lxReadBounded(stream, limit) else {
                                            val buffer = ByteArray(limit)
                                            var count = 0
                                            while (count < limit) {
                                                val read = stream.read(buffer, count, limit - count)
                                                if (read < 0) break
                                                count += read
                                            }
                                            buffer.copyOf(count)
                                        }
                                    }
                                }
                                Result(response.code, response.message, response.headers, bytes)
                            }
                            continuation.resume(result)
                        } catch (failure: Exception) {
                            if (!continuation.isCancelled) continuation.resumeWithException(failure)
                        }
                    }
                })
            }
            val target = response.headers["Location"]
            if (response.code in setOf(301, 302, 303, 307, 308) && target != null) {
                if (hop == 5) throw LxSourceException("音源重定向次数过多")
                val next = url(request.url.resolve(target)?.toString() ?: throw LxSourceException("音源重定向地址无效"))
                val builder = request.newBuilder().url(next)
                val sameOrigin = next.host == request.url.host && next.scheme == request.url.scheme && next.port == request.url.port
                val secureUpgrade = request.url.scheme == "http" && next.scheme == "https" &&
                    next.host == request.url.host && request.url.port == 80 && next.port == 443
                if (!sameOrigin && !secureUpgrade) {
                    builder.removeHeader("Authorization")
                    builder.removeHeader("Cookie")
                    builder.removeHeader("Proxy-Authorization")
                }
                if (response.code == 303 || (response.code in setOf(301, 302) && request.method == "POST")) {
                    builder.method("GET", null)
                }
                request = builder.build()
            } else {
                return response
            }
        }
        throw LxSourceException("音源请求失败")
    }

    private fun isNumericPrivate(host: String): Boolean {
        if (!host.contains(':') && !host.all { it.isDigit() || it == '.' }) return false
        return runCatching { isPrivate(InetAddress.getByName(host)) }.getOrDefault(true)
    }

    private fun isPrivate(address: InetAddress): Boolean = address.isAnyLocalAddress || address.isLoopbackAddress ||
        address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress ||
        (address.address.size == 16 && (address.address[0].toInt() and 0xfe) == 0xfc) ||
        (address.address.size == 4 && ((address.address[0].toInt() and 255) == 0 ||
            (address.address[0].toInt() and 255) == 100 && (address.address[1].toInt() and 255) in 64..127))

    private companion object {
        const val HEX = "0123456789ABCDEF"
    }
}

internal fun lxReadBounded(stream: java.io.InputStream, limit: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val size = stream.read(buffer, 0, minOf(buffer.size, limit + 1 - output.size()))
        if (size < 0) return output.toByteArray()
        output.write(buffer, 0, size)
        if (output.size() > limit) throw LxSourceException("文件或响应超过大小限制")
    }
}

private fun buildLxJsonObject(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
    kotlinx.serialization.json.buildJsonObject(block)
