package com.music.bitchord.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.backup.WebDavBackup
import com.music.bitchord.ui.components.ConfirmationAlert
import com.music.bitchord.ui.components.FieldConfig
import com.music.bitchord.ui.components.IosSwitch
import com.music.bitchord.ui.components.ServerEditorHost
import dev.chrisbanes.haze.HazeState
import com.music.bitchord.ui.icons.SfIcons

/** Settings → Backup and Restore's row for WebDAV backup. */
@Composable
internal fun WebDavBackupSettingsRow(title: String, onClick: () -> Unit) {
    val settings by WebDavBackup.settings.collectAsStateWithLifecycle()
    SettingsRow(
        icon = SfIcons.Cloud,
        title = title,
        subtitle = stringResource(R.string.webdav_backup_row_subtitle),
        value = when {
            !settings.configured -> stringResource(R.string.off)
            !settings.autoBackup -> stringResource(R.string.webdav_auto_off)
            settings.lastError != null -> stringResource(R.string.webdav_backup_failed_short)
            else -> stringResource(R.string.webdav_backup_on)
        },
        onClick = onClick,
    )
}

/**
 * Settings → Backup and Restore → WebDAV backup: server, last result, manual
 * backup/restore, and the silent automatic backup switch.
 *
 * The server editor is raised to MainActivity for the same frosted-alert
 * reason as the music WebDAV editor; restore and removal are confirmed there
 * too, because both overwrite or forget data.
 */
@Composable
fun WebDavBackupScreen(
    contentPadding: PaddingValues,
    alerts: WebDavBackupAlerts,
    modifier: Modifier = Modifier,
) {
    val onEditServer: () -> Unit = { alerts.editing = true }
    val onConfirmRestore: () -> Unit = { alerts.restoring = true }
    val onConfirmDisconnect: () -> Unit = { alerts.disconnect = true }
    val context = LocalContext.current
    val settings by WebDavBackup.settings.collectAsStateWithLifecycle()
    val progress by WebDavBackup.progress.collectAsStateWithLifecycle()
    val result by WebDavBackup.result.collectAsStateWithLifecycle()

    val running = progress != WebDavBackup.Progress.Idle
    val configured = settings.configured

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
    ) {
        SettingsPageTitle(stringResource(R.string.webdav_backup_title))

        SettingsGroup(topSpacing = 0.dp) {
            SettingsRow(
                icon = SfIcons.Cloud,
                title = stringResource(R.string.webdav_server_title),
                subtitle = when {
                    !configured -> stringResource(R.string.webdav_server_not_set)
                    settings.username.isBlank() -> settings.url
                    else -> "${settings.username} · ${settings.url}"
                },
                value = stringResource(if (configured) R.string.webdav_edit else R.string.webdav_set_up),
                enabled = !running,
                onClick = onEditServer,
            )
        }

        SettingsGroup(
            footer = if (running) {
                stringResource(
                    when (progress) {
                        WebDavBackup.Progress.Downloading -> R.string.webdav_restore_downloading
                        WebDavBackup.Progress.Restoring -> R.string.drive_backup_restoring
                        else -> R.string.webdav_backup_uploading
                    },
                )
            } else null,
        ) {
            SettingsRow(
                icon = if (settings.lastBackupAt > 0 && settings.lastError == null) {
                    SfIcons.CloudDone
                } else {
                    SfIcons.Cloud
                },
                title = stringResource(R.string.webdav_last_backup),
                value = if (settings.lastBackupAt > 0) {
                    formatWhen(context, settings.lastBackupAt)
                } else {
                    stringResource(R.string.drive_backup_never)
                },
                subtitle = if (running) null else when (val r = result) {
                    is WebDavBackup.Result.Uploaded -> stringResource(R.string.webdav_backed_up_done)
                    is WebDavBackup.Result.Restored -> stringResource(
                        R.string.webdav_restore_done,
                        context.countOfMonths(r.summary.months),
                    )
                    is WebDavBackup.Result.Failed -> stringResource(
                        if (r.restoring) R.string.webdav_restore_failed else R.string.webdav_sync_failed,
                        r.message,
                    )
                    null -> settings.lastError?.let { stringResource(R.string.webdav_sync_failed, it) }
                },
            )
        }

        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp)) {
            PrimaryButton(
                text = stringResource(R.string.webdav_backup_now),
                enabled = configured && !running,
                onClick = {
                    WebDavBackup.clearResult()
                    WebDavBackup.backupNow()
                },
            )
        }

        SettingsGroup {
            SettingsRow(
                icon = SfIcons.CloudUpload,
                title = stringResource(R.string.webdav_auto_title),
                subtitle = stringResource(R.string.webdav_auto_subtitle),
                trailing = {
                    IosSwitch(
                        checked = settings.autoBackup,
                        onCheckedChange = WebDavBackup::setAutoBackup,
                    )
                },
                onClick = { WebDavBackup.setAutoBackup(!settings.autoBackup) },
            )
        }
        Text(
            text = stringResource(R.string.webdav_auto_footer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )

        SettingsGroup(header = stringResource(R.string.drive_restore_header)) {
            SettingsRow(
                icon = SfIcons.FileDownload,
                title = stringResource(R.string.webdav_restore_title),
                subtitle = stringResource(R.string.webdav_restore_subtitle),
                enabled = configured && !running,
                onClick = onConfirmRestore,
            )
        }

        if (configured) {
            SettingsGroup(footer = stringResource(R.string.webdav_disconnect_footer)) {
                SettingsRow(
                    icon = SfIcons.Warning,
                    title = stringResource(R.string.webdav_disconnect_title),
                    value = stringResource(R.string.webdav_disconnect_action),
                    enabled = !running,
                    onClick = onConfirmDisconnect,
                )
            }
        }

        Text(
            text = stringResource(R.string.webdav_backup_footer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
        )
    }
}

