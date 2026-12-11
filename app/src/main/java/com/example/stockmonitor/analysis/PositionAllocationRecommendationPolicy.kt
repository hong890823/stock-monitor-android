package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.PositionAllocationMode
import kotlin.math.abs

data class PositionAllocationRecommendationInput(
    val quantity: Double,
    val technicalScore: Int? = null,
    val technicalAllowsAdd: Boolean? = null,
    val trendWeak: Boolean = false,
    val majorTrend: MajorTrend? = null,
    val fundamentalLevel: HealthLevel? = null,
    val positionPct: Double? = null,
    val maxPositionPct: Double? = null,
    /** 大盘环境：强/弱只调整一档，不改变基本面定下的持有价值判断。 */
    val marketRegime: MarketRegime? = null,
    /** 板块环境：与大盘同向时一起算一档，不重复叠加。 */
    val sectorRegime: MarketRegime? = null,
    /** 上一交易日建议底仓比例；有值时单日最多调整 ±10 个百分点。 */
    val previousBaseRatio: Double? = null,
)

data class PositionAllocationRecommendation(
    val mode: PositionAllocationMode,
    val baseRatio: Double?,
    val recommendedBaseQuantity: Double?,
    val recommendedRollingQuantity: Double?,
    val confidence: Int,
    val reasons: List<String>,
    val dataGaps: List<String>,
) {
    val summary: String
        get() = if (mode == PositionAllocationMode.RISK_OBSERVATION) {
            "风险观察模式"
        } else if (baseRatio == null || recommendedBaseQuantity == null || recommendedRollingQuantity == null) {
            "建议待确认"
        } else {
            "普通模式｜参考底仓 ${(baseRatio * 100).toInt()}%｜建议底仓 ${recommendedBaseQuantity.toLong()} 股｜滚动仓 ${recommendedRollingQuantity.toLong()} 股"
        }
}

object PositionAllocationRecommendationPolicy {
    /** 单日底仓比例最大变动；防止建议跟随一天行情来回跳。 */
    const val MAX_DAILY_RATIO_STEP = 0.10

    private const val MIN_BASE_RATIO = 0.20
    private const val MAX_BASE_RATIO = 0.70

    /** 基本面数据缺失时的起步比例：中性偏低，保证每只持仓都有默认分仓。 */
    private const val DEFAULT_BASE_RATIO = 0.45

    fun recommend(input: PositionAllocationRecommendationInput): PositionAllocationRecommendation {
        val quantity = input.quantity.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val mode = PositionAllocationMode.NORMAL
        var ratio: Double? = when (input.fundamentalLevel) {
            HealthLevel.ALERT -> 0.25
            HealthLevel.NEUTRAL -> 0.40
            HealthLevel.SOUND -> 0.60
            null -> DEFAULT_BASE_RATIO
        }
        var confidence = 40
        val reasons = mutableListOf<String>()
        val dataGaps = mutableListOf<String>()

        when (input.fundamentalLevel) {
            HealthLevel.ALERT -> {
                confidence += 30
                reasons += "基本面亮红灯，需单独复核持有价值；不自动清零底仓计划。"
            }
            HealthLevel.NEUTRAL -> {
                confidence += 15
                reasons += "基本面为中性观察，底仓比例下调，滚动仓保持轻量。"
            }
            HealthLevel.SOUND -> {
                confidence += 20
                reasons += "基本面未见恶化，可以保留核心底仓。"
            }
            null -> {
                reasons += "基本面健康等级暂缺，先按 ${(DEFAULT_BASE_RATIO * 100).toInt()}% 起步；补齐后次日校准。"
                dataGaps += "基本面健康等级暂缺"
            }
        }

        val trendRisk = input.trendWeak || input.majorTrend == MajorTrend.DOWN
        val marketWeak = input.marketRegime in setOf(MarketRegime.WEAK, MarketRegime.COLLAPSE)
        val sectorWeak = input.sectorRegime in setOf(MarketRegime.WEAK, MarketRegime.COLLAPSE)
        val environmentRisk = marketWeak || sectorWeak
        val strongTier = !trendRisk && !environmentRisk &&
            input.marketRegime == MarketRegime.BULL &&
            input.technicalAllowsAdd == true &&
            (input.technicalScore ?: 0) >= 70

        // 环境/趋势只动一档（±10 个百分点）；弱环境优先，不和强势信号相互抵消。
        when {
            trendRisk || environmentRisk -> {
                ratio = ratio?.minus(MAX_DAILY_RATIO_STEP)
                confidence += 18
                reasons += "大盘/板块偏弱或个股趋势走弱，底仓比例下调一档；技术风险不等于持有价值判断。"
            }
            strongTier -> {
                ratio = ratio?.plus(MAX_DAILY_RATIO_STEP)
                confidence += 12
                reasons += "大盘向上且技术面允许加仓，底仓比例上调一档。"
            }
            else -> {
                if (input.marketRegime == null && input.sectorRegime == null) {
                    dataGaps += "大盘/板块环境暂缺"
                }
            }
        }

        if (!trendRisk) {
            when {
                input.technicalScore == null -> dataGaps += "技术评分暂缺"
                input.technicalScore >= 75 && input.technicalAllowsAdd == true -> {
                    confidence += 10
                    reasons += "技术评分较高且趋势允许加仓，可评估滚动仓操作。"
                }
                input.technicalScore >= 60 -> {
                    confidence += 6
                    reasons += "技术面处于可观察区间，可结合价格评估滚动操作。"
                }
                input.technicalScore < 45 -> {
                    confidence += 6
                    reasons += "技术评分偏低，暂缓新增滚动操作；分仓计划不随评分自动改变。"
                }
            }
            if (input.technicalScore != null) confidence += 4
        }

        val positionPct = input.positionPct?.takeIf { it.isFinite() && it >= 0.0 }
        val maxPositionPct = input.maxPositionPct?.takeIf { it.isFinite() && it > 0.0 }
        if (ratio != null && positionPct != null && maxPositionPct != null && positionPct >= maxPositionPct * 0.90) {
            ratio = minOf(ratio, 0.30)
            confidence += 10
            reasons += "当前持仓接近单股上限，建议避免继续集中。"
        }

        val previous = input.previousBaseRatio?.takeIf { it.isFinite() && it in 0.0..1.0 }
        if (ratio != null && previous != null) {
            val uncapped = ratio
            ratio = previous + (uncapped - previous).coerceIn(-MAX_DAILY_RATIO_STEP, MAX_DAILY_RATIO_STEP)
            if (abs(ratio - uncapped) > 1e-9) {
                reasons += "单日底仓比例最多调整 ${(MAX_DAILY_RATIO_STEP * 100).toInt()} 个百分点，" +
                    "本次从 ${(uncapped * 100).toInt()}% 收敛到 ${(ratio * 100).toInt()}%。"
            }
        }

        ratio = ratio?.coerceIn(MIN_BASE_RATIO, MAX_BASE_RATIO)
        confidence = confidence.coerceIn(20, 95)
        val baseQuantity = ratio?.let {
            minOf(quantity, kotlin.math.floor(quantity * it / 100.0 + 0.5) * 100.0)
        }
        return PositionAllocationRecommendation(
            mode = mode,
            baseRatio = ratio,
            recommendedBaseQuantity = baseQuantity,
            recommendedRollingQuantity = baseQuantity?.let { (quantity - it).coerceAtLeast(0.0) },
            confidence = confidence,
            reasons = reasons.distinct(),
            dataGaps = dataGaps.distinct(),
        )
    }
}
