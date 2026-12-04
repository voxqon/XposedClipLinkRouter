package com.github.voxqon.xposed.clipLinkrouter.price

import com.github.voxqon.xposed.clipLinkrouter.core.engine.RuleEngine
import com.github.voxqon.xposed.clipLinkrouter.core.extract.KoulingExtractor
import com.github.voxqon.xposed.clipLinkrouter.core.extract.LinkExtractor
import com.github.voxqon.xposed.clipLinkrouter.core.model.Platform
import com.github.voxqon.xposed.clipLinkrouter.data.settings.AppSettings
import com.github.voxqon.xposed.clipLinkrouter.ui.settings.VersionTaps
import com.github.voxqon.xposed.clipLinkrouter.ui.price.nearestPoint
import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.URLDecoder

class PriceComparisonTest {
    @Test fun `five consecutive version taps reveal controls then hide without saving`() {
        var taps = VersionTaps()
        repeat(4) { taps = taps.onTap(10_000 + 100L * it); assertFalse(taps.visible) }
        assertFalse(taps.onTap(14_000).visible)
        taps = taps.onTap(10_400)
        assertTrue(taps.visible)
        assertFalse(taps.onTap(10_500).visible)
    }

    @Test fun `supported products follow the matched rule and keep full short shares`() {
        val jd = listOf("https://item.jd.com/12345.html", "https://item.m.jd.com/product/12345.html",
            "https://u.jd.com/test", "https://3.cn/test", "https://wq.jd.com/item/view?sku=12345",
            "https://kpl.m.jd.com/product?wareId=12345")
        jd.forEach { assertEquals(it, candidate(it, Platform.JD)?.key) }
        val taobao = "https://item.taobao.com/item.htm?id=12345"
        val tmall = "https://detail.m.tmall.com/item.htm?id=12345"
        assertEquals(taobao, candidate(taobao, Platform.TAOBAO)?.key)
        assertEquals(tmall, candidate(tmall, Platform.TMALL)?.key)
        for (host in listOf("m.tb.cn", "c.tb.cn", "e.tb.cn")) {
            val share = "【淘宝】https://$host/h.aA?tk=X ¥A1b2C3¥ 打开淘宝"
            assertEquals(share, candidate(share, Platform.TAOBAO)?.key)
            assertEquals("https://$host/h.aA?tk=X", candidate(share, Platform.TAOBAO)?.taobaoShortUrl)
        }
        val token = "【京东】￥16:/xx1w22￥ 打开京东"
        assertEquals(token, candidate(token, Platform.JD)?.key)
        assertNull(candidate(token, Platform.JD, enabled = false))
        assertNull(candidate(jd[0], Platform.GENERIC))
        assertNull(candidate("https://item.jd.com.example.org/12345.html", Platform.JD))
        assertNull(candidate("https://mobile.yangkeduo.com/goods.html?goods_id=12345", Platform.GENERIC))
        assertNull(candidate("https://www.jd.com/", Platform.JD))
    }

