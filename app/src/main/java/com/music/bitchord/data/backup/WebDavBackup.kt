package com.music.bitchord.data.backup

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.music.bitchord.BitChordApplication
import com.music.bitchord.data.settings.SearchHistory
import com.music.bitchord.data.stats.Backup
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * Settings → Backup and Restore → WebDAV backup.
 *
 * Puts one gzipped copy of the same BackupFile that Export/Import uses
 * (settings and Replay listening, never credentials) on a WebDAV server. Manual
 * backup and restore are explicit; automatic backup is silent and designed to
 * be forgotten:
 *
 *  - Whenever the app goes to the background (Home, switching apps, pressing
 *    Back to leave), [onAppBackgrounded] queues a WorkManager job. WorkManager
 *    persists the request, so it still runs if Android tears the process down
 *    right afterwards. WorkManager also waits for connectivity if the phone is
 *    offline and runs it once a network returns.
 *  - A daily periodic job is the safety net for a process killed without
 *    onStop (crash, force-stop) and for installations that stay in the
 *    foreground for days.
 *  - Each run serializes the backup, hashes its content (not its timestamp),
 *    and skips the upload when the server copy already matches. Exit is
 *    therefore cheap and nothing is uploaded twice.
 *
 * WebDAV credentials live in [BitChordApplication.authStore]'s encrypted
 * store, not in the backup preferences or any backup file. Its own preference
 * file also keeps this separate from AppSettings, so restoring a backup does
 * not erase the WebDAV server or schedule.
 */
object WebDavBackup {

    data class Settings(
        val url: String = "",
        val username: String = "",
        val autoBackup: Boolean = true,
        val lastBackupAt: Long = 0L,
        val lastError: String? = null,
        /** SHA-256 of the last uploaded/restored content, to skip unchanged uploads. */
        val lastHash: String? = null,
        /** ISO date (yyyy-MM-dd) of the newest daily snapshot written to history/. */
        val lastSnapshotDay: String? = null,
    ) {
        val configured: Boolean get() = WebDavConfig.isConfigured(url)
    }

    sealed interface Progress {
        data object Idle : Progress
        data object Uploading : Progress
        data object Downloading : Progress
        data object Restoring : Progress
    }

    sealed interface Result {
        data class Uploaded(val bytes: Long) : Result
        data class Restored(val summary: Backup.Summary) : Result
        data class Failed(val message: String, val restoring: Boolean) : Result
    }

    private const val PREFS = "bitchord_webdav_backup"
    private const val KEY_URL = "url"
    private const val KEY_USERNAME = "username"
    private const val KEY_AUTO = "auto"
    private const val KEY_LAST_AT = "last_backup_at"
    private const val KEY_LAST_ERROR = "last_error"
    private const val KEY_LAST_HASH = "last_hash"
    private const val KEY_LAST_SNAPSHOT_DAY = "last_snapshot_day"
    private const val SECRET_PASSWORD = "webdav_backup_password"

    private const val PERIODIC_WORK = "webdav_backup_periodic"
    private const val AUTO_WORK = "webdav_backup_auto"
    private const val AUTO_PERIOD_HOURS = 24L
    private val CATCH_UP_MILLIS = TimeUnit.HOURS.toMillis(AUTO_PERIOD_HOURS)

    private const val MAX_ATTEMPTS = 3

    private lateinit var prefs: SharedPreferences
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val running = Mutex()

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    private val _progress = MutableStateFlow<Progress>(Progress.Idle)
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    private val _result = MutableStateFlow<Result?>(null)
    val result: StateFlow<Result?> = _result.asStateFlow()

    fun init(app: Application) {
        appContext = app.applicationContext
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _settings.value = read()
        reschedule(app)
        if (dueForCatchUp(_settings.value)) enqueueAuto(app)
    }

    // ---- Settings -----------------------------------------------------------

    fun setConfig(url: String, username: String, password: String) {
        val normalizedUrl = WebDavConfig.normalizeUrl(url)
        val normalizedUser = username.trim()
        val old = _settings.value
        val serverChanged = old.url != normalizedUrl || old.username != normalizedUser
        BitChordApplication.authStore.setSettingSecret(SECRET_PASSWORD, password.ifEmpty { null })
        save {
            it.copy(
                url = normalizedUrl,
                username = normalizedUser,
                lastError = null,
                // A different server or account starts a clean slate; otherwise
                // an identical upload could be skipped as "already backed up".
                lastBackupAt = if (serverChanged) 0L else it.lastBackupAt,
                lastHash = if (serverChanged) null else it.lastHash,
                lastSnapshotDay = if (serverChanged) null else it.lastSnapshotDay,
            )
        }
        maybeContext()?.let { reschedule(it) }
    }

