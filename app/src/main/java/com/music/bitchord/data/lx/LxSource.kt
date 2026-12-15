package com.music.bitchord.data.lx

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.StreamRequest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.security.MessageDigest

internal const val LX_MAX_SCRIPT_BYTES = 1024 * 1024
internal const val LX_MAX_RESPONSE_BYTES = 2 * 1024 * 1024
internal const val LX_CAPABILITY_VERSION = 5
internal val LX_QUALITIES = listOf("128k", "320k", "flac", "flac24bit")

@Serializable
data class LxCapability(val platform: String, val qualities: List<String>)

@Serializable
data class LxSourceInfo(
    val id: String,
    val name: String,
    val description: String = "",
    val version: String = "",
    val author: String = "",
    val homepage: String = "",
    val origin: String = "",
    val capabilities: List<LxCapability> = emptyList(),
    val capabilityVersion: Int = 0,
    /** Whether this script participates in playback source rotation. */
    val enabled: Boolean = true,
) {
    val summary: String
        get() = when {
            qualities.isNotEmpty() -> "网易云 · " + qualities.joinToString("/")
            capabilityVersion == 0 -> "待检测"
            else -> "未声明网易云接口"
        } + version.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()

    val qualities: List<String>
        get() = capabilities.firstOrNull { it.platform == "wy" || it.platform == "netease" }
            ?.qualities?.filter { it in LX_QUALITIES }.orEmpty().ifEmpty {
                capabilities.flatMap { it.qualities }.filter { it in LX_QUALITIES }.distinct()
            }
}

@Serializable
data class LxSourcePerformance(
    val resolveMs: Long? = null,
    val measuredAtMs: Long = 0,
    val failedAtMs: Long = 0,
) {
    fun recentTime(now: Long): Long? = resolveMs?.takeIf {
        it >= 0 && measuredAtMs > 0 && now >= measuredAtMs && now - measuredAtMs < 7 * 86_400_000L
    }

    fun coolingDown(now: Long) = failedAtMs > 0 && now >= failedAtMs && now - failedAtMs < 60_000
}

@Serializable
internal data class LxStoredSource(
    val info: LxSourceInfo,
    val script: String,
    val performance: LxSourcePerformance = LxSourcePerformance(),
    val capabilitiesChecked: Boolean = false,
) {
    override fun toString() = "LxStoredSource(${info.id}, script=[private])"
}

enum class LxFailureReason { COPYRIGHT, UNAUTHORIZED, RATE_LIMITED, TIMEOUT, QUALITY_UNAVAILABLE, FAILED }

internal fun lxClassifyFailureReason(rawMessage: String?, httpStatus: Int? = null): LxFailureReason {
    val text = rawMessage.orEmpty().lowercase(java.util.Locale.ROOT)
    return when {
        httpStatus == 429 || text.contains("429") || text.contains("限流") || text.contains("频繁") ||
            text.contains("rate limit") || text.contains("too many") -> LxFailureReason.RATE_LIMITED
        httpStatus == 408 || httpStatus == 504 || text.contains("超时") || text.contains("timeout") ||
            text.contains("timed out") -> LxFailureReason.TIMEOUT
        httpStatus == 401 || httpStatus == 403 || text.contains("401") || text.contains("403") ||
            text.contains("权限") || text.contains("密钥") || text.contains("未登录") || text.contains("会员") ||
            text.contains("付费") || text.contains("unauthorized") || text.contains("forbidden") ||
            text.contains("invalid key") || text.contains("api key") || text.contains("vip") ||
            text.contains("token") || text.contains("过期") -> LxFailureReason.UNAUTHORIZED
        text.contains("版权") || text.contains("下架") || text.contains("copyright") ||
            text.contains("无此歌曲") || text.contains("not found") || httpStatus == 404 -> LxFailureReason.COPYRIGHT
        text.contains("音质") || text.contains("quality") || text.contains("不支持") ||
            text.contains("unsupported") || text.contains("无损") -> LxFailureReason.QUALITY_UNAVAILABLE
        else -> LxFailureReason.FAILED
    }
}

class LxSourceException(
    message: String,
    val qualityUnavailable: Boolean = false,
    val reason: LxFailureReason = LxFailureReason.FAILED,
) : java.io.IOException(message)

internal fun lxScriptInfo(script: String, origin: String = ""): LxSourceInfo {
    require(script.toByteArray(Charsets.UTF_8).size in 1..LX_MAX_SCRIPT_BYTES) { "音源脚本为空或超过 1 MB" }
    val header = Regex("^\\s*/\\*[\\s\\S]*?\\*/").find(script.removePrefix("\uFEFF"))?.value
        ?: throw IllegalArgumentException("不是有效的落雪音源：缺少脚本信息注释")
    val fields = Regex("(?m)^\\s*\\*?\\s*@(name|description|version|author|homepage)\\s+([^\\r\\n]+)")
        .findAll(header).associate { it.groupValues[1] to it.groupValues[2].trim() }
    val name = fields["name"].orEmpty()
    require(name.isNotBlank() && name.length <= 256) { "音源脚本缺少有效名称" }
    require(fields.values.all { it.length <= 8192 }) { "音源脚本信息过长" }
    val id = MessageDigest.getInstance("SHA-256").digest(script.toByteArray())
        .joinToString("") { "%02x".format(it) }
    return LxSourceInfo(
        id, name, fields["description"].orEmpty(), fields["version"].orEmpty(),
        fields["author"].orEmpty(), fields["homepage"].orEmpty(), origin,
    )
}