    @Test fun `signed full share is sent first and authorized cookies never follow marketplace redirect`() = runTest {
        val full = "https://m.tb.cn/h.aA?tk=X ¥A1b2C3¥"
        val requests = mutableListOf<Request>()
        val result = PriceClient({ PriceTransport { req ->
            requests += req
            when (requests.size) {
                1 -> PriceResponse(200, """<input value="mock1234" type="hidden" id="ticket">""", listOf("sid=rotated; Path=/", "other=; Max-Age=0"))
                2 -> PriceResponse(200, """{"code":0,"data":{"haveTrend":0,"currentPrice":0}}""", listOf("tracking=refreshed"))
                3 -> PriceResponse(302, "", location = "https://item.taobao.com/item.htm?id=12345")
                4 -> PriceResponse(200, """<script>var data={"itemId":"12345"};</script>""")
                5 -> PriceResponse(200, GOOD_RESPONSE)
                else -> error("Unexpected request")
            }
        } }, { 1790856000000 }).lookup(PriceProduct(full, "https://m.tb.cn/h.aA?tk=X"),
            PriceConfig(token = "mock-seed", cookie = "sid=mock-session; other=mock-old"))
        assertEquals(full, requests[0].url.queryParameter("url"))
        assertEquals("sid=mock-session; other=mock-old", requests[0].header("Cookie"))
        assertEquals("BasicAuth 1234mock", requests[1].header("Authorization"))
        assertEquals("sid=rotated", requests[1].header("Cookie"))
        assertEquals(full, form(requests[1])["key"])
        assertEquals("FC2D2CD1BC055AD729CEEFD1569B0E15", form(requests[1])["token"])
        for (req in requests.subList(2, 4)) {
            assertNull(req.header("Authorization")); assertNull(req.header("Cookie")); assertNull(req.header("Referer"))
        }
        assertEquals("https://item.taobao.com/item.htm?id=12345", form(requests[4])["key"])
        assertEquals("sid=rotated; tracking=refreshed", requests[4].header("Cookie"))
        assertEquals(PriceStatus.SUCCESS, result.result.status)
        val details = requireNotNull(result.result.details)
        assertEquals("当前价格：¥110.00\n已收录最低价：¥88.00（2026-10-01）", details.notificationText())
        assertEquals(listOf("¥88.00", "¥99.00"), details.history.map { money(it.amount) })
        assertEquals("限时优惠，折后", details.history.first().condition)
        assertEquals("需领券", details.offers.single().condition)
        assertNull(details.name)
        assertEquals("sid=rotated; tracking=refreshed", result.updatedConfig?.cookie)
    }

    @Test fun `login errors no data and network failure preserve distinct safe states`() = runTest {
        val config = PriceConfig(cookie = "sid=mock-session", authorization = "Authorization: BasicAuth mock-auth")
        val product = PriceProduct("https://m.tb.cn/h.mock", "https://m.tb.cn/h.mock")
        suspend fun status(response: PriceResponse): PriceStatus {
            var count = 0
            val result = PriceClient({ PriceTransport {
                if (++count == 1) PriceResponse(200, "no ticket") else if (count == 2) response else PriceResponse(404, "")
            } }).lookup(product, config)
            if (result.result.status == PriceStatus.AUTH_EXPIRED) assertEquals(2, count)
            assertNull(result.result.details)
            return result.result.status
        }
        assertEquals(PriceStatus.AUTH_EXPIRED, status(PriceResponse(401, "")))
        assertEquals(PriceStatus.AUTH_EXPIRED, status(PriceResponse(200, "402")))
        assertEquals(PriceStatus.AUTH_EXPIRED, status(PriceResponse(200, """{"code":4,"msg":"登录失效"}""")))
        assertEquals(PriceStatus.FAILED, status(PriceResponse(200, "<html>error</html>")))
        assertEquals(PriceStatus.NO_DATA, status(PriceResponse(200, """{"haveTrend":0,"lowerPrice":0,"datePrice":[[1790856000000,100]]}""")))
        assertEquals(PriceStatus.NETWORK_ERROR, PriceClient({ PriceTransport { throw IOException("sid=mock-session") } })
            .lookup(product, config).result.status)
        assertEquals(PriceStatus.TIMEOUT, PriceClient({ PriceTransport { delay(40_000); error("not reached") } })
            .lookup(product, config).result.status)
        assertEquals(PriceStatus.STOPPED, PriceClient({ error("Invalid configuration must not start transport") })
            .lookup(product, PriceConfig(cookie = "bad cookie")).result.status)
    }

    @Test fun `optional default signing and authorization proxy validation`() {
        assertTrue(PriceConfig(cookie = "Cookie: sid=mock-session").usable())
        assertFalse(PriceConfig().usable())
        assertFalse(PriceConfig(cookie = "sid=mock-session", authorization = "Bearer mock-auth").usable())
        assertFalse(PriceConfig(cookie = "sid=mock-session\r\nX-Test: bad").usable())
        assertFalse(PriceConfig(cookie = "sid=mock-session", proxy = "socks5://user:pass@proxy.example:1080").usable())
        val proxy = parseProxy("http://user:p%3F%40%2B@proxy.example:8080")!!
        assertEquals("p?@+", proxy.password)
        assertFalse(PriceConfig(cookie = "sid=mock-session").toString().contains("mock-session"))
    }

