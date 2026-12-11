package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.Position
import com.example.stockmonitor.core.PositionAllocationConfig
import com.example.stockmonitor.core.PositionAllocationMode
import com.example.stockmonitor.core.PositionAllocationSuggestion
import kotlin.math.abs

data class PositionAllocation(
    val totalQuantity: Double,
    val baseQuantityTarget: Double?,
    val baseQuantity: Double,
    val rollingQuantity: Double,
    val riskObservationQuantity: Double,
    val configured: Boolean,
    val mode: PositionAllocationMode?,
) {
    val displayText: String
        get() = if (!configured) {
            "分仓未设置（暂列观察）"
        } else if (mode == PositionAllocationMode.RISK_OBSERVATION) {
            "风险观察仓 ${formatAllocationShares(riskObservationQuantity)} 股"
        } else {
            "底仓 ${formatAllocationShares(baseQuantity)} 股｜滚动仓 ${formatAllocationShares(rollingQuantity)} 股"
        }
}

enum class PositionAllocationSource {
    MANUAL,
    DAILY_SUGGESTION,
    NONE,
}

/**
 * 最终生效的分仓口径：手动配置优先；未配置时使用每日收盘生成的系统建议。
 * [suggestion] 同时保留下来，供界面显示日期、依据和「手动值偏离建议」提示。
 */
data class ResolvedPositionAllocation(
    val allocation: PositionAllocation,
    val source: PositionAllocationSource,
    val suggestion: PositionAllocationSuggestion? = null,
) {
    val displayText: String
        get() = when (source) {
            PositionAllocationSource.MANUAL -> allocation.displayText + "（手动设置）"
            PositionAllocationSource.DAILY_SUGGESTION ->
                allocation.displayText + (suggestion?.let { "（系统建议，${it.computedDate} 收盘）" } ?: "（系统建议）")
            PositionAllocationSource.NONE -> allocation.displayText
        }

    /** 手动底仓与建议底仓相差至少一手时，提示偏离，但不改手动值。 */
    val manualDeviationText: String?
        get() {
            if (source != PositionAllocationSource.MANUAL) return null
            val manualBase = allocation.baseQuantityTarget ?: return null
            val suggestedBase = suggestion?.baseQuantityTarget ?: return null
            if (abs(manualBase - suggestedBase) < 100.0) return null
            return "系统建议底仓 ${formatAllocationShares(suggestedBase)} 股"
        }
}

object PositionAllocationPolicy {
    /** 手动配置优先；没有手动配置时，系统建议自动生效。 */
    fun effectiveConfig(
        manual: PositionAllocationConfig?,
        suggestion: PositionAllocationSuggestion?,
    ): PositionAllocationConfig? = manual ?: suggestion?.toConfig()

    fun resolve(
        position: Position,
        manual: PositionAllocationConfig?,
        suggestion: PositionAllocationSuggestion?,
    ): ResolvedPositionAllocation {
        val source = when {
            manual != null -> PositionAllocationSource.MANUAL
            suggestion != null -> PositionAllocationSource.DAILY_SUGGESTION
            else -> PositionAllocationSource.NONE
        }
        return ResolvedPositionAllocation(
            allocation = derive(position, effectiveConfig(manual, suggestion)),
            source = source,
            suggestion = suggestion,
        )
    }

    fun derive(position: Position, config: PositionAllocationConfig?): PositionAllocation {
        val total = position.quantity.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        if (config == null) {
            return PositionAllocation(
                totalQuantity = total,
                baseQuantityTarget = null,
                baseQuantity = 0.0,
                rollingQuantity = 0.0,
                riskObservationQuantity = total,
                configured = false,
                mode = null,
            )
        }
        return when (config.mode) {
            PositionAllocationMode.NORMAL -> {
                val base = minOf(total, config.baseQuantityTarget)
                PositionAllocation(
                    totalQuantity = total,
                    baseQuantityTarget = config.baseQuantityTarget,
                    baseQuantity = base,
                    rollingQuantity = (total - base).coerceAtLeast(0.0),
                    riskObservationQuantity = 0.0,
                    configured = true,
                    mode = config.mode,
                )
            }
            PositionAllocationMode.RISK_OBSERVATION ->
                PositionAllocation(
                    totalQuantity = total,
                    baseQuantityTarget = config.baseQuantityTarget,
                    baseQuantity = 0.0,
                    rollingQuantity = 0.0,
                    riskObservationQuantity = total,
                    configured = true,
                    mode = config.mode,
                )
        }
    }

}

private fun formatAllocationShares(value: Double): String =
    if (value == value.toLong().toDouble()) value.toLong().toString()
    else "%.2f".format(java.util.Locale.CHINA, value)
