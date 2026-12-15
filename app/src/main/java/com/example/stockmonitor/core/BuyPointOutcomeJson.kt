package com.example.stockmonitor.core

import org.json.JSONArray
import org.json.JSONObject

/** 买点盈亏结算的本地落盘格式；字段损坏时整条丢弃，不拿错数据参与复盘。 */
object BuyPointOutcomeJson {

    fun encode(items: List<BuyPointOutcome>): String {
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject().apply {
                    put("code", item.code)
                    put("name", item.name)
                    put("tier", item.tier.name)
                    put("entry_date", item.entryDate)
                    put("entry_price", item.entryPrice)
                    put(
                        "closes",
                        JSONArray().apply {
                            item.closes.forEach { close ->
                                put(
                                    JSONObject().apply {
                                        put("date", close.date)
                                        put("close", close.close)
                                    },
                                )
                            }
                        },
                    )
                    item.highPrice?.let { put("high_price", it) }
                    item.lowPrice?.let { put("low_price", it) }
                    put("settled", item.settled)
                    put("updated_date", item.updatedDate)
                },
            )
        }
        return array.toString()
    }

    fun decode(raw: String?): List<BuyPointOutcome> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val code = item.optString("code")
                    val entryDate = item.optString("entry_date")
                    val tier = runCatching { ObservationStage.valueOf(item.optString("tier")) }
                        .getOrNull()
                        ?.takeIf { it == ObservationStage.BUY_CANDIDATE || it == ObservationStage.NEAR_ENTRY }
                        ?: continue
                    val entryPrice = item.optDouble("entry_price", Double.NaN)
                    if (code.isBlank() || entryDate.isBlank()) continue
                    if (!entryPrice.isFinite() || entryPrice <= 0.0) continue
                    add(
                        BuyPointOutcome(
                            code = code,
                            name = item.optString("name", code),
                            tier = tier,
                            entryDate = entryDate,
                            entryPrice = entryPrice,
                            closes = decodeCloses(item.optJSONArray("closes")),
                            highPrice = item.optDouble("high_price", Double.NaN).takeIf { it.isFinite() },
                            lowPrice = item.optDouble("low_price", Double.NaN).takeIf { it.isFinite() },
                            settled = item.optBoolean("settled", false),
                            updatedDate = item.optString("updated_date"),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun decodeCloses(raw: JSONArray?): List<BuyPointClose> {
        if (raw == null) return emptyList()
        return buildList {
            for (index in 0 until raw.length()) {
                val item = raw.optJSONObject(index) ?: continue
                val date = item.optString("date")
                val close = item.optDouble("close", Double.NaN)
                if (date.isBlank() || !close.isFinite() || close <= 0.0) continue
                add(BuyPointClose(date = date, close = close))
            }
        }
    }
}