/**
 * The WebDAV backup page's root-level state: one holder so the app root's
 * composable stays under the JVM method-size limit, and all its frosted
 * alerts live in one host ([WebDavBackupAlertsHost]).
 */
@Stable
class WebDavBackupAlerts {
    var editing by mutableStateOf(false)
    var restoring by mutableStateOf(false)
    var disconnect by mutableStateOf(false)
}

/**
 * Draws the WebDAV backup editor and its two confirmations at the app root,
 * where the frosted haze layer is. Mounted once from MainActivity.
 */
@Composable
fun WebDavBackupAlertsHost(alerts: WebDavBackupAlerts, hazeState: HazeState) {
    val context = LocalContext.current
    if (alerts.editing) {
        BackHandler { alerts.editing = false }
        val s = WebDavBackup.settings.value
        ServerEditorHost(
            hazeState = hazeState,
            title = stringResource(R.string.webdav_backup_title),
            description = stringResource(R.string.webdav_backup_editor_description),
            fields = listOf(
                FieldConfig(
                    initial = s.url,
                    placeholder = stringResource(R.string.webdav_backup_url_hint),
                    keyboardType = KeyboardType.Uri,
                ),
                FieldConfig(
                    initial = s.username,
                    placeholder = stringResource(R.string.username),
                ),
                FieldConfig(
                    initial = WebDavBackup.password(),
                    placeholder = stringResource(R.string.password),
                    keyboardType = KeyboardType.Password,
                    isPassword = true,
                ),
            ),
            canSubmit = { it[0].isNotBlank() },
            testFailedRes = R.string.webdav_test_failed,
            onTest = { (url, username, password) ->
                WebDavBackup.testConnection(url.trim(), username.trim(), password)
            },
            onSave = { (url, username, password) ->
                WebDavBackup.setConfig(url.trim(), username.trim(), password)
                alerts.editing = false
            },
            onDismiss = { alerts.editing = false },
        )
    }
    if (alerts.restoring) {
        ConfirmationAlert(
            hazeState = hazeState,
            title = stringResource(R.string.webdav_restore_confirm_title),
            description = stringResource(R.string.webdav_restore_confirm_body),
            confirmLabel = stringResource(R.string.webdav_restore_action),
            onConfirm = {
                WebDavBackup.clearResult()
                WebDavBackup.restoreNow()
                alerts.restoring = false
            },
            onDismiss = { alerts.restoring = false },
        )
    }
    if (alerts.disconnect) {
        ConfirmationAlert(
            hazeState = hazeState,
            title = stringResource(R.string.webdav_disconnect_confirm_title),
            description = stringResource(R.string.webdav_disconnect_confirm_body),
            confirmLabel = stringResource(R.string.disconnect),
            onConfirm = {
                WebDavBackup.clearConfig()
                alerts.disconnect = false
            },
            onDismiss = { alerts.disconnect = false },
        )
    }
}