    fun setAutoBackup(enabled: Boolean) {
        save { it.copy(autoBackup = enabled) }
        maybeContext()?.let { reschedule(it) }
    }

    /** Stops automatic backup and forgets the server and its credential. Remote files stay. */
    fun clearConfig() {
        BitChordApplication.authStore.setSettingSecret(SECRET_PASSWORD, null)
        save {
            it.copy(
                url = "", username = "", lastBackupAt = 0L, lastError = null, lastHash = null,
                lastSnapshotDay = null,
            )
        }
        maybeContext()?.let {
            WorkManager.getInstance(it).cancelUniqueWork(PERIODIC_WORK)
            WorkManager.getInstance(it).cancelUniqueWork(AUTO_WORK)
        }
    }

    fun password(): String =
        BitChordApplication.authStore.settingSecret(SECRET_PASSWORD).orEmpty()

    fun clearResult() {
        _result.value = null
    }

    /** Used by the settings editor's Test button. */
    suspend fun testConnection(url: String, username: String, password: String): kotlin.Result<Unit> =
        WebDavBackupApi.testConnection(url, username, password)

    // ---- Manual actions -----------------------------------------------------

    fun backupNow() {
        val app = maybeContext() ?: return
        _result.value = null
        scope.launch {
            _result.value = when (val outcome = performBackup(app, force = true)) {
                is Outcome.Done -> Result.Uploaded(outcome.bytes)
                is Outcome.Failed -> Result.Failed(outcome.message, restoring = false)
                Outcome.Skipped -> Result.Uploaded(0L)
                Outcome.Busy, Outcome.NotReady -> null
            }
        }
    }

    fun restoreNow() {
        val app = maybeContext() ?: return
        _result.value = null
        scope.launch {
            _result.value = when (val outcome = performRestore(app)) {
                is RestoreOutcome.Done -> Result.Restored(outcome.summary)
                is RestoreOutcome.Failed -> Result.Failed(outcome.message, restoring = true)
                RestoreOutcome.Busy, RestoreOutcome.NotReady -> null
            }
        }
    }

    /**
     * Called from MainActivity.onStop: the app is leaving the foreground.
     * Enqueues (once) a background backup; WorkManager owns it from here, so a
     * process killed right after this still completes the upload.
     */
    fun onAppBackgrounded(context: Context) {
        val s = _settings.value
        if (!s.configured || !s.autoBackup) return
        enqueueAuto(context.applicationContext)
    }

    internal sealed interface Outcome {
        data class Done(val bytes: Long) : Outcome
        data object Skipped : Outcome
        data class Failed(val message: String, val retryable: Boolean) : Outcome
        data object NotReady : Outcome
        data object Busy : Outcome
    }

    internal sealed interface RestoreOutcome {
        data class Done(val summary: Backup.Summary) : RestoreOutcome
        data class Failed(val message: String) : RestoreOutcome
        data object NotReady : RestoreOutcome
        data object Busy : RestoreOutcome
    }

    /** One backup; [force] false skips the upload when content hasn't changed. */
    internal suspend fun performBackup(context: Context, force: Boolean): Outcome {
        val s = _settings.value
        if (!s.configured) return Outcome.NotReady
        if (!running.tryLock()) return Outcome.Busy
        return try {
            _progress.value = Progress.Uploading
            val canonical = Backup.toBytes(pretty = false, exportedAt = Instant.EPOCH)
            val hash = sha256(canonical)
            val today = LocalDate.now()
            val dayKey = today.toString()
            if (!force && hash == s.lastHash && s.lastSnapshotDay == dayKey) {
                _result.value = null
                return Outcome.Skipped
            }
            val raw = Backup.toBytes(pretty = false, exportedAt = Instant.now())
            val gzipped = WebDavBackupApi.gzip(raw)
            WebDavBackupApi.upload(s.url, s.username, password(), gzipped, today)
            val now = System.currentTimeMillis()
            save {
                it.copy(
                    lastBackupAt = now,
                    lastError = null,
                    lastHash = hash,
                    lastSnapshotDay = dayKey,
                )
            }
            Outcome.Done(raw.size.toLong())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message ?: e.javaClass.simpleName
            save { it.copy(lastError = message) }
            Outcome.Failed(
                message,
                retryable = e is IOException && e !is WebDavBackupApi.WebDavError,
            )
        } finally {
            _progress.value = Progress.Idle
            running.unlock()
        }
    }

