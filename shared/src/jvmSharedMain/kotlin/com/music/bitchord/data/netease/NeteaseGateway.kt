package com.music.bitchord.data.netease

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Typed wrapper over the official NetEase endpoints CurrentMusicX uses. */
class NeteaseGateway(val transport: NeteaseTransport) {
    val sessions get() = transport.sessions
    private val listeningMutex = Mutex()
    private var listeningOwner: Pair<Long, Long>? = null
    private var listeningMs = 0L
    private var listeningReported = false
    private var deviceNameRevision: Long? = null
    private var deviceNameConfirmed = false
    private var deviceNameAttemptAt = 0L

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull ?: 0L
    private fun JsonObject.int(key: String) = (get(key) as? JsonPrimitive)?.intOrNull ?: 0
    private fun JsonObject.bool(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.obj(key: String) = get(key) as? JsonObject ?: buildJsonObject {}
    private fun JsonObject.array(key: String) = get(key) as? JsonArray ?: JsonArray(emptyList())

    private fun params(vararg values: Pair<String, JsonElement>) = JsonObject(values.toMap())
    private fun data(vararg values: Pair<String, String>) =
        JsonObject(values.associate { it.first to JsonPrimitive(it.second) })
    private fun idArrayJson(id: String): String =
        JsonArray(listOf(id.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(id))).toString()

    private suspend fun official(
        path: String,
        body: JsonObject = buildJsonObject {},
        web: Boolean = false,
        expected: NeteaseSession? = null,
        authenticated: Boolean = false,
        clientLog: Boolean = false,
        clientProfile: NeteaseClientProfile = NeteaseClientProfile.DESKTOP,
        saveCookies: Boolean = true,
    ): JsonObject {
        val owner = expected ?: sessions.snapshot()
        if (authenticated && (owner.credential.cookies["MUSIC_U"].isNullOrBlank() || owner.credential.stale)) {
            throw NeteaseException("NetEase login required", kind = NeteaseException.Kind.AUTH_REQUIRED)
        }
        val raw = transport.request(
            path, body,
            when {
                clientLog -> NeteaseEncoding.LOG
                web -> NeteaseEncoding.WEB
                else -> NeteaseEncoding.DESKTOP
            },
            session = owner,
            clientProfile = clientProfile,
            saveCookies = saveCookies,
        ).body
        val code = raw.int("code").takeIf { raw["code"] != null } ?: 200
        if (code == 502 && path == "/api/playlist/manipulate/tracks" && body.text("op") == "add") {
            throw NeteaseException("Song already in playlist", 502, NeteaseException.Kind.SONG_ALREADY_IN_PLAYLIST)
        }
        if (code != 200) {
            if (code in setOf(301, 401) && authenticated) sessions.markStale(owner)
            throw NeteaseException(
                "NetEase business code $code",
                code,
                when (code) {
                    301, 401 -> NeteaseException.Kind.AUTH_REQUIRED
                    403 -> NeteaseException.Kind.FORBIDDEN
                    404 -> NeteaseException.Kind.NOT_FOUND
                    405 -> NeteaseException.Kind.RATE_LIMITED
                    406, 429 -> NeteaseException.Kind.RATE_LIMITED
                    else -> NeteaseException.Kind.SERVER
                },
            )
        }
        return raw
    }

    private fun parseProfile(raw: JsonObject): NeteaseProfile? {
        val info = (raw["profile"] ?: raw.obj("data")["profile"]) as? JsonObject ?: return null
        val background = info.text("backgroundUrl").let {
            if (it.startsWith("http://")) "https://${it.removePrefix("http://")}" else it
        }
        val uid = info.long("userId").takeIf { it > 0 } ?: return null
        return NeteaseProfile(uid, info.text("nickname"), info.text("avatarUrl"), background)
    }

    private fun requireUid(session: NeteaseSession): Long =
        session.credential.profile?.uid?.takeIf { it > 0 }
            ?: throw NeteaseException("NetEase login required", kind = NeteaseException.Kind.AUTH_REQUIRED)

    private suspend fun acceptLogin(response: NeteaseResponse, expected: NeteaseSession): NeteaseProfile {
        if (response.cookies["MUSIC_U"].isNullOrBlank()) {
            throw NeteaseException("NetEase login did not return MUSIC_U", kind = NeteaseException.Kind.PARSE)
        }
        val parsed = parseProfile(response.body)
        val resolved = when {
            parsed == null -> parseProfile(
                transport.request(
                    "/api/w/nuser/account/get", encoding = NeteaseEncoding.WEB,
                    session = expected, cookieOverride = response.cookies, saveCookies = false,
                ).body,
            ) ?: throw NeteaseException("NetEase account profile missing", kind = NeteaseException.Kind.PARSE)
            parsed.backgroundUrl.isNotBlank() -> parsed
            else -> runCatching {
                parseProfile(
                    transport.request(
                        "/api/w/nuser/account/get", encoding = NeteaseEncoding.WEB,
                        session = expected, cookieOverride = response.cookies, saveCookies = false,
                    ).body,
                )
            }.getOrNull() ?: parsed
        }
        currentCoroutineContext().ensureActive()
        sessions.login(response.cookies, resolved, expected)
        return resolved
    }

    // ---- Account & login -------------------------------------------------

    suspend fun account(): NeteaseProfile? {
        val expected = sessions.snapshot()
        if (expected.credential.cookies["MUSIC_U"].isNullOrBlank()) return expected.credential.profile
        val raw = transport.request("/api/w/nuser/account/get", encoding = NeteaseEncoding.WEB, session = expected).body
        val code = raw.int("code")
        if (code in setOf(301, 401) || (code == 200 && raw["account"] == JsonNull && raw["profile"] == JsonNull)) {
            sessions.markStale(expected)
            return expected.credential.profile
        }
        if (code != 200) throw NeteaseException("NetEase account HTTP code $code", code, NeteaseException.Kind.SERVER)
        return parseProfile(raw) ?: expected.credential.profile
    }

    suspend fun qrKey(): String {
        val expected = sessions.snapshot()
        val raw = official("/api/login/qrcode/unikey", params("type" to JsonPrimitive(3)), expected = expected, saveCookies = false)
        val key = raw.text("unikey").ifBlank { raw.obj("data").text("unikey") }
        if (key.isBlank()) throw NeteaseException("NetEase QR key missing", kind = NeteaseException.Kind.PARSE)
        return key
    }

    /** Returns the raw NetEase QR check code (800 expired, 801 waiting, 802 scanned, 803 success). */
    suspend fun qrCheck(key: String): Pair<Int, NeteaseProfile?> {
        val expected = sessions.snapshot()
        val result = transport.request(
            "/api/login/qrcode/client/login",
            data("key" to key, "type" to "3"),
            session = expected, saveCookies = false,
        )
        val code = result.body.int("code")
        val user = if (code == 803) acceptLogin(result, expected) else null
        return code to user
    }

    suspend fun sendPhoneCode(phone: String, countryCode: String = "86"): JsonObject =
        official(
            "/api/sms/captcha/sent",
            data("cellphone" to phone, "ctcode" to countryCode.ifBlank { "86" }, "secrete" to "music_middleuser_pclogin"),
            web = true, saveCookies = false,
        )

    suspend fun phoneLogin(phone: String, captcha: String, countryCode: String = "86"): NeteaseProfile {
        val expected = sessions.snapshot()
        val result = transport.request(
            "/api/w/login/cellphone",
            data(
                "phone" to phone, "captcha" to captcha,
                "countrycode" to countryCode.ifBlank { "86" },
                "type" to "1", "https" to "true", "remember" to "true",
            ),
            NeteaseEncoding.WEB, session = expected, saveCookies = false,
        )
        if (result.body.int("code") != 200) {
            throw NeteaseException("NetEase phone login code ${result.body.int("code")}", result.body.int("code"), NeteaseException.Kind.SERVER)
        }
        return acceptLogin(result, expected)
    }

    /** Logs in from a pasted `MUSIC_U` cookie header (useful where QR/phone is unavailable). */
    suspend fun cookieLogin(cookieHeader: String): NeteaseProfile {
        val cookies = NeteaseSessionStore.parseCookies(cookieHeader)
        val expected = sessions.snapshot()
        val response = transport.request(
            "/api/w/nuser/account/get",
            encoding = NeteaseEncoding.WEB,
            session = expected,
            cookieOverride = cookies,
            saveCookies = false,
        )
        val code = response.body.int("code")
        if (code in setOf(301, 401) || (code == 200 && response.body["account"] == JsonNull && response.body["profile"] == JsonNull)) {
            throw NeteaseException("NetEase cookie expired or invalid", code, NeteaseException.Kind.AUTH_REQUIRED)
        }
        if (code != 200) {
            throw NeteaseException("NetEase account HTTP code $code", code, NeteaseException.Kind.SERVER)
        }
        val profile = parseProfile(response.body) ?: throw NeteaseException(
            "NetEase cookie has no profile", kind = NeteaseException.Kind.PARSE,
        )
        currentCoroutineContext().ensureActive()
        sessions.login(cookies + response.cookies, profile, expected)
        return profile
    }

    suspend fun refreshLogin(): Boolean {
        val expected = sessions.snapshot()
        if (expected.credential.cookies["MUSIC_U"].isNullOrBlank()) return false
        val refreshed = transport.request("/api/login/token/refresh", session = expected, saveCookies = false)
        if (refreshed.body.int("code") != 200) throw NeteaseException("Refresh rejected", kind = NeteaseException.Kind.AUTH_REQUIRED)
        val account = transport.request(
            "/api/w/nuser/account/get", encoding = NeteaseEncoding.WEB,
            session = expected, cookieOverride = refreshed.cookies, saveCookies = false,
        )
        val user = parseProfile(account.body) ?: throw NeteaseException("Profile missing", kind = NeteaseException.Kind.AUTH_REQUIRED)
        sessions.login(expected.credential.cookies + refreshed.cookies + account.cookies, user, expected)
        return true
    }

    suspend fun logout() = sessions.clear()

    // ---- Discovery -------------------------------------------------------

    /** Public "recommended new songs"; works without a NetEase login. */
    suspend fun personalizedNewSongs(limit: Int = 30): JsonObject =
        official(
            "/api/personalized/newsong",
            data("type" to "recommend", "limit" to limit.toString()),
            web = true,
        )

    /** Public top-list playlists; used for charts and as a last-resort song fallback. */
    suspend fun toplist(): JsonObject = official("/api/toplist", web = true)

    /** Similar-song discovery endpoint; caller falls back to search when it is unavailable. */
    suspend fun simiSong(songId: String, limit: Int = 30): JsonObject =
        official(
            "/api/v1/discovery/simiSong",
            data("songid" to songId, "limit" to limit.toString(), "offset" to "0"),
        )

    /** Similar artists discovery endpoint; caller degrades gracefully if unavailable. */
    suspend fun simiArtist(artistId: String): JsonObject =
        official(
            "/api/discovery/simiArtist",
            data("artistid" to artistId),
            web = true,
        )

    /** Private FM batch; requires NetEase login. */
    suspend fun privateRadio(count: Int = 20): JsonObject =
        official(
            "/api/v1/radio/get",
            buildJsonObject {
                put("mode", "DEFAULT"); put("subMode", ""); put("limit", count)
                put("unplaySongIds", ""); put("entranceType", ""); put("openAidj", false); put("aidjReqTimes", 0)
            },
            expected = sessions.snapshot(),
            clientProfile = NeteaseClientProfile.ANDROID,
        )

    suspend fun daily(): JsonObject {
        val loggedIn = sessions.state.value.loggedIn && !sessions.state.value.stale
        val loggedRaw = if (loggedIn) {
            runCatching { official("/api/v3/discovery/recommend/songs", web = true, authenticated = true) }.getOrNull()
        } else {
            null
        }
        val raw = loggedRaw ?: runCatching { personalizedNewSongs(30) }.getOrNull()
            ?: return buildJsonObject {
                put("daily", JsonArray(emptyList()))
                put("forYou", JsonArray(emptyList()))
            }
        val records = mutableListOf<JsonElement>()
        raw.obj("data").array("dailySongs").let { if (it.isNotEmpty()) records.addAll(it) }
        if (records.isEmpty()) raw.array("recommend").let { if (it.isNotEmpty()) records.addAll(it) }
        if (records.isEmpty()) raw.array("result").let { array ->
            array.mapNotNull { (it as? JsonObject)?.get("song") ?: it }.let { if (it.isNotEmpty()) records.addAll(it) }
        }
        val tracks = JsonArray(records)
        val expected = sessions.snapshot()
        val forYou = if (expected.credential.profile != null && !expected.credential.stale) {
            runCatching { homeRadioRecommendations(expected) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: tracks
        } else {
            tracks
        }
        return buildJsonObject {
            put("daily", tracks)
            put("forYou", forYou)
        }
    }

    private suspend fun homeRadioRecommendations(expected: NeteaseSession): JsonArray {
        val collected = linkedMapOf<Long, JsonObject>()
        withTimeoutOrNull(3_000) {
            for (batch in 0 until 4) {
                val result = runCatching {
                    official("/api/v1/radio/get", buildJsonObject {
                        put("mode", "DEFAULT")
                        put("subMode", "")
                        put("limit", 3)
                        put("unplaySongIds", collected.keys.joinToString(","))
                        put("entranceType", "")
                        put("openAidj", false)
                        put("aidjReqTimes", 0)
                    }, expected = expected, authenticated = true, clientProfile = NeteaseClientProfile.ANDROID)
                }.getOrNull() ?: break
                val value = result["data"]
                val rows = value as? JsonArray ?: (value as? JsonObject)?.array("songs") ?: JsonArray(emptyList())
                val before = collected.size
                for (row in rows) {
                    val raw = row as? JsonObject ?: continue
                    val normalized = raw["songInfo"] as? JsonObject ?: raw
                    val id = normalized.long("id")
                    if (id > 0 && normalized.text("name").isNotBlank()) collected.putIfAbsent(id, normalized)
                    if (collected.size >= 12) break
                }
                if (collected.size == before || collected.size >= 12) break
            }
        }
        sessions.check(expected)
        return JsonArray(collected.values.toList())
    }

    suspend fun personalizedPlaylists(limit: Int = 10): JsonObject =
        official("/api/personalized/playlist", data("limit" to limit.toString(), "offset" to "0", "total" to "true"), web = true)

    suspend fun recommendResource(): JsonObject {
        val expected = sessions.snapshot()
        if (sessions.state.value.loggedIn && !sessions.state.value.stale) {
            val logged = runCatching {
                official("/api/v1/discovery/recommend/resource", web = true, expected = expected, authenticated = true)
            }.getOrNull()
            if (logged != null && (logged["recommend"] as? JsonArray).orEmpty().isNotEmpty()) return logged
        }
        val public = runCatching { personalizedPlaylists(12) }.getOrNull()
        if (public != null && (public["result"] as? JsonArray).orEmpty().isNotEmpty()) return public
        return runCatching { toplist() }.getOrElse { public ?: buildJsonObject { put("result", JsonArray(emptyList())) } }
    }

    suspend fun recent(limit: Int = 50): JsonObject {
        val expected = sessions.snapshot()
        if (expected.credential.cookies["MUSIC_U"].isNullOrBlank() || expected.credential.stale) {
            return buildJsonObject { put("songs", JsonArray(emptyList())) }
        }
        val raw = official(
            "/api/play-record/song/list", params("limit" to JsonPrimitive(limit)),
            web = true, expected = expected, authenticated = true,
        )
        return buildJsonObject {
            put("songs", JsonArray(raw.obj("data").array("list").mapNotNull { (it as? JsonObject)?.get("data") }))
        }
    }

    // ---- Search & catalogue ---------------------------------------------

    suspend fun search(keywords: String, type: Int, limit: Int = 30, offset: Int = 0): JsonObject =
        official(
            "/api/cloudsearch/pc",
            params(
                "s" to JsonPrimitive(keywords),
                "type" to JsonPrimitive(type),
                "limit" to JsonPrimitive(limit),
                "offset" to JsonPrimitive(offset),
            ),
            expected = sessions.snapshot(),
        )

    suspend fun searchSuggest(keywords: String): JsonObject =
        official("/api/search/suggest/keyword", data("s" to keywords), web = true)

    suspend fun searchHotDetail(): JsonObject =
        official("/api/hotsearchlist/get", web = true)

    suspend fun searchChartList(channel: String = "recommendpersonal"): JsonObject =
        official(
            "/api/search/chart/list",
            data("channel" to channel, "adextjson" to ""),
            clientProfile = NeteaseClientProfile.ANDROID,
        )

    suspend fun searchChartDetail(id: String): JsonObject =
        official(
            "/api/search/chart/detail", data("id" to id, "adextjson" to ""),
            clientProfile = NeteaseClientProfile.ANDROID,
        )

    suspend fun songDetail(ids: List<Long>): JsonObject {
        require(ids.isNotEmpty())
        val c = JsonArray(ids.take(1000).map { buildJsonObject { put("id", it) } }).toString()
        return official("/api/v3/song/detail", data("c" to c), web = true)
    }

    suspend fun playlistDetail(id: String): JsonObject =
        official("/api/v6/playlist/detail", data("id" to id, "n" to "100000", "s" to "0"))

    suspend fun album(id: String): JsonObject =
        official("/api/v1/album/$id", web = true)

    suspend fun artist(id: String, offset: Int = 0, limit: Int = 100): JsonObject =
        coroutineScope {
            val info = async { official("/api/v1/artist/$id", web = true) }
            val songs = async {
                official(
                    "/api/v1/artist/songs",
                    data(
                        "id" to id, "private_cloud" to "true", "work_type" to "1",
                        "order" to "hot", "offset" to offset.toString(), "limit" to limit.toString(),
                    ),
                )
            }
            val raw = info.await()
            val page = songs.await()
            buildJsonObject {
                raw.obj("artist").forEach { (key, value) -> put(key, value) }
                put("songs", page.array("songs"))
                put("more", page["more"] ?: JsonPrimitive(false))
                put("total", page["total"] ?: raw.obj("artist")["musicSize"] ?: JsonPrimitive(0))
            }
        }

    suspend fun artistAlbums(id: String, limit: Int = 50, offset: Int = 0): JsonObject =
        official(
            "/api/artist/albums/$id",
            buildJsonObject {
                put("limit", limit.toString())
                put("offset", offset.toString())
                put("total", "true")
            },
            web = true,
        )

    suspend fun artistDesc(id: String): JsonObject =
        official("/api/artist/introduction", data("id" to id), web = true)

    /** Followed artists of the signed-in account, paged by [limit] / [offset]. */
    suspend fun artistSublist(limit: Int = 100, offset: Int = 0): JsonObject =
        official(
            "/api/artist/sublist",
            buildJsonObject {
                put("limit", limit.toString())
                put("offset", offset.toString())
                put("total", "true")
            },
            web = true,
            authenticated = true,
        )

    /** Subscribes to or unsubscribes from an artist on the signed-in account. */
    suspend fun setArtistSubscribed(artistId: String, subscribed: Boolean): JsonObject =
        official(
            if (subscribed) "/api/artist/sub" else "/api/artist/unsub",
            buildJsonObject {
                put("artistId", artistId)
                put("artistIds", idArrayJson(artistId))
            },
            web = true,
            authenticated = true,
        )

    suspend fun artistOverview(id: String): JsonObject =
        official("/api/personal/home/page/artist/v2", data("artistId" to id), clientProfile = NeteaseClientProfile.ANDROID)

    suspend fun styleList(): JsonObject =
        official("/api/tag/list/get", web = true)

    suspend fun styleDetail(tagId: String): JsonObject =
        official("/api/style-tag/home/head", data("tagId" to tagId), web = true)

    suspend fun styleSongs(tagId: String, cursor: Int = 0, size: Int = 30, sort: Int = 0): JsonObject =
        official(
            "/api/style-tag/home/song",
            data("tagId" to tagId, "cursor" to cursor.toString(), "size" to size.toString(), "sort" to sort.toString()),
            web = true,
        )

    suspend fun userPlaylists(uid: String, limit: Int = 100, offset: Int = 0): JsonObject =
        official(
            "/api/user/playlist",
            data("uid" to uid, "limit" to limit.toString(), "offset" to offset.toString(), "includeVideo" to "true"),
            web = true, authenticated = true,
        )

    // ---- Song state & playback ------------------------------------------

    suspend fun likelist(uid: String): JsonObject =
        official("/api/song/like/get", data("uid" to uid), authenticated = true)

    suspend fun like(id: Long, liked: Boolean) {
        val expected = sessions.snapshot()
        val uid = requireUid(expected)
        official(
            "/api/song/like",
            buildJsonObject { put("trackId", id); put("userid", uid); put("like", liked) },
            expected = expected, authenticated = true,
        )
    }

    suspend fun songUrl(id: String, level: String = "standard"): JsonObject {
        val expected = sessions.snapshot()
        val raw = official(
            "/api/song/enhance/player/url/v1",
            buildJsonObject {
                put("ids", idArrayJson(id))
                put("level", level)
                put("encodeType", if (level in setOf("lossless", "hires", "jymaster", "sky")) "flac" else "mp3")
            },
            expected = expected,
        )
        val track = raw.array("data").filterIsInstance<JsonObject>()
            .firstOrNull { it.long("id").toString() == id } ?: throw NeteaseException("No audio URL", kind = NeteaseException.Kind.NOT_FOUND)
        if (track.text("url").isBlank()) {
            throw NeteaseException("NetEase audio unavailable", kind = NeteaseException.Kind.AUDIO_UNAVAILABLE)
        }
        return track
    }

    suspend fun lyric(id: String): JsonObject =
        official(
            "/api/song/lyric/v1",
            buildJsonObject {
                put("id", id)
                put("cp", false)
                listOf("tv", "lv", "rv", "kv", "yv", "ytv", "yrv").forEach { put(it, 0) }
            },
        )

    suspend fun radio(songId: String, playlistId: String = "", count: Int = 20): JsonObject {
        val expected = sessions.snapshot()
        return if (sessions.state.value.loggedIn && !sessions.state.value.stale) {
            official(
                "/api/playmode/intelligence/list",
                data("songId" to songId, "type" to "fromPlayOne", "playlistId" to playlistId,
                    "startMusicId" to songId, "count" to count.toString()),
                expected = expected, authenticated = true,
            )
        } else {
            official(
                "/api/v1/radio/get",
                buildJsonObject {
                    put("mode", "DEFAULT"); put("subMode", ""); put("limit", count)
                    put("unplaySongIds", ""); put("entranceType", ""); put("openAidj", false); put("aidjReqTimes", 0)
                },
                expected = expected, clientProfile = NeteaseClientProfile.ANDROID,
            )
        }
    }

    // ---- Playlist writes -------------------------------------------------

    suspend fun playlistManipulate(op: String, pid: String, tracks: List<String>): JsonObject =
        official(
            "/api/playlist/manipulate/tracks",
            data(
                "op" to op, "pid" to pid,
                "trackIds" to JsonArray(tracks.map(::JsonPrimitive)).toString(), "imme" to "true",
            ),
            authenticated = true,
        )

    suspend fun createPlaylist(name: String, privacy: String = "0"): JsonObject =
        official(
            "/api/playlist/create",
            data("name" to name, "privacy" to privacy, "type" to "NORMAL"),
            web = true, authenticated = true,
        )

    suspend fun renamePlaylist(id: String, name: String): JsonObject =
        official("/api/playlist/update/name", data("id" to id, "name" to name), authenticated = true)

    suspend fun deletePlaylist(id: String): JsonObject =
        official("/api/playlist/remove", data("ids" to idArrayJson(id)), web = true, authenticated = true)

    suspend fun subscribePlaylist(id: String, subscribe: Boolean): JsonObject =
        official(
            if (subscribe) "/api/playlist/subscribe" else "/api/playlist/unsubscribe",
            data("id" to id), authenticated = true,
        )

    // ---- Listening record ------------------------------------------------

    private suspend fun namePlaybackDevice(expected: NeteaseSession) {
        val now = System.nanoTime()
        if (deviceNameRevision == expected.revision &&
            (deviceNameConfirmed || now - deviceNameAttemptAt < TimeUnit.MINUTES.toNanos(5))
        ) return
        deviceNameRevision = expected.revision
        deviceNameAttemptAt = now
        deviceNameConfirmed = false
        try {
            val response = transport.request(
                "/api/deviceinfo/center/upload",
                data("deviceName" to NETEASE_PLAYBACK_DEVICE_NAME),
                session = expected, saveCookies = false,
                clientProfile = NeteaseClientProfile.PLAYBACK, callTimeoutMs = 5_000,
            )
            deviceNameConfirmed = response.body.long("code") == 200L
        } catch (_: NeteaseException) {
        } catch (_: IOException) {
        }
    }

    suspend fun recordPlay(id: Long, milliseconds: Long? = null) = listeningMutex.withLock {
        val expected = sessions.snapshot()
        if (!sessions.state.value.loggedIn || sessions.state.value.stale) return@withLock
        val owner = expected.revision to id
        if (milliseconds == null || listeningOwner != owner) {
            listeningOwner = owner; listeningMs = 0; listeningReported = false
        }
        if (milliseconds != null) {
            listeningMs += milliseconds.coerceAtLeast(0)
            if (listeningReported || listeningMs < 60_000) return@withLock
        }
        val event = buildJsonObject {
            put("action", if (milliseconds == null) "startplay" else "play")
            put("json", buildJsonObject {
                put("id", id); put("type", "song"); put("mainsite", "1"); put("mainsiteWeb", "1")
                put("source", "list"); put("sourceId", "0"); put("content", "id=0")
                if (milliseconds != null) {
                    put("time", listeningMs / 1000); put("end", "playend"); put("download", 0)
                }
            })
        }
        namePlaybackDevice(expected)
        official(
            "/api/feedback/weblog",
            data("logs" to JsonArray(listOf(event)).toString()),
            clientLog = true, expected = expected, authenticated = true,
            clientProfile = NeteaseClientProfile.PLAYBACK,
        )
        if (milliseconds != null) listeningReported = true
    }

    internal fun parseProfileForTest(raw: JsonObject): NeteaseProfile? = parseProfile(raw)
}
