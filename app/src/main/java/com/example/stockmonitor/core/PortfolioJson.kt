package com.example.stockmonitor.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * portfolio.json 的编解码（与 macOS 版字段名一致）。从 Store 抽出成纯函数以便单测：
 * 旧档没有纪律止损键（stop_loss_price / stop_loss_pct / holding_style）时解析为
 * 未设/未设/中线，无需迁移。
 */
internal object PortfolioJson {

    fun decode(raw: String?): Portfolio {
        val fallback = Portfolio()
        if (raw.isNullOrBlank()) return fallback
        return runCatching {
            val json = JSONObject(raw)
            val positions = mutableListOf<Position>()
            val array = json.optJSONArray("positions") ?: JSONArray()
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val code = item.optString("code")
                if (code.isBlank()) continue
                positions.add(
                    Position(
                        code = code,
                        name = item.optString("name", code),
                        quantity = item.optDouble("quantity", 0.0),
                        cost = item.optDouble("cost", 0.0),
                        stopLossPrice = if (item.has("stop_loss_price")) {
                            item.optDouble("stop_loss_price").takeIf { it.isFinite() && it > 0 }
                        } else {
                            null
                        },
                        stopLossPct = if (item.has("stop_loss_pct")) {
                            item.optDouble("stop_loss_pct").takeIf { it.isFinite() && it < 0 }
                        } else {
                            null
                        },
                        holdingStyle = runCatching {
                            HoldingStyle.valueOf(item.optString("holding_style", HoldingStyle.MID.name))
                        }.getOrDefault(HoldingStyle.MID),
                    ),
                )
            }
            // 新档带 available_capital_delta，此时忽略旧版钉死字段，免得被误当成新的校正。
            val hasDelta = json.has("available_capital_delta")
            Portfolio(
                totalCapital = json.optDouble("total_capital", 0.0),
                availableCapital = if (hasDelta) 0.0 else json.optDouble("available_capital", 0.0),
                initialEntryPct = json.optDouble("initial_entry_pct", 5.0),
                maxPositionPct = json.optDouble("max_position_pct", 20.0),
                positions = positions,
                availableCapitalOverride =
                    if (hasDelta) {
                        null
                    } else if (json.has("available_capital_override")) {
                        json.optDouble("available_capital_override").takeIf { it.isFinite() && it >= 0 }
                    } else {
                        null
                    },
                availableCapitalDelta = if (hasDelta) json.optDouble("available_capital_delta", 0.0) else 0.0,
            )
        }.getOrElse {
            android.util.Log.w("Store", "持仓解析失败，返回空组合（原数据未覆盖）", it)
            fallback
        }
    }

    fun encode(portfolio: Portfolio): JSONObject {
        val positions = JSONArray()
        portfolio.positions.forEach { position ->
            val item = JSONObject()
                .put("code", position.code)
                .put("name", position.name)
                .put("quantity", position.quantity)
                .put("cost", position.cost)
            // 未设置的止损字段不落键，保持旧档形态。
            position.stopLossPrice?.let { item.put("stop_loss_price", it) }
            position.stopLossPct?.let { item.put("stop_loss_pct", it) }
            item.put("holding_style", position.holdingStyle.name)
            positions.put(item)
        }
        return JSONObject()
            .put("total_capital", portfolio.totalCapital)
            // available_capital 只为兼容 macOS 版显示当前现金；取值以 available_capital_delta 为准。
            .put("available_capital", portfolio.resolvedAvailableCapital())
            .put("available_capital_delta", portfolio.availableCapitalDelta)
            .put("initial_entry_pct", portfolio.initialEntryPct)
            .put("max_position_pct", portfolio.maxPositionPct)
            .put("positions", positions)
    }
}
