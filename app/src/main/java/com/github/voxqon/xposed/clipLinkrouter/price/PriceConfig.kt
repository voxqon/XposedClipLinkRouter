package com.github.voxqon.xposed.clipLinkrouter.price

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

internal const val PROVIDER_HISTORY = "https://tool.manmanbuy.com/HistoryLowest.aspx"
internal const val PROVIDER_LOGIN = "https://home.manmanbuy.com/dist/login.html"
internal const val DEFAULT_PRICE_TOKEN = "c5c3f201a8e8fc634d37a766a0299218"

private val cookieName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
private val authorizationPattern = Regex("BasicAuth +[!-~]+", RegexOption.IGNORE_CASE)
internal fun headerValue(input: String, name: String): String =
    input.trim().replaceFirst(Regex("^$name\\s*:\\s*", RegexOption.IGNORE_CASE), "")

internal fun cookiePairs(header: String): Map<String, String> = buildMap {
    header.split(';').map(String::trim).filter(String::isNotEmpty).forEach { part ->
        val name = part.substringBefore('=').trim()
        if ('=' !in part || !cookieName.matches(name)) return@buildMap
        put(name, part.substringAfter('=').trim())
    }
}

internal fun validAuthorization(value: String) = authorizationPattern.matches(value)

internal enum class PriceField { TOKEN, AUTHORIZATION, COOKIE, PROXY }

data class PriceConfig(
    val token: String = "",
    val authorization: String = "",
    val cookie: String = "",
    val proxy: String = "",
) {
    override fun toString() = "PriceConfig(redacted)"

    internal fun errors(): Map<PriceField, String> = buildMap {
        val signing = headerValue(token, "token")
        val auth = headerValue(authorization, "authorization")
        val session = headerValue(cookie, "cookie")
        fun clean(value: String) = value.all { it in ' '..'~' }
        if (signing.isNotEmpty() && (signing.length > 512 || signing.any { it !in '!'..'~' })) {
            put(PriceField.TOKEN, "令牌应为一行不含空格的文本")
        }
        if (auth.isNotEmpty() && (auth.length > 4096 || !validAuthorization(auth))) {
            put(PriceField.AUTHORIZATION, "格式应为 BasicAuth 加空格和授权值")
        }
        if (session.isNotEmpty() && (session.length > 16384 || !clean(session) ||
                session.split(';').map(String::trim).filter(String::isNotEmpty).any {
                    '=' !in it || !cookieName.matches(it.substringBefore('=').trim())
                } || cookiePairs(session).values.none(String::isNotEmpty))) {
            put(PriceField.COOKIE, "请输入一行 Cookie 请求头，格式为 名称=值，多个字段用分号分隔")
        }
        if (proxy.isNotBlank() && parseProxy(proxy) == null) {
            put(PriceField.PROXY, "请输入 http:// 或 socks5:// 主机和端口，SOCKS5 不支持账号密码")
        }
    }

    internal fun usable() = errors().isEmpty() && headerValue(cookie, "cookie").isNotBlank()
}

internal class PriceProxy(val host: String, val port: Int, val socks: Boolean, val username: String?, val password: String?)

internal fun parseProxy(value: String): PriceProxy? = runCatching {
    val uri = URI(value.trim())
    val scheme = uri.scheme.lowercase(Locale.ROOT)
    val socks = scheme == "socks5" || scheme == "socks5h"
    if (!socks && scheme != "http") return null
    val host = uri.host?.removeSurrounding("[", "]") ?: return null
    if (uri.port !in 1..65535 || uri.rawQuery != null || uri.rawFragment != null ||
        uri.rawPath !in listOf("", "/") || socks && uri.rawUserInfo != null) return null
    val userInfo = uri.rawUserInfo?.split(':', limit = 2)?.map {
        URLDecoder.decode(it.replace("+", "%2B"), Charsets.UTF_8.name())
    }
    if (userInfo?.any { part -> part.any { it.isISOControl() } } == true ||
        userInfo?.firstOrNull()?.let { it.isBlank() || ':' in it } == true) return null
    PriceProxy(host, uri.port, socks, userInfo?.firstOrNull(), userInfo?.getOrNull(1))
}.getOrNull()
