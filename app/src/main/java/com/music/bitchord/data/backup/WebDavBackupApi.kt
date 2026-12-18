package com.music.bitchord.data.backup

import com.music.bitchord.data.Http
import com.music.bitchord.data.sources.cleartextPermitted
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLDecoder
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.IsoFields
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * WebDAV side of the backup: one gzipped backup file in a folder the listener
 * names, using the same BackupFile format as Export/Import.
 *
 * Deliberately independent of the music library's WebDAV settings: a backup
 * server is usually a different folder (sometimes a different host and
 * account), and it must keep working even when the library source is off. It
 * talks through [Http.transportClient], never the music library's
 * WebDAV-authenticated client, and every request carries only its own Basic
 * credential.
 *
 * Kept separate from [WebDavBackup] so the network calls can be reasoned about
 * (and unit-tested against a mock server) without Android's prefs or WorkManager.
 */
object WebDavBackupApi {

    const val FILE_NAME = "bitchord-backup.json.gz"

    /**
     * Backups live in their own folder under the configured URL, so they never
     * mix with the user's other WebDAV files at the server root.
     */
    const val FOLDER_NAME = "bitchord-backup"

    /** Dated copies live here so the latest file stays simple to restore. */
    const val HISTORY_FOLDER = "history"
    const val SNAPSHOT_PREFIX = "bitchord-backup-"
    const val SNAPSHOT_SUFFIX = ".json.gz"

    /** Daily copies for the last 7 days, then one per week for the last 4 weeks. */
    const val DAILY_DAYS = 7L
    const val WEEKLY_DAYS = 35L

    private val SNAPSHOT_DATE = Regex(
        "^" + Regex.escape(SNAPSHOT_PREFIX) + "(\\d{4}-\\d{2}-\\d{2})" + Regex.escape(SNAPSHOT_SUFFIX) + "$",
    )
    private val ISO_DAY = DateTimeFormatter.ISO_LOCAL_DATE

    private const val MAX_BACKUP_BYTES = 64L * 1024 * 1024

    private val client: OkHttpClient by lazy {
        Http.transportClient.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private val mimeGzip = "application/gzip".toMediaType()
    private val xmlMime = "application/xml; charset=utf-8".toMediaType()
    private const val PROP_FIND_BODY =
        """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>"""

    class WebDavError(val code: Int, message: String) : IOException(message)

    fun folderUrl(raw: String): String = WebDavConfig.normalizeUrl(raw)

    /**
     * The dedicated backup folder under the configured URL. If the user already
     * pointed the setting at a folder named [FOLDER_NAME], it is used as-is
     * instead of nesting another copy inside it.
     */
    fun backupFolderUrl(raw: String): String {
        val base = folderUrl(raw)
        if (base.isEmpty()) return base
        val last = base.substringAfterLast('/').lowercase()
        return if (last == FOLDER_NAME) base else WebDavClient.joinUrl(base, FOLDER_NAME)
    }

    fun fileUrl(folder: String): String = WebDavClient.joinUrl(backupFolderUrl(folder), FILE_NAME)

    fun historyFolderUrl(folder: String): String = WebDavClient.joinUrl(backupFolderUrl(folder), HISTORY_FOLDER)

    fun snapshotName(day: LocalDate): String = "$SNAPSHOT_PREFIX${day.format(ISO_DAY)}$SNAPSHOT_SUFFIX"

    fun snapshotUrl(folder: String, day: LocalDate): String =
        WebDavClient.joinUrl(historyFolderUrl(folder), snapshotName(day))

    fun snapshotDate(name: String): LocalDate? =
        SNAPSHOT_DATE.matchEntire(name)?.groupValues?.get(1)?.let {
            runCatching { LocalDate.parse(it, ISO_DAY) }.getOrNull()
        }

    /** Old location (directly under the configured URL) kept readable for restore. */
    fun legacyFileUrl(folder: String): String = WebDavClient.joinUrl(folderUrl(folder), FILE_NAME)

    /** Checks the folder is reachable, creating it if it doesn't exist yet. */
    suspend fun testConnection(url: String, username: String, password: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = validatedFolder(url)
                ensureReachable(base, username, password)
                ensureReachable(backupFolderUrl(url), username, password)
            }
        }

    /**
     * Uploads [bytes] (gzipped backup JSON): the latest file Restore reads,
     * plus a dated snapshot in history/ so a bad backup or bad phone can be
     * rolled back to an earlier day. Old snapshots are pruned afterwards.
     */
    suspend fun upload(
        folderUrl: String,
        username: String,
        password: String,
        bytes: ByteArray,
        today: LocalDate = LocalDate.now(),
    ) = withContext(Dispatchers.IO) {
        val base = validatedFolder(folderUrl)
        ensureReachable(base, username, password)
        ensureReachable(backupFolderUrl(folderUrl), username, password)
        ensureReachable(historyFolderUrl(folderUrl), username, password)
        put(fileUrl(folderUrl), username, password, bytes)
        put(snapshotUrl(folderUrl, today), username, password, bytes)
        // Housekeeping only: the upload already succeeded, so a listing or
        // delete failure must not turn this backup into a failure.
        runCatching { pruneHistory(folderUrl, username, password, today) }
    }