    @Test fun `price gate requires enabled settings and leaves the routing match alone`() {
        val url = "https://item.jd.com/12345.html"
        val jd = RuleEngine.BUILTIN_GENERIC.copy(platform = Platform.JD)
        val enabled = AppSettings(priceEnabled = true, priceConfig = PriceConfig(cookie = "sid=mock-session"))
        assertNotNull(enabled.priceProduct(url, url, jd, null))
        assertNull(enabled.copy(priceEnabled = false).priceProduct(url, url, jd, null))
        assertNull(enabled.copy(priceConfig = PriceConfig()).priceProduct(url, url, jd, null))
        assertNull(enabled.copy(backgroundListening = false).priceProduct(url, url, jd, null))
        assertNull(enabled.copy(enabled = false).priceProduct(url, url, jd, null))
        assertNull(enabled.priceProduct(url, url, jd.copy(enabled = false), null))
        assertNull(enabled.priceProduct(url, url, RuleEngine.BUILTIN_GENERIC, null))
    }

    @Test fun `product images use a supported CDN and preserve only a safe location across cache reads`() {
        val body = JSONObject("""{"data":{"spPic":"https://alicdn.com.example.test/item.jpg",
            "single":{"picUrl":"//img.alicdn.com/product/pic.jpg?token=mock-secret#preview"},"currentPrice":99}}""")
        val details = PriceParser.parse(body)
        assertEquals("https://img.alicdn.com/product/pic.jpg", details.imageUrl)
        assertEquals(details.imageUrl, PriceParser.parse(details.cacheJson()).imageUrl)
        assertNull(priceImageUrl("https://user:password@img.alicdn.com/product/pic.jpg"))
        assertNull(priceImageUrl("https://img.alicdn.com/product/mock%2Dsecret/pic.jpg", setOf("mock-secret")))
        assertNull(priceImageUrl("http://127.0.0.1/private.jpg"))
    }

    @Test fun `chart selects the closest timestamp and can distinguish prices at the same time`() {
        val points = listOf(Offset(0f, .7f), Offset(.25f, .2f), Offset(.25f, .9f), Offset(1f, .5f))
        fun tap(x: Float, y: Float) = nearestPoint(points, Offset(x, y), 220f, 120f, 10f)
        assertEquals(0, tap(0f, 100f))
        assertEquals(1, tap(62f, 20f))
        assertEquals(2, tap(62f, 110f))
        assertEquals(2, tap(128f, 100f))
        assertEquals(3, tap(200f, 110f))
    }

    @Test fun `the chart retains recorded times and keeps date only records at date precision after caching`() {
        val data = JSONObject("""{"datePrice":[["2026-10-01",20],["2026-10-01 09:10:11",22],["2026-10-01T01:10:11Z",23]]}""")
        val details = PriceParser.parse(data)
        assertEquals(listOf(false, true, true), details.history.map { it.hasTime })
        assertEquals(9 * 3_600_000L + 10 * 60_000L + 11_000L, details.history[1].time - details.history[0].time)
        assertEquals(details.history[1].time, details.history[2].time)
        assertEquals(details.history, PriceParser.parse(details.cacheJson()).history)
    }

    private fun candidate(text: String, platform: Platform, enabled: Boolean = true): PriceProduct? {
        val url = LinkExtractor.extractFirst(text).firstUrl
        return PriceProduct.fromMatch(text, url, RuleEngine.BUILTIN_GENERIC.copy(platform = platform, enabled = enabled),
            if (url == null) KoulingExtractor.extractFirst(text)?.platformHint else null, 2000)
    }

    private fun form(request: Request): Map<String, String> = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        .split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }

    companion object {
        private const val GOOD_RESPONSE = """{"code":0,"data":{"spName":"mock-session","haveTrend":1,"currentPrice":"¥110","lowerPrice":88,"lowerDate":"2026-10-01","avgPrice60":102,"datePrice":"[1790942400000,99,\"满199减20\"],[\"bad\",200],[1790856000000,88,\"限时优惠，折后\"],[1790856000000,0]","PriceRemark":{"ListPriceDetail":[{"ShowName":"券后价","Price":"￥99.00","Tip":"需领券"}]}}}"""
    }
}
