package com.github.voxqon.xposed.clipLinkrouter.price

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class PriceResponse(val code: Int, val body: String, val cookies: List<String> = emptyList(), val location: String? = null) {
    val successful get() = code in 200..299
}

internal fun interface PriceTransport { suspend fun execute(request: Request): PriceResponse }

internal class PriceLookup(val result: PriceResult, val updatedConfig: PriceConfig? = null)

internal class PriceClient(
    private val transportFactory: (PriceConfig) -> PriceTransport = ::httpTransport,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun lookup(product: PriceProduct, config: PriceConfig, allowed: () -> Boolean = { true }): PriceLookup {
        if (!config.usable() || !allowed()) return PriceLookup(PriceResult(PriceStatus.STOPPED))
        return try {
            val transport = transportFactory(config)
            val gated = PriceTransport { request ->
                if (!allowed()) throw LookupStopped()
                transport.execute(request)
            }
            withTimeoutOrNull(22_000) { Session(config, gated).lookup(product) }
                ?: PriceLookup(PriceResult(PriceStatus.TIMEOUT))
        } catch (_: LookupStopped) {
            PriceLookup(PriceResult(PriceStatus.STOPPED))
        } catch (_: InterruptedIOException) {
            PriceLookup(PriceResult(PriceStatus.TIMEOUT))
        } catch (_: IOException) {
            PriceLookup(PriceResult(PriceStatus.NETWORK_ERROR))
        } catch (_: IllegalArgumentException) {
            PriceLookup(PriceResult(PriceStatus.FAILED))
        }
    }

    private class LookupStopped : RuntimeException()

    private inner class Session(private val config: PriceConfig, private val http: PriceTransport) {
        private val signing = headerValue(config.token, "token").ifBlank { DEFAULT_PRICE_TOKEN }
        private var auth = headerValue(config.authorization, "authorization")
        private var cookie = headerValue(config.cookie, "cookie")
        private val protectedValues = mutableSetOf<String>()

        suspend fun lookup(product: PriceProduct): PriceLookup {
            protectedValues += product.key
            protectCredentials()
            val url = historyUrl(product.key)
            val page = try {
                http.execute(request(url).header("Referer", PROVIDER_HISTORY).header("Cookie", cookie).build())
            } catch (error: IOException) {
                if (!validAuthorization(auth)) throw error
                null // A supplied authorization remains usable if the page refresh fails.
            }
            if (page?.successful == true) {
                acceptCookies(page)
                extractAuthorization(page.body)?.let { auth = it; protectCredentials() }
            }
            if (!validAuthorization(auth) || cookie.isBlank()) {
                val status = when {
                    page?.code in REDIRECTS && page?.location?.contains("login", ignoreCase = true) == true ->
                        PriceStatus.AUTH_EXPIRED
                    page == null || !page.successful && page.code !in setOf(401, 402) -> PriceStatus.FAILED
                    else -> PriceStatus.AUTH_EXPIRED
                }
                return PriceLookup(PriceResult(status))
            }

            var result = query(product.key)
            if (!result.loginRequired && result.response.successful && result.body != null && !result.hasTrend) {
                val resolved = product.taobaoShortUrl?.let {
                    try { resolveShort(it) } catch (_: IOException) { null }
                }
                if (resolved != null && resolved != product.key) {
                    protectedValues += resolved
                    val retry = try { query(resolved) } catch (_: IOException) { null }
                    if (retry != null && (retry.loginRequired || retry.hasTrend ||
                                (!result.details().hasPrices && retry.details().hasPrices))) result = retry
                }
            }
            if (result.loginRequired) return PriceLookup(PriceResult(PriceStatus.AUTH_EXPIRED))
            if (!result.response.successful || !result.validBody) return PriceLookup(PriceResult(PriceStatus.FAILED))
            val details = result.details()
            val updated = config.copy(authorization = auth, cookie = cookie).takeIf { it != config && it.usable() }
            return PriceLookup(if (details.hasPrices) PriceResult(PriceStatus.SUCCESS, details)
                else PriceResult(PriceStatus.NO_DATA), updated)
        }

        private inner class Query(val response: PriceResponse) {
            val body = runCatching { JSONObject(response.body) }.getOrNull()
            private val code = body?.opt("code")?.toString()
            private val message = body?.opt("msg") ?: body?.opt("message")
            val loginRequired = response.code in setOf(401, 402) || response.body.trim() == "402" ||
                code in setOf("4", "402") || authMessage.containsMatchIn(message?.toString().orEmpty())
            val validBody = body != null && (code == null || code == "0")
            val hasTrend = validBody && (body?.optJSONObject("data") ?: body)?.opt("haveTrend")?.toString() == "1"
            fun details() = PriceParser.parse(if (validBody) requireNotNull(body) else JSONObject(), protectedValues)
        }

        private suspend fun query(key: String): Query {
            val form = sortedMapOf("method" to "getHistoryTrend", "key" to key, "t" to now().toString())
            val signature = signPriceForm(form, signing)
            protectedValues += signature
            val data = (form + ("token" to signature)).entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            val response = http.execute(request(API_URL)
                .header("Accept", "*/*").header("Authorization", auth).header("Cookie", cookie)
                .header("Origin", "https://tool.manmanbuy.com").header("Referer", historyUrl(key))
                .header("X-Requested-With", "XMLHttpRequest")
                .post(data.toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType()))
                .build())
            acceptCookies(response)
            return Query(response)
        }

        private fun protectCredentials() {
            protectedValues += signing
            protectedValues += auth.substringAfter(' ', "").trim()
            protectedValues += cookiePairs(cookie).values
            parseProxy(config.proxy)?.let { proxy ->
                proxy.username?.let(protectedValues::add)
                proxy.password?.let(protectedValues::add)
            }
        }

        private fun acceptCookies(response: PriceResponse) {
            cookie = mergePriceCookies(cookie, response.cookies)
            protectCredentials()
        }

        private suspend fun resolveShort(shortUrl: String): String? {
            var url = shortUrl.toHttpUrlOrNull() ?: return null
            repeat(4) {
                val host = url.host
                if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                    !listOf("tb.cn", "taobao.com", "tmall.com").any { host == it || host.endsWith(".$it") }) return null
                val response = http.execute(request(url.toString()).build()) // No account headers or Referer.
                if (response.code in REDIRECTS) {
                    url = response.location?.let(url::resolve) ?: return null
                    return@repeat
                }
                if (!response.successful) return null
                val html = response.body.replace("&amp;", "&", ignoreCase = true)
                val id = queryId.find(html)?.groupValues?.get(1) ?: embeddedId.find(html)?.groupValues?.get(1)
                    ?: url.queryParameter("id")?.takeIf { it.matches(Regex("[0-9]{5,}")) }
                return id?.let { "https://item.taobao.com/item.htm?id=$it" }
            }
            return null
        }
    }

    companion object {
        private const val API_URL = "https://tool.manmanbuy.com/api.ashx"
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val authMessage = Regex("登录|未授权|authorization|票据.*失效", RegexOption.IGNORE_CASE)
        private val queryId = Regex("[?&]id=([0-9]{5,})", RegexOption.IGNORE_CASE)
        private val embeddedId = Regex("""["'](?:itemId|item_id)["']\s*[:=]\s*["']?([0-9]{5,})""", RegexOption.IGNORE_CASE)
        private val input = Regex("""<input\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val ticketId = Regex("""\sid\s*=\s*["']ticket["']""", RegexOption.IGNORE_CASE)
        private val ticketValue = Regex("""\svalue\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        private fun extractAuthorization(html: String): String? {
            val tag = input.findAll(html).firstOrNull { ticketId.containsMatchIn(it.value) } ?: return null
            val ticket = ticketValue.find(tag.value)?.groupValues?.get(1)?.trim().orEmpty()
            if (ticket.length !in 5..4000) return null
            return "BasicAuth ${ticket.takeLast(4)}${ticket.dropLast(4)}".takeIf(::validAuthorization)
        }

        private fun request(url: String): Request.Builder = Request.Builder().url(url)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/154 Safari/537.36")

        private fun historyUrl(key: String) = "$PROVIDER_HISTORY?url=${encodePriceKey(key)}"
    }
}

private fun encodePriceKey(value: String) = URLEncoder.encode(value, "UTF-8")
    .replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

internal fun signPriceForm(form: Map<String, String>, token: String): String {
    val source = form.toSortedMap().entries.filter { it.value.isNotEmpty() }.joinToString("", token, token) { (k, v) ->
        encodePriceKey(k) + encodePriceKey(v)
    }
    return MessageDigest.getInstance("MD5").digest(source.uppercase(Locale.ROOT).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02X".format(Locale.ROOT, it) }
}

private fun mergePriceCookies(cookie: String, headers: List<String>): String {
    val values = cookiePairs(cookie).toMutableMap()
    for (header in headers) {
        val parts = header.split(';')
        val pair = cookiePairs(parts.first()).entries.firstOrNull() ?: continue
        if (pair.value.isBlank() || parts.drop(1).any { it.trim().equals("max-age=0", true) }) values.remove(pair.key)
        else if (pair.value.all { it in ' '..'~' }) values[pair.key] = pair.value
    }
    return values.entries.joinToString("; ") { "${it.key}=${it.value}" }.takeIf { it.length <= 16384 } ?: cookie
}

private val baseClient = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
    .callTimeout(7, TimeUnit.SECONDS).connectTimeout(5, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS)
    .build()

internal fun priceHttpClient(proxyUrl: String): OkHttpClient {
    val settings = parseProxy(proxyUrl)
    return if (settings == null) baseClient else baseClient.newBuilder().apply {
        proxy(Proxy(if (settings.socks) Proxy.Type.SOCKS else Proxy.Type.HTTP,
            InetSocketAddress.createUnresolved(settings.host, settings.port)))
        if (settings.username != null) proxyAuthenticator(Authenticator { _, response ->
            if (response.request.header("Proxy-Authorization") != null) null else response.request.newBuilder()
                .header("Proxy-Authorization", Credentials.basic(settings.username, settings.password.orEmpty(), Charsets.UTF_8)).build()
        })
    }.build()
}

private fun httpTransport(config: PriceConfig): PriceTransport {
    val client = priceHttpClient(config.proxy)
    return PriceTransport { request ->
        client.newCall(request).readPriceResponse {
            val source = it.body?.source()
            val body = if (source == null || !it.isSuccessful) "" else {
                if (source.request(2L * 1024 * 1024 + 1)) throw IllegalArgumentException("Response too large")
                source.readUtf8()
            }
            PriceResponse(it.code, body, it.headers("Set-Cookie"), it.header("Location"))
        }
    }
}

internal suspend fun <T> Call.readPriceResponse(read: (Response) -> T): T =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching { response.use(read) })
            }
        })
    }
