package com.github.voxqon.xposed.clipLinkrouter.price

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private val imageDomains = setOf(
    "360buyimg.com", "jd.com", "alicdn.com", "tbcdn.cn", "taobaocdn.com", "tmall.com", "mmbres.manmanbuy.com",
)
private val redirects = setOf(301, 302, 303, 307, 308)

internal fun priceImageUrl(raw: String, protectedValues: Set<String> = emptySet()): HttpUrl? {
    val text = raw.trim().replace("&amp;", "&", ignoreCase = true)
    if (text.length > 2048) return null
    val url = (if (text.startsWith("//")) "https:$text" else text).toHttpUrlOrNull() ?: return null
    if (url.port != if (url.isHttps) 443 else 80) return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.encodedPath == "/" ||
        imageDomains.none { url.host == it || url.host.endsWith(".$it") }) return null
    if (protectedValues.any { secret -> secret.length >= 4 &&
            (url.encodedPath.contains(secret, true) || url.pathSegments.any { it.contains(secret, true) }) }) return null
    return url.newBuilder().scheme("https").query(null).fragment(null).build()
}

internal suspend fun loadPriceImage(url: String, proxy: String): Bitmap? = withContext(Dispatchers.IO) {
    withTimeoutOrNull(9_000) {
        try {
            val client = priceHttpClient(proxy)
            var target = priceImageUrl(url) ?: return@withTimeoutOrNull null
            repeat(3) {
                val request = Request.Builder().url(target).header("Accept", "image/*").build()
                val (location, bytes) = client.newCall(request).readPriceResponse { response ->
                    if (response.code in redirects) return@readPriceResponse response.header("Location") to null
                    val body = response.body
                    if (!response.isSuccessful || body?.contentType()?.type != "image") {
                        return@readPriceResponse null to null
                    }
                    val reader = body.source()
                    val data = if (reader.request(3L * 1024 * 1024 + 1)) null else reader.readByteArray()
                    null to data
                }
                if (bytes != null) {
                    return@withTimeoutOrNull ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                        val longestEdge = maxOf(info.size.width, info.size.height)
                        if (longestEdge > 640) {
                            val scale = 640.0 / longestEdge
                            decoder.setTargetSize((info.size.width * scale).roundToInt().coerceAtLeast(1),
                                (info.size.height * scale).roundToInt().coerceAtLeast(1))
                        }
                    }
                }
                val next = location?.let(target::resolve) ?: return@withTimeoutOrNull null
                target = priceImageUrl(next.toString()) ?: return@withTimeoutOrNull null
            }
            null
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
