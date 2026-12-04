package com.github.voxqon.xposed.clipLinkrouter.price

import com.github.voxqon.xposed.clipLinkrouter.core.extract.LinkExtractor
import com.github.voxqon.xposed.clipLinkrouter.core.model.Platform
import com.github.voxqon.xposed.clipLinkrouter.core.model.RuleSpec
import com.github.voxqon.xposed.clipLinkrouter.data.settings.AppSettings
import java.net.URI

internal class PriceProduct(val key: String, val taobaoShortUrl: String?) {
    companion object {
        private val taobaoShortHosts = setOf("m.tb.cn", "c.tb.cn", "e.tb.cn", "tb.cn")
        private val jdShortHosts = setOf("u.jd.com", "3.cn", "jingfen.jd.com")
        private val jdProductHosts = setOf("item.jd.com", "item.m.jd.com", "wq.jd.com", "kpl.m.jd.com", "pro.m.jd.com")
        private val tmallProductHosts = setOf("detail.tmall.com", "detail.m.tmall.com", "detail.tmall.hk", "detail.m.tmall.hk")
        private val platforms = setOf(Platform.JD, Platform.TAOBAO, Platform.TMALL)
        private val explicitShortLink = Regex("""https?://(?:[mce]\.)?tb\.cn/""", RegexOption.IGNORE_CASE)

        fun fromMatch(text: String, url: String?, rule: RuleSpec, tokenPlatform: Platform?, limit: Int): PriceProduct? {
            if (!rule.enabled || rule.platform !in platforms) return null
            if (url == null) {
                if (tokenPlatform !in platforms || text.length > limit) return null
                val embeddedUrl = LinkExtractor.extractFirst(text.replace("\\/", "/"), limit).firstUrl
                if (embeddedUrl != null) return fromMatch(text, embeddedUrl, rule, null, limit)
                return text.trim().takeIf(String::isNotEmpty)?.let { PriceProduct(it, null) }
            }
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            val host = LinkExtractor.hostOf(url)
            val path = uri.path.orEmpty()
            val hasPath = path.length > 1
            val query = uri.rawQuery.orEmpty()
            fun id(name: String) = query.split('&').any { it.substringBefore('=') == name &&
                it.substringAfter('=', "").matches(Regex("[0-9]+")) }
            if (host in taobaoShortHosts && hasPath && rule.platform in setOf(Platform.TAOBAO, Platform.TMALL)) {
                if (text.length > limit) return null
                val share = text.trim().takeIf { explicitShortLink.containsMatchIn(it) &&
                    LinkExtractor.extractFirst(it, limit).firstUrl == url } ?: url
                return PriceProduct(share, url.replaceFirst(Regex("^http:", RegexOption.IGNORE_CASE), "https:"))
            }
            val product = when (rule.platform) {
                Platform.JD -> when (host) {
                    "item.jd.com", "item.m.jd.com" -> path.matches(Regex("/(?:product/)?[0-9]+\\.html"))
                    "wq.jd.com" -> path.startsWith("/item/") && id("sku")
                    "kpl.m.jd.com" -> path == "/product" && id("wareId")
                    in jdShortHosts, "pro.m.jd.com" -> hasPath
                    else -> false
                }
                Platform.TAOBAO -> host in setOf("item.taobao.com", "h5.m.taobao.com") && hasPath && id("id")
                Platform.TMALL -> host in tmallProductHosts && hasPath && id("id")
                else -> false
            }
            return if (product) PriceProduct(url, null) else null
        }
    }
}

internal fun AppSettings.priceProduct(text: String, url: String?, rule: RuleSpec, tokenPlatform: Platform?) =
    if (enabled && backgroundListening && priceEnabled && priceConfig.usable() &&
        (url != null || koulingEnabled)) PriceProduct.fromMatch(text, url, rule, tokenPlatform, maxTextLength)
    else null
