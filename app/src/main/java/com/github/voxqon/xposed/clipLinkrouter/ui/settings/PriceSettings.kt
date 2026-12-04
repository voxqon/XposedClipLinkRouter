package com.github.voxqon.xposed.clipLinkrouter.ui.settings

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.github.voxqon.xposed.clipLinkrouter.price.PROVIDER_LOGIN
import com.github.voxqon.xposed.clipLinkrouter.price.PriceConfig
import com.github.voxqon.xposed.clipLinkrouter.price.PriceField

internal data class VersionTaps(val count: Int = 0, val lastTap: Long = 0, val visible: Boolean = false) {
    fun onTap(now: Long): VersionTaps {
        if (visible) return VersionTaps()
        val next = if (now - lastTap in 0..2_000) count + 1 else 1
        return VersionTaps(next, now, next >= 5)
    }
}

@Composable
internal fun PriceConfigDialog(initial: PriceConfig, dismiss: () -> Unit, save: (PriceConfig, PriceConfig) -> Unit) {
    val context = LocalContext.current
    var draft by remember { mutableStateOf(initial) }
    val errors = draft.errors()
    val descriptions = listOf(
        Triple(PriceField.TOKEN, "令牌", "留空使用服务默认签名"),
        Triple(PriceField.AUTHORIZATION, "Authorization", "留空时用 Cookie 获取，一般无需填写"),
        Triple(PriceField.COOKIE, "Cookie", "查询所需的网页登录会话"),
        Triple(PriceField.PROXY, "代理", "留空直连，支持 HTTP 或 SOCKS5"),
    )
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("比价配置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("登录失效后，请在服务网页重新登录，再更新 Cookie。", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, PROVIDER_LOGIN.toUri())) }
                }) { Text("打开服务登录页") }
                for ((field, label, hint) in descriptions) {
                    val error = errors[field]
                    val value = when (field) {
                        PriceField.TOKEN -> draft.token
                        PriceField.AUTHORIZATION -> draft.authorization
                        PriceField.COOKIE -> draft.cookie
                        PriceField.PROXY -> draft.proxy
                    }
                    OutlinedTextField(
                        value = value,
                        onValueChange = {
                            draft = when (field) {
                                PriceField.TOKEN -> draft.copy(token = it)
                                PriceField.AUTHORIZATION -> draft.copy(authorization = it)
                                PriceField.COOKIE -> draft.copy(cookie = it)
                                PriceField.PROXY -> draft.copy(proxy = it)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(label) },
                        supportingText = { Text(error ?: hint) },
                        isError = error != null,
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = errors.isEmpty(), onClick = {
                save(draft.copy(token = draft.token.trim(), authorization = draft.authorization.trim(),
                    cookie = draft.cookie.trim(), proxy = draft.proxy.trim()), initial)
                dismiss()
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}
