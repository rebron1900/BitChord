package com.music.bitchord.ui.components

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.lx.LxSources
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.materials.ExperimentalHazeMaterialsApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Which 落雪音源 alert is open. Anything other than null is drawn at the activity. */
sealed interface LxSourceDialog {
    data object ImportChoice : LxSourceDialog
    data object ImportUrl : LxSourceDialog
    data class Detail(val id: String) : LxSourceDialog
    data class DeleteConfirm(val id: String) : LxSourceDialog
}

/**
 * Hoisted to the activity for the same reason as [SourceEditorAlert]: the
 * Sources screen sits inside the subtree carrying `hazeSource`, where a
 * frosted card has nothing to sample, and its scrim could not cover the bars.
 */
@Stable
class LxSourceDialogState {
    var dialog by mutableStateOf<LxSourceDialog?>(null)
}

/**
 * All 落雪音源 dialogs in the app's own UIAlertController-style language
 * (frosted card, hairline rules, full-width stacked actions), matching the
 * rest of the settings alerts instead of Material's AlertDialog.
 */
@OptIn(ExperimentalHazeMaterialsApi::class)
@Composable
fun LxSourceDialogHost(
    state: LxSourceDialogState,
    hazeState: HazeState,
) {
    val dialog = state.dialog ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { LxSources.init(context) }
    val sources by store.state.collectAsStateWithLifecycle()
    val health by store.health.collectAsStateWithLifecycle()
    val performance by store.performance.collectAsStateWithLifecycle()
    val selectedId by store.selectedId.collectAsStateWithLifecycle()

    val dismiss = { state.dialog = null }
    BackHandler { dismiss() }

    when (dialog) {
        LxSourceDialog.ImportChoice -> {
            var busy by remember { mutableStateOf(false) }
            var error by remember { mutableStateOf<String?>(null) }
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
                if (uri != null) {
                    busy = true
                    error = null
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { store.importFile(uri) } }
                            .onSuccess { dismiss() }
                            .onFailure { error = it.message ?: "导入失败" }
                        busy = false
                    }
                }
            }
            AlertScaffold(hazeState = hazeState, onDismiss = { if (!busy) dismiss() }) {
                AlertHeader(
                    title = "导入落雪音源",
                    description = "从文件选择器或链接导入 .js 音源脚本",
                    error = error,
                )
                AlertRule()
                AlertAction(
                    label = "从文件选择器导入",
                    emphasised = true,
                    enabled = !busy,
                    onClick = {
                        picker.launch(
                            arrayOf("text/javascript", "text/plain", "application/javascript", "*/*"),
                        )
                    },
                )
                AlertRule()
                AlertAction(
                    label = "从链接导入",
                    emphasised = false,
                    enabled = !busy,
                    onClick = { state.dialog = LxSourceDialog.ImportUrl },
                )
                AlertRule()
                AlertAction(
                    label = stringResource(R.string.cancel),
                    emphasised = false,
                    enabled = !busy,
                    onClick = dismiss,
                )
            }
        }

        LxSourceDialog.ImportUrl -> {
            var url by remember { mutableStateOf("") }
            var busy by remember { mutableStateOf(false) }
            var error by remember { mutableStateOf<String?>(null) }
            val canSubmit = !busy && url.trim().startsWith("http")
            AlertScaffold(hazeState = hazeState, onDismiss = { if (!busy) dismiss() }) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 19.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "从链接导入音源",
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = 17.sp,
                            fontWeight = FontWeight.W600,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = "粘贴落雪音源 JS 脚本地址",
                        modifier = Modifier.padding(top = 4.dp, bottom = 14.dp),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 13.sp,
                            lineHeight = 17.sp,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                    )
                    PillTextField(
                        value = url,
                        onValueChange = {
                            url = it
                            error = null
                        },
                        placeholder = "https://…/source.js",
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = {
                            if (canSubmit) {
                                busy = true
                                error = null
                                scope.launch {
                                    runCatching {
                                        withContext(Dispatchers.IO) { store.importUrl(url.trim()) }
                                    }
                                        .onSuccess { dismiss() }
                                        .onFailure { error = it.message ?: "导入失败" }
                                    busy = false
                                }
                            }
                        }),
                    )
                    if (error != null) {
                        Text(
                            text = error.orEmpty(),
                            modifier = Modifier.padding(top = 10.dp),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                AlertRule()
                AlertAction(
                    label = if (busy) "导入中…" else "导入",
                    emphasised = true,
                    enabled = canSubmit,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) { store.importUrl(url.trim()) }
                            }
                                .onSuccess { dismiss() }
                                .onFailure { error = it.message ?: "导入失败" }
                            busy = false
                        }
                    },
                )
                AlertRule()
                AlertAction(
                    label = stringResource(R.string.cancel),
                    emphasised = false,
                    enabled = !busy,
                    onClick = dismiss,
                )
            }
        }

        is LxSourceDialog.Detail -> {
            val detail = sources.firstOrNull { it.id == dialog.id }
            if (detail == null) {
                dismiss()
                return
            }
            val detailIndex = sources.indexOfFirst { it.id == dialog.id }
            var busy by remember(detail.id) { mutableStateOf(false) }
            var error by remember(detail.id) { mutableStateOf<String?>(null) }
            val stateInfo = health[detail.id]
            val perf = performance[detail.id]
            val now = System.currentTimeMillis()
            val recentMs = perf?.recentTime(now)
            val cooling = perf?.coolingDown(now) == true
            val body = buildString {
                append(detail.summary)
                if (!detail.enabled) append(" · 已禁用")
                append("\n")
                stateInfo?.let { append(it.message ?: it.status.name); append("\n") }
                recentMs?.let { append("解析耗时 "); append(it); append(" ms"); append("\n") }
                if (cooling) append("冷却中，将排在其他音源之后\n")
                if (detail.origin.isNotBlank()) append("来源：").append(detail.origin)
            }.trim()
            AlertScaffold(hazeState = hazeState, onDismiss = { if (!busy) dismiss() }) {
                AlertHeader(
                    title = detail.name,
                    description = body,
                    error = error,
                )
                AlertRule()
                AlertAction(
                    label = if (detail.id == selectedId) "当前首选" else "设为首选",
                    emphasised = detail.id != selectedId,
                    enabled = detail.id != selectedId && !busy,
                    onClick = {
                        scope.launch {
                            runCatching { store.select(detail.id) }
                                .onFailure { error = it.message ?: "操作失败" }
                        }
                    },
                )
                AlertRule()
                AlertAction(
                    label = "上移",
                    emphasised = false,
                    enabled = detailIndex > 0 && !busy,
                    onClick = {
                        scope.launch {
                            runCatching { store.move(detail.id, -1) }
                                .onFailure { error = it.message ?: "操作失败" }
                        }
                    },
                )
                AlertRule()
                AlertAction(
                    label = "下移",
                    emphasised = false,
                    enabled = detailIndex in 0 until sources.lastIndex && !busy,
                    onClick = {
                        scope.launch {
                            runCatching { store.move(detail.id, 1) }
                                .onFailure { error = it.message ?: "操作失败" }
                        }
                    },
                )
                AlertRule()
                AlertAction(
                    label = if (busy) "正在检测…" else "检测此音源",
                    emphasised = false,
                    enabled = !busy,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            runCatching { store.checkAvailability(detail.id) }
                                .onFailure { error = it.message ?: "检测失败" }
                            busy = false
                        }
                    },
                )
                AlertRule()
                AlertAction(
                    label = "删除音源",
                    emphasised = false,
                    destructive = true,
                    enabled = !busy,
                    onClick = { state.dialog = LxSourceDialog.DeleteConfirm(detail.id) },
                )
                AlertRule()
                AlertAction(
                    label = "关闭",
                    emphasised = false,
                    enabled = !busy,
                    onClick = dismiss,
                )
            }
        }

        is LxSourceDialog.DeleteConfirm -> {
            val name = sources.firstOrNull { it.id == dialog.id }?.name ?: "该音源"
            var busy by remember(dialog.id) { mutableStateOf(false) }
            var error by remember(dialog.id) { mutableStateOf<String?>(null) }
            AlertScaffold(hazeState = hazeState, onDismiss = { if (!busy) dismiss() }) {
                AlertHeader(
                    title = "删除音源",
                    description = "确定删除「$name」吗？删除后可重新导入。",
                    error = error,
                )
                AlertRule()
                AlertAction(
                    label = "删除",
                    emphasised = false,
                    destructive = true,
                    enabled = !busy,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            runCatching { store.remove(dialog.id) }
                                .onSuccess { dismiss() }
                                .onFailure {
                                    error = it.message ?: "删除失败"
                                    busy = false
                                }
                        }
                    },
                )
                AlertRule()
                AlertAction(
                    label = stringResource(R.string.cancel),
                    emphasised = false,
                    enabled = !busy,
                    onClick = dismiss,
                )
            }
        }
    }
}

/** Centered title + body text shared by the 落雪 alerts, with an optional error line. */
@Composable
private fun AlertHeader(
    title: String,
    description: String?,
    error: String?,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 19.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontSize = 17.sp,
                fontWeight = FontWeight.W600,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        if (!description.isNullOrBlank()) {
            Text(
                text = description,
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
        }
        if (!error.isNullOrBlank()) {
            Text(
                text = error,
                modifier = Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
        }
    }
}