internal fun lxCapabilities(value: JsonObject): List<LxCapability> {
    val sources = value["sources"] as? JsonObject ?: throw LxSourceException("音源未声明支持的平台")
    val source = sources["wy"] as? JsonObject ?: sources["netease"] as? JsonObject
        ?: throw LxSourceException("此音源没有声明网易云播放接口")
    val actions = (source["actions"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    if ((source["type"] as? JsonPrimitive)?.contentOrNull != "music" || "musicUrl" !in actions) {
        throw LxSourceException("此音源没有声明网易云播放接口")
    }
    val qualities = (source["qualitys"] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        .filter { it in LX_QUALITIES }.distinct()
    if (qualities.isEmpty()) throw LxSourceException("此音源未声明可用音质")
    return listOf(LxCapability("wy", qualities))
}

internal data class LxTrackRequest(val platform: String, val quality: String, val data: JsonObject)

data class LxResolvedStream(
    val url: String,
    val quality: String,
    val sourceId: String,
    val resolveTimeMs: Long? = null,
)

private fun lxSelectedQuality(request: StreamRequest, supported: List<String>): String {
    val preferences = when (request) {
        StreamRequest.Lossless -> listOf("flac", "flac24bit", "320k", "128k")
        StreamRequest.Best -> listOf("320k", "128k")
        is StreamRequest.Capped -> if (request.maxKbps >= 320) listOf("320k", "128k") else listOf("128k")
    }
    return (preferences + listOf("320k", "128k")).firstOrNull { it in supported } ?: supported.first()
}

internal fun lxTrackRequest(song: Song, request: StreamRequest, sources: List<LxCapability>): LxTrackRequest {
    val capability = sources.firstOrNull { it.platform == "wy" || it.platform == "netease" }
        ?: throw LxSourceException("此音源没有声明网易云播放接口，请切换音源")
    val songId = song.videoId.takeIf { it.all(Char::isDigit) && it.isNotBlank() }
        ?: throw LxSourceException("歌曲缺少有效网易云 ID")
    val declared = capability.qualities.ifEmpty { LX_QUALITIES }
    val selected = lxSelectedQuality(request, declared)
    val types = JsonArray(declared.map { buildJsonObject { put("type", it) } })
    val typeMap = buildJsonObject { declared.forEach { put(it, buildJsonObject { put("type", it) }) } }
    val interval = song.durationText.orEmpty()
    return LxTrackRequest("wy", selected, buildJsonObject {
        put("source", "wy")
        put("action", "musicUrl")
        put("info", buildJsonObject {
            put("type", selected)
            put("musicInfo", buildJsonObject {
                put("source", "wy")
                put("songmid", songId)
                put("name", song.title)
                put("singer", song.artist)
                put("albumName", song.albumName.orEmpty())
                put("img", song.thumbnailUrl.orEmpty())
                put("interval", interval)
                put("_types", typeMap)
                put("types", types)
                put("meta", buildJsonObject {
                    put("songId", songId)
                    put("albumName", song.albumName.orEmpty())
                    put("qualitys", types)
                    put("_qualitys", typeMap)
                    put("picUrl", song.thumbnailUrl.orEmpty())
                })
            })
        })
    })
}

internal fun lxQualityFormat(quality: String) = when (quality) {
    "128k", "320k" -> "mp3"
    else -> "flac"
}

internal fun lxQualityKbps(quality: String): Int? = when (quality) {
    "128k" -> 128
    "320k" -> 320
    else -> null
}

/** A successful URL/HTTP response alone may be HTML or a JSON error. Check actual audio bytes. */
internal fun lxAudioPrefix(bytes: ByteArray): Boolean {
    if (bytes.size < 16) return false
    fun ascii(offset: Int, value: String) = bytes.size >= offset + value.length &&
        value.indices.all { bytes[offset + it] == value[it].code.toByte() }
    return ascii(0, "fLaC") || ascii(0, "OggS") || ascii(4, "ftyp") ||
        ascii(0, "RIFF") && ascii(8, "WAVE") ||
        ascii(0, "ID3") && bytes[3].toInt() in 2..4 ||
        (bytes[0].toInt() and 255) == 255 && (bytes[1].toInt() and 0xE0) == 0xE0
}

internal suspend fun lxTrySources(sources: List<LxStoredSource>, resolve: suspend (LxStoredSource) -> LxResolvedStream): LxResolvedStream {
    if (sources.isEmpty()) throw LxSourceException("请先在音源设置中导入落雪音源")
    for ((index, source) in sources.withIndex()) {
        currentCoroutineContext().ensureActive()
        try {
            return resolve(source)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: LxSourceException) {
            if (index == sources.lastIndex) throw error
        }
    }
    error("No LX sources")
}

internal val lxJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