    private fun put(url: String, username: String, password: String, bytes: ByteArray) {
        val request = Request.Builder()
            .url(url)
            .put(bytes.toRequestBody(mimeGzip))
            .applyAuth(username, password)
            .build()
        execute(request, "Upload").use { response ->
            if (!response.isSuccessful) throw failure(response.code, "Upload")
        }
    }

    /**
     * Removes old dated snapshots according to [retentionPlan]. Returns the
     * names it deleted.
     */
    suspend fun pruneHistory(
        folderUrl: String,
        username: String,
        password: String,
        today: LocalDate = LocalDate.now(),
    ): List<String> = withContext(Dispatchers.IO) {
        val names = listHistory(folderUrl, username, password)
        val plan = retentionPlan(names, today)
        for (name in plan.remove) {
            val request = Request.Builder()
                .url(WebDavClient.joinUrl(historyFolderUrl(folderUrl), name))
                .delete()
                .applyAuth(username, password)
                .build()
            execute(request, "Delete old backup").use { response ->
                if (!response.isSuccessful && response.code != 404) {
                    throw failure(response.code, "Delete old backup")
                }
            }
        }
        plan.remove
    }

    /** Snapshot file names currently in the history folder (empty if none). */
    suspend fun listHistory(folderUrl: String, username: String, password: String): List<String> =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(historyFolderUrl(folderUrl) + "/")
                .header("Depth", "1")
                .method("PROPFIND", PROP_FIND_BODY.toRequestBody(xmlMime))
                .applyAuth(username, password)
                .build()
            execute(request, "List history").use { response ->
                when {
                    response.code == 404 || response.code == 405 -> emptyList()
                    response.code == 207 || response.isSuccessful -> {
                        val xml = response.body?.string().orEmpty()
                        parseHrefNames(xml)
                            .filter { it.startsWith(SNAPSHOT_PREFIX) && it.endsWith(SNAPSHOT_SUFFIX) }
                            .distinct()
                    }
                    else -> throw failure(response.code, "List history")
                }
            }
        }

    data class RetentionPlan(val keep: Set<String>, val remove: List<String>)

    /**
     * Keeps every snapshot from the last [DAILY_DAYS] days (today included)
     * and the newest snapshot of each ISO week within [WEEKLY_DAYS] days.
     * Files that are not dated snapshots are left alone.
     */
    fun retentionPlan(names: List<String>, today: LocalDate): RetentionPlan {
        val dated = names.mapNotNull { name -> snapshotDate(name)?.let { name to it } }
        val keep = linkedSetOf<String>()
        val weekly = linkedMapOf<Pair<Int, Int>, Pair<String, LocalDate>>()
        for ((name, date) in dated) {
            val age = ChronoUnit.DAYS.between(date, today)
            when {
                age < DAILY_DAYS -> keep += name
                age < WEEKLY_DAYS -> {
                    val key = date.get(IsoFields.WEEK_BASED_YEAR) to date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
                    val current = weekly[key]
                    if (current == null || date.isAfter(current.second)) weekly[key] = name to date
                }
            }
        }
        keep += weekly.values.map { it.first }
        val datedNames = dated.map { it.first }
        return RetentionPlan(keep, datedNames.filterNot { it in keep }.sorted())
    }

    /** Downloads the latest backup file, or says there isn't one yet. */
    suspend fun download(folderUrl: String, username: String, password: String): ByteArray =
        withContext(Dispatchers.IO) {
            validatedFolder(folderUrl)
            val current = fileUrl(folderUrl)
            val attempts = mutableListOf(current)
            legacyFileUrl(folderUrl).let { if (it != current) attempts += it }
            var lastError: WebDavError? = null
            for (url in attempts) {
                try {
                    return@withContext downloadFrom(url, username, password)
                } catch (e: WebDavError) {
                    if (e.code != 404) throw e
                    lastError = e
                }
            }
            // Last resort: newest dated snapshot, in case the latest file was
            // removed by hand while history/ still has copies.
            val newest = runCatching { listHistory(folderUrl, username, password) }
                .getOrDefault(emptyList())
                .mapNotNull { name -> snapshotDate(name)?.let { name to it } }
                .maxByOrNull { it.second }?.first
            if (newest != null) {
                try {
                    return@withContext downloadFrom(
                        WebDavClient.joinUrl(historyFolderUrl(folderUrl), newest), username, password,
                    )
                } catch (e: WebDavError) {
                    if (e.code != 404) throw e
                    lastError = e
                }
            }
            throw lastError ?: WebDavError(404, "No WebDAV backup found yet")
        }

    private suspend fun CoroutineScope.downloadFrom(url: String, username: String, password: String): ByteArray {
        val request = Request.Builder()
            .url(url)
            .get()
            .applyAuth(username, password)
            .build()
        execute(request, "Download").use { response ->
            if (response.code == 404) {
                throw WebDavError(404, "No WebDAV backup found yet")
            }
            if (!response.isSuccessful) throw failure(response.code, "Download")
            val body = response.body ?: throw IOException("WebDAV sent an empty response")
            if (body.contentLength() > MAX_BACKUP_BYTES) {
                throw IOException("That backup is too large to restore")
            }
            body.byteStream().use { input ->
                val out = ByteArrayOutputStream(body.contentLength().takeIf { it > 0 }?.toInt() ?: 16_384)
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_BACKUP_BYTES) throw IOException("That backup is too large to restore")
                    out.write(buffer, 0, read)
                }
                return out.toByteArray()
            }
        }
    }

    /** Removes the latest backup, any legacy root file and all dated snapshots. */
    suspend fun delete(folderUrl: String, username: String, password: String) =
        withContext(Dispatchers.IO) {
            fun deleteUrl(url: String) {
                val request = Request.Builder()
                    .url(url)
                    .delete()
                    .applyAuth(username, password)
                    .build()
                execute(request, "Delete").use { response ->
                    if (!response.isSuccessful && response.code != 404) throw failure(response.code, "Delete")
                }
            }
            val current = fileUrl(folderUrl)
            deleteUrl(current)
            val legacy = legacyFileUrl(folderUrl)
            if (legacy != current) deleteUrl(legacy)
            val snapshots = runCatching { listHistory(folderUrl, username, password) }
                .getOrDefault(emptyList())
            for (name in snapshots) {
                deleteUrl(WebDavClient.joinUrl(historyFolderUrl(folderUrl), name))
            }
        }

    private fun parseHrefNames(xml: String): List<String> {
        val href = Regex(
            "<(?:[A-Za-z0-9_-]+:)?href[^>]*>(.*?)</(?:[A-Za-z0-9_-]+:)?href>",
            RegexOption.IGNORE_CASE,
        )
        return href.findAll(xml).mapNotNull { match ->
            val raw = match.groupValues[1].trim()
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
            val path = raw.substringBefore('?').trimEnd('/')
            val tail = path.substringAfterLast('/')
            if (tail.isEmpty()) return@mapNotNull null
            runCatching { URLDecoder.decode(tail, "UTF-8") }.getOrDefault(tail)
        }.toList()
    }

    fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(bytes) }
    }.toByteArray()

    fun gunzip(bytes: ByteArray): ByteArray = GZIPInputStream(bytes.inputStream()).use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_BACKUP_BYTES) throw IOException("That backup is too large to restore")
            out.write(buffer, 0, read)
        }
        out.toByteArray()
    }

    // ---- Plumbing -----------------------------------------------------------

    private fun validatedFolder(raw: String): String {
        val folder = folderUrl(raw)
        require(WebDavConfig.isConfigured(folder)) { "Enter a WebDAV folder URL" }
        WebDavConfig.cleartextRefusal(folder, cleartextPermitted(folder))?.let { error(it) }
        return folder
    }

    /** Checks [folder] exists (PROPFIND), creating it when it doesn't yet. */
    private fun ensureReachable(folder: String, username: String, password: String) {
        val request = Request.Builder()
            .url(folder)
            .header("Depth", "0")
            .method("PROPFIND", PROP_FIND_BODY.toRequestBody(xmlMime))
            .applyAuth(username, password)
            .build()
        execute(request, "Connection check").use { response ->
            when {
                response.code == 404 -> ensureFolder(folder, username, password)
                response.code == 405 || response.isSuccessful || response.code == 207 -> Unit
                else -> throw failure(response.code, "Connection check")
            }
        }
    }

    private fun ensureFolder(folder: String, username: String, password: String) {
        val request = Request.Builder()
            .url(folder)
            .method("MKCOL", null)
            .applyAuth(username, password)
            .build()
        execute(request, "Create folder").use { response ->
            // 405 means it already exists (Nextcloud and most servers answer this).
            if (!response.isSuccessful && response.code != 405) throw failure(response.code, "Create folder")
        }
    }

    private fun Request.Builder.applyAuth(username: String, password: String): Request.Builder {
        WebDavConfig.basicAuthHeader(username, password)?.let { header("Authorization", it) }
        return this
    }

    private fun execute(request: Request, action: String) = try {
        client.newCall(request).execute()
    } catch (e: IOException) {
        throw IOException("$action failed: ${e.message ?: "network error"}", e)
    }

    private fun failure(code: Int, action: String): WebDavError = when (code) {
        401, 403 -> WebDavError(code, "WebDAV rejected the username or password (HTTP $code)")
        404 -> WebDavError(code, "WebDAV folder doesn't exist (HTTP 404)")
        409 -> WebDavError(code, "WebDAV parent folder doesn't exist (HTTP 409)")
        507 -> WebDavError(code, "WebDAV storage is full (HTTP 507)")
        else -> WebDavError(code, "$action failed (HTTP $code)")
    }
}
