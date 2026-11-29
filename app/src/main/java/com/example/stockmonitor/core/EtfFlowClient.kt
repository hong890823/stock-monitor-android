package com.example.stockmonitor.core

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.Charset

/**
 * ETF 行情快照：腾讯行情（qt.gtimg.cn）一份报价里同时带价格、成交额、总份额、
 * 单位净值与溢价率——份额申赎方向的原料都在这里。
 */
data class EtfSnapshot(
    /** 不带交易所前缀的代码，如 510300。 */
    val code: String,
    val name: String,
    val price: Double,
    val prevClose: Double,
    val changePct: Double,
    /** 当日成交额（亿）。 */
    val turnoverYi: Double,
    /** 总份额（份）；逐日对比得出申赎方向。 */
    val totalShares: Double,
    /** 单位净值；null = 报价未带。 */
    val nav: Double?,
    /** 溢价率（%，腾讯口径 = 价格/净值-1）。 */
    val premiumPct: Double?,
    /** 行情日期 yyyy-MM-dd。 */
    val quoteDate: String,
)

/** 份额历史的一个点：按交易日记录，供「较上个交易日」净申赎对比。 */
data class EtfSharePoint(val date: String, val share: Double)

object EtfFlowClient {
    /** 宽基双标的（用户批准口径）：300 看大资金/蓝筹，创业板看成长/情绪。 */
    const val CODES = "sh510300,sz159915"

    private const val REFERER = "https://gu.qq.com/"
    private val gbk: Charset = Charset.forName("GBK")

    fun fetch(): List<EtfSnapshot> = parse(Http.getText("https://qt.gtimg.cn/q=$CODES", gbk, REFERER, 8_000))

    /** 解析腾讯行情文本（GBK 已由调用方解码）；字段口径见类注释，样本见 EtfFlowClientTest。 */
    fun parse(raw: String): List<EtfSnapshot> {
        val result = mutableListOf<EtfSnapshot>()
        for (line in raw.split(';')) {
            val body = line.substringAfter('=', "").trim().trim('"')
            if (body.isBlank()) continue
            val fields = body.split('~')
            // 字段布局到 78（净值）为止；不够说明不是 ETF 报价，直接跳过。
            if (fields.size < 79) continue
            val code = fields[2].trim()
            val price = fields[3].toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: continue
            val prevClose = fields[4].toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: continue
            val quoteTime = fields[30].trim()
            val quoteDate = if (quoteTime.length >= 8) {
                "${quoteTime.take(4)}-${quoteTime.substring(4, 6)}-${quoteTime.substring(6, 8)}"
            } else {
                ""
            }
            result.add(
                EtfSnapshot(
                    code = code,
                    name = fields[1].trim(),
                    price = price,
                    prevClose = prevClose,
                    changePct = fields[32].toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0,
                    turnoverYi = fields[37].toDoubleOrNull()
                        ?.takeIf { it.isFinite() && it >= 0 }
                        ?.div(10_000.0) ?: 0.0,
                    totalShares = fields[72].toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: 0.0,
                    nav = fields[78].toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 },
                    premiumPct = fields[77].toDoubleOrNull()?.takeIf { it.isFinite() },
                    quoteDate = quoteDate,
                ),
            )
        }
        return result
    }
}

/** ETF 份额日史的落盘格式：{code: [[date, share], ...]}，每码最多留 [MAX_DAYS] 天。 */
object EtfFlowJson {
    const val MAX_DAYS = 10

    fun encode(history: Map<String, List<EtfSharePoint>>): String {
        val root = JSONObject()
        history.forEach { (code, points) ->
            if (points.isEmpty()) return@forEach
            val array = JSONArray()
            points.forEach { point ->
                array.put(JSONArray().put(point.date).put(point.share))
            }
            root.put(code, array)
        }
        return root.toString()
    }

    fun decode(raw: String?): Map<String, List<EtfSharePoint>> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            val result = mutableMapOf<String, List<EtfSharePoint>>()
            for (code in root.keys()) {
                val array = root.optJSONArray(code) ?: continue
                val points = mutableListOf<EtfSharePoint>()
                for (i in 0 until array.length()) {
                    val pair = array.optJSONArray(i) ?: continue
                    val date = pair.optString(0)
                    val share = pair.optDouble(1, Double.NaN)
                    if (date.isBlank() || !share.isFinite() || share <= 0) continue
                    points.add(EtfSharePoint(date, share))
                }
                // 单点损坏只跳过该点；整体顺序按日期，保留最近 MAX_DAYS 天。
                if (points.isNotEmpty()) {
                    result[code] = points.sortedBy { it.date }.takeLast(MAX_DAYS)
                }
            }
            result
        }.getOrDefault(emptyMap())
    }
}
