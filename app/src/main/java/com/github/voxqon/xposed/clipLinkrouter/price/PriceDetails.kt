package com.github.voxqon.xposed.clipLinkrouter.price

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId

internal val priceZone: ZoneId = ZoneId.of("Asia/Shanghai")
internal fun priceDate(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(priceZone).toLocalDate()
internal fun money(amount: BigDecimal?) = amount?.let { "¥${it.setScale(2, RoundingMode.HALF_UP).toPlainString()}" } ?: "暂未获取"

internal enum class PriceStatus(val description: String) {
    LOADING("正在查询价格…"),
    SUCCESS("已获取价格"),
    NO_DATA("暂未获取价格或历史走势"),
    TIMEOUT("比价查询超时，请重新复制商品后重试"),
    AUTH_EXPIRED("比价登录已失效，请在设置中更新 Cookie 后重试"),
    NETWORK_ERROR("无法连接比价服务，请检查网络或代理"),
    FAILED("比价服务返回异常，请稍后重试"),
    STOPPED("比价查询已停止，请重新复制商品后重试"),
}

internal data class PricePoint(val time: Long, val amount: BigDecimal, val condition: String?, val hasTime: Boolean = true)
internal data class PriceOffer(val label: String?, val amount: BigDecimal?, val condition: String?)
internal data class PriceDetails(
    val name: String?, val current: BigDecimal?, val lowest: BigDecimal?, val lowestDate: LocalDate?,
    val average: BigDecimal?, val history: List<PricePoint>, val offers: List<PriceOffer>,
    val imageUrl: String? = null,
) {
    val hasPrices get() = current != null || lowest != null || average != null || history.isNotEmpty() || offers.any { it.amount != null }
    fun notificationText(): String = "当前价格：${money(current)}\n" +
        "已收录最低价：${money(lowest)}" + (lowestDate?.let { "（$it）" } ?: "")

    fun cacheJson() = JSONObject().apply {
        put("spName", name)
        put("currentPrice", current?.toPlainString())
        put("lowerPrice", lowest?.toPlainString())
        put("lowerDate", lowestDate?.toString())
        put("avgPrice60", average?.toPlainString())
        put("spPic", imageUrl)
        put("datePrice", JSONArray().apply {
            history.forEach {
                val time = if (it.hasTime) it.time else priceDate(it.time).toString()
                put(JSONArray().put(time).put(it.amount.toPlainString()).put(it.condition))
            }
        })
        put("PriceRemark", JSONObject().put("ListPriceDetail", JSONArray().apply {
            offers.forEach { put(JSONObject().put("ShowName", it.label).put("Price", it.amount?.toPlainString()).put("Tip", it.condition)) }
        }))
    }
}

internal fun PriceDetails?.hasHistory() = this != null && history.isNotEmpty()

internal data class PriceResult(val status: PriceStatus, val details: PriceDetails? = null)

internal object PriceParser {
    private val decimal = Regex("[0-9]{1,12}(?:\\.[0-9]{1,8})?")
    private val datePattern = Regex("^\\d{4}-\\d{2}-\\d{2}(?:[T ].*)?$")
    private val timestamp = Regex("[0-9]{10}(?:[0-9]{3})?")
    private val urls = Regex("(?:https?://|www\\.|//)[^\\s<>，。；、）】]+", RegexOption.IGNORE_CASE)
    private val sensitive = Regex("(?:\\b(?:authorization|basicAuth|set-cookie|cookie|token|ticket|password|api[_-]?key)\\b\\s*[:= ]|(?:%3A|%2F){2})", RegexOption.IGNORE_CASE)
    private val tags = Regex("<[^>]*>")
    private val whitespace = Regex("[\\s\\p{Cc}\\p{Cf}]+")
    private val imageFields = listOf("spPic", "spImage", "picUrl", "imageUrl", "imgUrl", "image", "pic")

    fun parse(body: JSONObject, protectedValues: Set<String> = emptySet()): PriceDetails {
        val data = body.optJSONObject("data") ?: body
        val single = data.optJSONObject("single")
        fun clean(value: Any?, limit: Int = 400): String? {
            val raw = value as? String ?: return null
            val text = whitespace.replace(tags.replace(raw.replace("&nbsp;", " ").replace("&amp;", "&"), " "), " ").trim()
            if (text.isEmpty() || sensitive.containsMatchIn(text) || protectedValues.any { secret ->
                    secret.isNotEmpty() && (text.equals(secret, true) || secret.length >= 4 &&
                        (text.contains(secret, true) || raw.contains(secret, true)))
                }) return null
            return urls.replace(text, "").trim().take(limit).ifBlank { null }
        }
        val history = if (data.opt("haveTrend")?.toString() == "0") emptyList() else {
            rows(data.opt("datePrice") ?: body.opt("datePrice")).mapNotNull { row ->
                val time = time(row.opt(0)) ?: return@mapNotNull null
                val amount = positive(row.opt(1)) ?: return@mapNotNull null
                PricePoint(time.millis, amount, clean(row.opt(2)), time.hasTime)
            }.sortedBy(PricePoint::time)
        }
        val lowest = firstPrice(data.opt("lowerPrice"), single?.opt("lowerjiage"), body.opt("lowerPrice"))
        val remarks = data.optJSONObject("PriceRemark") ?: body.optJSONObject("PriceRemark")
        val offers = remarks?.optJSONArray("ListPriceDetail")
        return PriceDetails(
            name = sequenceOf(data.opt("spName"), single?.opt("title"), body.opt("spName"))
                .firstNotNullOfOrNull { clean(it, 200) },
            current = firstPrice(data.opt("currentPrice"), single?.opt("jiage"), body.opt("currentPrice")),
            lowest = lowest,
            lowestDate = lowest?.let {
                sequenceOf(data.opt("lowerDate"), single?.opt("lowerdate"), body.opt("lowerDate"))
                    .firstNotNullOfOrNull(::time)?.let { priceDate(it.millis) }
            },
            average = firstPrice(data.opt("avgPrice60"), body.opt("avgPrice60")),
            history = history,
            offers = (0 until (offers?.length() ?: 0)).mapNotNull { index ->
                val row = offers?.optJSONObject(index) ?: return@mapNotNull null
                val offer = PriceOffer(clean(row.opt("ShowName")), positive(row.opt("Price")), clean(row.opt("Tip")))
                offer.takeIf { it.label != null || it.amount != null || it.condition != null }
            },
            imageUrl = sequenceOf(data, single, body).filterNotNull().flatMap { source ->
                imageFields.asSequence().mapNotNull { source.opt(it) as? String }
            }.firstNotNullOfOrNull { raw ->
                priceImageUrl(raw, protectedValues)?.toString()
            },
        )
    }

    private fun firstPrice(vararg fields: Any?) = fields.firstNotNullOfOrNull(::positive)

    private fun positive(value: Any?): BigDecimal? {
        if (value !is Number && value !is String) return null
        val text = value.toString().replace("¥", "").replace("￥", "").replace(",", "").trim()
        if (!decimal.matches(text)) return null
        return text.toBigDecimalOrNull()?.takeIf { it.signum() > 0 && it.setScale(2, RoundingMode.HALF_UP).signum() > 0 }
    }

    private data class RecordedTime(val millis: Long, val hasTime: Boolean)

    private fun time(value: Any?): RecordedTime? {
        val text = value?.toString()?.trim() ?: return null
        if (timestamp.matches(text)) return RecordedTime(text.toLong() * if (text.length == 10) 1_000 else 1, true)
        if (!datePattern.matches(text)) return null
        if (text.length > 10) {
            val iso = text.replaceFirst(' ', 'T')
            val exact = runCatching { OffsetDateTime.parse(iso).toInstant() }.getOrNull()
                ?: runCatching { LocalDateTime.parse(iso).atZone(priceZone).toInstant() }.getOrNull()
            if (exact != null) return RecordedTime(exact.toEpochMilli(), true)
        }
        return runCatching {
            RecordedTime(LocalDate.parse(text.take(10)).atStartOfDay(priceZone).toInstant().toEpochMilli(), false)
        }.getOrNull()
    }

    private fun rows(value: Any?): List<JSONArray> {
        if (value is JSONArray) return arrayRows(value)
        val text = (value as? String)?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        val wrapped = runCatching { JSONArray("[$text]") }.getOrNull()
        if (wrapped != null) {
            val first = wrapped.optJSONArray(0)
            return if (wrapped.length() == 1 && first != null && first.optJSONArray(0) != null) arrayRows(first)
            else arrayRows(wrapped)
        }
        val fragments = mutableListOf<JSONArray>()
        var quoted = false
        var escaped = false
        var depth = 0
        var start = 0
        text.forEachIndexed { index, ch ->
            when {
                escaped -> escaped = false
                quoted && ch == '\\' -> escaped = true
                ch == '"' -> quoted = !quoted
                quoted -> Unit
                ch == '[' -> { if (depth++ == 0) start = index }
                ch == ']' && depth > 0 && --depth == 0 -> {
                    runCatching { JSONArray(text.substring(start, index + 1)) }.getOrNull()?.let(fragments::add)
                }
            }
        }
        return fragments
    }

    private fun arrayRows(rows: JSONArray) = (0 until rows.length()).mapNotNull(rows::optJSONArray)
}
