package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.PositionAllocationSuggestion

/**
 * 把一次分仓测算固化成「当日建议」。
 *
 * 只有收盘复盘（或首次补建）才调用；盘中只读已保存的建议，保证建议仓位一天只动一次。
 */
object PositionAllocationDailyPolicy {
    fun suggestion(
        code: String,
        date: String,
        quantity: Double,
        recommendation: PositionAllocationRecommendation,
        priorBaseRatio: Double?,
    ): PositionAllocationSuggestion? {
        val ratio = recommendation.baseRatio ?: return null
        val base = recommendation.recommendedBaseQuantity ?: return null
        if (!quantity.isFinite() || quantity <= 0.0) return null
        return PositionAllocationSuggestion(
            code = code,
            computedDate = date,
            baseRatio = ratio,
            baseQuantityTarget = base,
            quantityAtCalc = quantity,
            confidence = recommendation.confidence,
            priorBaseRatio = priorBaseRatio,
            reasons = recommendation.reasons,
            dataGaps = recommendation.dataGaps,
        )
    }

    /**
     * 单日限幅的比较基准：跨日时用上一份建议的比例；同一天重跑时沿用那份建议记录的
     * 前一日比例，避免「当天重算 → 拿自己当基准 → 上限被吃掉」。
     */
    fun priorRatioFor(
        today: String,
        previous: PositionAllocationSuggestion?,
    ): Double? = when {
        previous == null -> null
        previous.computedDate == today -> previous.priorBaseRatio
        else -> previous.baseRatio
    }
}