    /** Downloads the backup, validates it, and replaces this phone's data. */
    internal suspend fun performRestore(context: Context): RestoreOutcome {
        val s = _settings.value
        if (!s.configured) return RestoreOutcome.NotReady
        if (!running.tryLock()) return RestoreOutcome.Busy
        return try {
            _progress.value = Progress.Downloading
            val gzipped = WebDavBackupApi.download(s.url, s.username, password())
            _progress.value = Progress.Restoring
            val raw = runCatching { WebDavBackupApi.gunzip(gzipped) }
                .getOrElse { error("That file on the server isn't a valid BitChord backup") }
            val summary = Backup.readFrom(ByteArrayInputStream(raw))
            val hash = runCatching {
                sha256(Backup.toBytes(pretty = false, exportedAt = Instant.EPOCH))
            }.getOrNull()
            save { it.copy(lastError = null, lastHash = hash ?: it.lastHash) }
            RestoreOutcome.Done(summary)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message ?: e.javaClass.simpleName
            save { it.copy(lastError = message) }
            RestoreOutcome.Failed(message)
        } finally {
            _progress.value = Progress.Idle
            running.unlock()
        }
    }

    // ---- Scheduling ---------------------------------------------------------

    private fun enqueueAuto(context: Context) {
        val request = OneTimeWorkRequestBuilder<WebDavBackupWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(AUTO_WORK, ExistingWorkPolicy.KEEP, request)
    }

    private fun reschedule(context: Context) {
        val s = _settings.value
        val wm = WorkManager.getInstance(context)
        if (s.configured && s.autoBackup) {
            val request = PeriodicWorkRequestBuilder<WebDavBackupWorker>(
                AUTO_PERIOD_HOURS, TimeUnit.HOURS,
                AUTO_PERIOD_HOURS / 4, TimeUnit.HOURS,
            )
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            wm.enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
        } else {
            wm.cancelUniqueWork(PERIODIC_WORK)
            wm.cancelUniqueWork(AUTO_WORK)
        }
    }

    private fun dueForCatchUp(s: Settings): Boolean =
        s.configured && s.autoBackup && System.currentTimeMillis() - s.lastBackupAt >= CATCH_UP_MILLIS

    private fun maybeContext(): Context? = appContext

    private var appContext: Context? = null

    // ---- Storage ------------------------------------------------------------

    private fun read(): Settings = Settings(
        url = prefs.getString(KEY_URL, "").orEmpty(),
        username = prefs.getString(KEY_USERNAME, "").orEmpty(),
        autoBackup = prefs.getBoolean(KEY_AUTO, true),
        lastBackupAt = prefs.getLong(KEY_LAST_AT, 0L),
        lastError = prefs.getString(KEY_LAST_ERROR, null),
        lastHash = prefs.getString(KEY_LAST_HASH, null),
        lastSnapshotDay = prefs.getString(KEY_LAST_SNAPSHOT_DAY, null),
    )

    private fun save(change: (Settings) -> Settings) {
        _settings.update(change)
        if (!this::prefs.isInitialized) return
        val s = _settings.value
        prefs.edit {
            putString(KEY_URL, s.url)
            putString(KEY_USERNAME, s.username)
            putBoolean(KEY_AUTO, s.autoBackup)
            putLong(KEY_LAST_AT, s.lastBackupAt)
            putString(KEY_LAST_ERROR, s.lastError)
            putString(KEY_LAST_HASH, s.lastHash)
            putString(KEY_LAST_SNAPSHOT_DAY, s.lastSnapshotDay)
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/** WorkManager entry point for both the exit trigger and the daily safety net. */
class WebDavBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        return when (val outcome = WebDavBackup.performBackup(applicationContext, force = false)) {
            is WebDavBackup.Outcome.Failed ->
                if (outcome.retryable && runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
            WebDavBackup.Outcome.Busy ->
                if (runAttemptCount < 2) Result.retry() else Result.success()
            else -> Result.success()
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
    }
}
