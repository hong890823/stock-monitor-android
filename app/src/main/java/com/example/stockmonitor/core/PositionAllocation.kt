package com.example.stockmonitor.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

enum class PositionAllocationMode {
    NORMAL,
    RISK_OBSERVATION,
}

data class PositionAllocationConfig(
    val mode: PositionAllocationMode,
    val baseQuantityTarget: Double,
) {
    init {
        require(baseQuantityTarget.isFinite() && baseQuantityTarget >= 0.0) {
            "底仓目标必须是大于等于 0 的有限数字"
        }
    }

    companion object {
        fun normal(baseQuantityTarget: Double): PositionAllocationConfig =
            PositionAllocationConfig(PositionAllocationMode.NORMAL, baseQuantityTarget)

        fun riskObservation(): PositionAllocationConfig =
            PositionAllocationConfig(PositionAllocationMode.RISK_OBSERVATION, 0.0)
    }
}

/**
 * 系统建议分仓：每日收盘后用当日收盘数据算一次，次一交易日沿用。
 *
 * 只存「底仓目标股数」而不存滚动仓股数：滚动仓仍由当前持仓减底仓派生，
 * 盘中真实买卖不会让建议数量越算越偏。[priorBaseRatio] 用于单日限幅，
 * 避免建议随一天的行情来回跳。
 */
data class PositionAllocationSuggestion(
    val code: String,
    /** 计算日期（收盘日，yyyy-MM-dd）。 */
    val computedDate: String,
    val baseRatio: Double,
    val baseQuantityTarget: Double,
    /** 计算时的总持仓；只作解释，不参与后续派生。 */
    val quantityAtCalc: Double,
    val confidence: Int,
    /** 上一交易日的建议底仓比例，用于单日最多 ±10 个百分点。 */
    val priorBaseRatio: Double? = null,
    val reasons: List<String> = emptyList(),
    val dataGaps: List<String> = emptyList(),
) {
    fun toConfig(): PositionAllocationConfig = PositionAllocationConfig.normal(baseQuantityTarget)

    val rollingQuantityAtCalc: Double
        get() = (quantityAtCalc - baseQuantityTarget).coerceAtLeast(0.0)

    val summary: String
        get() = "建议底仓 ${formatSuggestionShares(baseQuantityTarget)} 股｜滚动仓 " +
            "${formatSuggestionShares(rollingQuantityAtCalc)} 股（${computedDate} 收盘）"
}

object PositionAllocationJson {
    fun encode(configs: Map<String, PositionAllocationConfig>): String {
        val root = JSONObject()
        configs.toSortedMap().forEach { (code, config) ->
            require(code.isNotBlank()) { "分仓配置缺少股票代码" }
            root.put(
                code,
                JSONObject()
                    .put("mode", config.mode.name)
                    .put("base_quantity_target", config.baseQuantityTarget),
            )
        }
        return root.toString()
    }

    fun decode(raw: String?): Map<String, PositionAllocationConfig> {
        if (raw.isNullOrBlank()) return emptyMap()
        val root = try {
            JSONObject(raw)
        } catch (error: JSONException) {
            throw IllegalArgumentException("分仓配置格式无效", error)
        }
        val result = linkedMapOf<String, PositionAllocationConfig>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val code = keys.next().trim()
            if (code.isBlank()) continue
            // 单条损坏只跳过该条：整表抛异常会让下一次保存用单条记录覆盖全部配置。
            val item = root.optJSONObject(code) ?: continue
            val mode = runCatching {
                PositionAllocationMode.valueOf(item.getString("mode"))
            }.getOrNull()
            if (mode == null) continue
            val target = runCatching { item.getDouble("base_quantity_target") }.getOrNull()
            if (target == null || !target.isFinite() || target < 0.0) continue
            result[code] = PositionAllocationConfig(mode, target)
        }
        return result
    }
}

object PositionAllocationSuggestionJson {
    fun encode(suggestions: Map<String, PositionAllocationSuggestion>): String {
        val root = JSONObject()
        suggestions.toSortedMap().forEach { (code, suggestion) ->
            require(code.isNotBlank()) { "分仓建议缺少股票代码" }
            root.put(
                code,
                JSONObject()
                    .put("computed_date", suggestion.computedDate)
                    .put("base_ratio", suggestion.baseRatio)
                    .put("base_quantity_target", suggestion.baseQuantityTarget)
                    .put("quantity_at_calc", suggestion.quantityAtCalc)
                    .put("confidence", suggestion.confidence)
                    .put("reasons", JSONArray(suggestion.reasons))
                    .put("data_gaps", JSONArray(suggestion.dataGaps))
                    .apply {
                        suggestion.priorBaseRatio?.let { put("prior_base_ratio", it) }
                    },
            )
        }
        return root.toString()
    }

    fun decode(raw: String?): Map<String, PositionAllocationSuggestion> {
        if (raw.isNullOrBlank()) return emptyMap()
        val root = try {
            JSONObject(raw)
        } catch (error: JSONException) {
            throw IllegalArgumentException("分仓建议格式无效", error)
        }
        val result = linkedMapOf<String, PositionAllocationSuggestion>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val code = keys.next().trim()
            if (code.isBlank()) continue
            val item = root.optJSONObject(code) ?: continue
            val date = item.optString("computed_date").trim()
            val ratio = runCatching { item.getDouble("base_ratio") }.getOrNull()
            val target = runCatching { item.getDouble("base_quantity_target") }.getOrNull()
            val quantity = runCatching { item.getDouble("quantity_at_calc") }.getOrNull()
            val confidence = item.optInt("confidence", 40)
            if (date.isBlank() || ratio == null || target == null || quantity == null) continue
            if (!ratio.isFinite() || ratio !in 0.0..1.0) continue
            if (!target.isFinite() || target < 0.0 || !quantity.isFinite() || quantity < 0.0) continue
            val prior = runCatching { item.getDouble("prior_base_ratio") }.getOrNull()
                ?.takeIf { it.isFinite() && it in 0.0..1.0 }
            result[code] = PositionAllocationSuggestion(
                code = code,
                computedDate = date,
                baseRatio = ratio,
                baseQuantityTarget = target,
                quantityAtCalc = quantity,
                confidence = confidence.coerceIn(0, 100),
                priorBaseRatio = prior,
                reasons = item.optJSONArray("reasons").toStringList(),
                dataGaps = item.optJSONArray("data_gaps").toStringList(),
            )
        }
        return result
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { index ->
            optString(index).takeIf { it.isNotBlank() }
        }
    }
}

private fun formatSuggestionShares(value: Double): String =
    if (value == value.toLong().toDouble()) value.toLong().toString()
    else "%.2f".format(java.util.Locale.CHINA, value)
