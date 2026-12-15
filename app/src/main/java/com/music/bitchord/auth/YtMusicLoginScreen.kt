package com.music.bitchord.auth

import android.webkit.WebView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.netease.NeteaseProfile
import com.music.bitchord.ui.icons.SfIcons
import com.music.bitchord.ui.screens.RowDivider
import com.music.bitchord.ui.screens.SettingsGroup
import com.music.bitchord.ui.screens.SettingsPageTitle
import com.music.bitchord.ui.screens.SettingsRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class NeteaseLoginTab(val label: String, val subtitle: String) {
    QR("扫码登录", "使用网易云音乐 App 扫描二维码"),
    PHONE("手机号验证码", "手机号 + 短信验证码登录"),
    COOKIE("Cookie 登录", "粘贴网易云 MUSIC_U Cookie 登录"),
}

/**
 * NetEase account sign-in for the NetEase data-source build.
 *
 * The layout follows the app's settings cards: a grouped method picker, then a grouped
 * card holding the selected method. Successful login reports the same synthetic
 * `netease:<uid>` captured session to the existing account flow.
 */
@Composable
fun YtMusicLoginScreen(
    mode: WebSessionMode,
    initialCookie: String? = null,
    onCaptured: (CapturedSession) -> Unit,
    modifier: Modifier = Modifier,
    captureRequest: Int = 0,
    onCaptureUnavailable: () -> Unit = {},
    onPageReady: (Boolean) -> Unit = {},
    configureWebView: (WebView) -> Unit = {},
) {
    var tab by remember { mutableStateOf(NeteaseLoginTab.QR) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val currentOnCaptured by rememberUpdatedState(onCaptured)
    val currentOnPageReady by rememberUpdatedState(onPageReady)
    val scope = rememberCoroutineScope()

    fun finish(profile: NeteaseProfile) {
        busy = false
        currentOnPageReady(false)
        currentOnCaptured(
            CapturedSession(
                cookie = "netease:${profile.uid}",
                pageId = null,
                dataSyncId = profile.uid.toString(),
                authUser = null,
                visitorData = null,
                clientVersion = null,
                loggedIn = true,
            ),
        )
    }

    LaunchedEffect(Unit) { currentOnPageReady(true) }
    LaunchedEffect(captureRequest) {
        if (captureRequest == 0) return@LaunchedEffect
        val gateway = YtMusicRepository.neteaseGateway()
        val profile = runCatching { gateway.account() }.getOrNull()
        if (profile != null && gateway.sessions.state.value.loggedIn) finish(profile) else onCaptureUnavailable()
    }
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var cookieText by remember {
        mutableStateOf(initialCookie?.takeUnless { it.startsWith("netease:") }.orEmpty())
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        SettingsPageTitle("登录网易云音乐")

        SettingsGroup(header = "登录方式") {
            NeteaseLoginTab.entries.forEachIndexed { index, entry ->
                if (index > 0) RowDivider()
                SettingsRow(
                    icon = when (entry) {
                        NeteaseLoginTab.QR -> SfIcons.Person
                        NeteaseLoginTab.PHONE -> SfIcons.Phone
                        NeteaseLoginTab.COOKIE -> SfIcons.Key
                    },
                    title = entry.label,
                    subtitle = entry.subtitle,
                    value = if (entry == tab) "当前" else null,
                    onClick = { tab = entry; error = null },
                )
            }
        }

        error?.let {
            Text(
                text = it,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }

        SettingsGroup(header = tab.label) {
            when (tab) {
                NeteaseLoginTab.QR -> QrLoginPanel(onError = { error = it }, onProfile = ::finish)
                NeteaseLoginTab.PHONE -> Column(Modifier.padding(16.dp)) {
                    OutlinedTextField(
                        value = phone,
                        onValueChange = { phone = it.filter(Char::isDigit).take(11) },
                        label = { Text("手机号") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = code,
                            onValueChange = { code = it.filter(Char::isDigit).take(8) },
                            label = { Text("验证码") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.size(8.dp))
                        TextButton(
                            enabled = !busy && phone.length >= 6,
                            onClick = {
                                busy = true; error = null
                                scope.launch {
                                    runCatching { YtMusicRepository.neteaseGateway().sendPhoneCode(phone) }
                                        .onFailure { error = it.message ?: "验证码发送失败" }
                                    busy = false
                                }
                            },
                        ) { Text("发送验证码") }
                    }
                    Spacer(Modifier.height(14.dp))
                    Button(
                        enabled = !busy && phone.length >= 6 && code.isNotBlank(),
                        onClick = {
                            busy = true; error = null
                            scope.launch {
                                runCatching { YtMusicRepository.neteaseGateway().phoneLogin(phone, code) }
                                    .onSuccess(::finish)
                                    .onFailure { error = it.message ?: "登录失败"; busy = false }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (busy) "登录中…" else "登录") }
                }
                NeteaseLoginTab.COOKIE -> Column(Modifier.padding(16.dp)) {
                    OutlinedTextField(
                        value = cookieText,
                        onValueChange = { cookieText = it },
                        label = { Text("MUSIC_U Cookie") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = false,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "仅保存在本机加密存储中，不会写入日志。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(14.dp))
                    Button(
                        enabled = !busy && cookieText.contains("MUSIC_U="),
                        onClick = {
                            busy = true; error = null
                            scope.launch {
                                runCatching { YtMusicRepository.neteaseGateway().cookieLogin(cookieText) }
                                    .onSuccess(::finish)
                                    .onFailure { error = it.message ?: "Cookie 登录失败"; busy = false }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (busy) "登录中…" else "使用 Cookie 登录") }
                }
            }
        }
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun QrLoginPanel(onError: (String) -> Unit, onProfile: (NeteaseProfile) -> Unit) {
    var key by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("正在获取二维码…") }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        key = null
        status = "正在获取二维码…"
        val generated = runCatching { withContext(Dispatchers.IO) { YtMusicRepository.neteaseGateway().qrKey() } }
            .onFailure { onError(it.message ?: "获取二维码失败") }
            .getOrNull()
        if (generated == null) {
            status = "获取二维码失败"
            return@LaunchedEffect
        }
        key = generated
        status = "请使用网易云音乐 App 扫码"
        val deadline = System.currentTimeMillis() + 180_000L
        while (isActive && System.currentTimeMillis() < deadline) {
            delay(2_000L)
            val checked = runCatching {
                withContext(Dispatchers.IO) { YtMusicRepository.neteaseGateway().qrCheck(generated) }
            }.getOrNull() ?: continue
            when (checked.first) {
                800 -> { status = "二维码已过期，请刷新"; return@LaunchedEffect }
                801 -> status = "等待扫码"
                802 -> status = "已扫码，请在手机上确认"
                803 -> {
                    val profile = checked.second ?: continue
                    status = "登录成功"
                    onProfile(profile)
                    return@LaunchedEffect
                }
            }
        }
        if (System.currentTimeMillis() >= deadline) status = "二维码已过期，请刷新"
    }

    val qrText = key?.let { "https://music.163.com/login?codekey=$it" }
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp, horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (qrText != null) {
            QrCodeImage(qrText, Modifier.size(220.dp))
        } else {
            Spacer(Modifier.size(220.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text(status, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = { reload++ },
            shape = RoundedCornerShape(12.dp),
        ) { Text("刷新二维码") }
    }
}

@Composable
private fun QrCodeImage(text: String, modifier: Modifier = Modifier) {
    val matrix = remember(text) {
        runCatching {
            QRCodeWriter().encode(
                text,
                BarcodeFormat.QR_CODE,
                0,
                0,
                mapOf(
                    EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                    EncodeHintType.MARGIN to 1,
                ),
            )
        }.getOrNull()
    }
    if (matrix == null) {
        Text("二维码生成失败")
        return
    }
    val dark = MaterialTheme.colorScheme.onSurface
    val light = MaterialTheme.colorScheme.surface
    Canvas(modifier = modifier) {
        drawRect(light)
        val n = matrix.width
        val cell = size.minDimension / n
        for (x in 0 until n) {
            for (y in 0 until n) {
                if (matrix[x, y]) {
                    drawRect(
                        color = dark,
                        topLeft = Offset(x * cell, y * cell),
                        size = Size(cell + 0.5f, cell + 0.5f),
                    )
                }
            }
        }
    }
}
