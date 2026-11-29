package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.HoldingStyle
import java.util.Locale

/**
 * 纪律止损防线：结构破位链（HoldingExitPolicy）之外的「最后一道防线」。
 *
 * 三类检查，均为**提醒**而非卖出指令，文案受风险动作比例原则约束——
 * 价格低位 + 轻仓 + 无基本面红灯 → 「去留自定」档；否则才给离场评估口径：
 * 1. 用户止损触发：持仓设定的止损价 / 最大亏损%（买入时定的纪律），跌破即提醒；
 * 2. 阴跌磨损升级：当日反复「破位→收复」≥ [BLEED_ESCALATION_CYCLES] 次，慢刀子阴跌不再等单次确认；
 * 3. 浮亏纪律检查点：浮亏越过风格默认线或 -10% 检查点，复核买入逻辑，深套线（-20%）以下走 DEEP_T 不重复弹。
 *
 * 与 DeepLossPolicy 的分工：那里是「已经深套怎么办」，这里是「在到达深套之前，纪律线先说话」。
 */
object DisciplinePolicy {

    /** 止损价跌破容忍度；口径同 HoldingExitPolicy.BREAK_TOLERANCE。 */
    const val BREAK_TOLERANCE = 0.005

    // ── 短线/中线默认纪律线（用户未设止损时的建议口径；ATR 缩放三段式，仿 DeepLossPolicy）──

    /** 短线约 3 个 ATR 日的亏损即纪律线。 */
    const val SHORT_STOP_ATR_MULT = 3.0

    /** 短线纪律线区间：-5%（银行股式低波动太敏感）~-8%（欧奈尔上限）。 */
    const val SHORT_STOP_MIN_PCT = -8.0
    const val SHORT_STOP_MAX_PCT = -5.0

    /** 无 ATR 时的短线兜底。 */
    const val SHORT_STOP_FALLBACK_PCT = -6.0

    /** 中线约 5 个 ATR 日。 */
    const val MID_STOP_ATR_MULT = 5.0

    /** 中线纪律线区间：-10%~-15%。 */
    const val MID_STOP_MIN_PCT = -15.0
    const val MID_STOP_MAX_PCT = -10.0

    /** 无 ATR 时的中线兜底。 */
    const val MID_STOP_FALLBACK_PCT = -12.0

    /** 当日破位→收复循环到这个次数升级磨损提醒。 */
    const val BLEED_ESCALATION_CYCLES = 3

    /** 浮亏纪律检查点；与 MonitorService.HEALTH_WATCH_PNL_PCT 同值。 */
    const val HEALTH_WATCH_PNL_PCT = -10.0

    /** 所有纪律提醒统一的交易约束免责。 */
    const val TRADE_CAVEAT = "卖出受T+1、跌停及流动性限制，不保证成交。"

    /**
     * 有效止损价：[stopLossPrice]（用户价）优先；仅 [stopLossPct]（负%）时按成本换算；
     * 都未设或无法换算（成本缺失）返回 null，由调用方退回风格默认线（百分比口径）。
     */
    fun effectiveStopPrice(stopLossPrice: Double?, stopLossPct: Double?, cost: Double): Double? {
        if (stopLossPrice != null && stopLossPrice.isFinite() && stopLossPrice > 0) return stopLossPrice
        if (stopLossPct != null && stopLossPct.isFinite() && stopLossPct < 0 &&
            cost.isFinite() && cost > 0
        ) {
            return cost * (1 + stopLossPct / 100)
        }
        return null
    }

    /** 用户纪律止损被跌破（含 0.5% 容忍）。未设止损时恒为 false——风格线只做检查点，不当止损价。 */
    fun userStopBreached(price: Double, stopLossPrice: Double?, stopLossPct: Double?, cost: Double): Boolean {
        val effective = effectiveStopPrice(stopLossPrice, stopLossPct, cost) ?: return false
        return price.isFinite() && price > 0 && price < effective * (1 - BREAK_TOLERANCE)
    }

    /**
     * 风格默认纪律止损线（负百分比）：ATR 缩放 + 区间截断。
     * 银行股日均波动 1%，短线亏 3% 就等价于题材股（波动 4%）亏 8% 的「疼」。
     */
    fun styleStopPct(style: HoldingStyle, atrPct: Double?): Double {
        val mult: Double
        val minPct: Double
        val maxPct: Double
        val fallback: Double
        when (style) {
            HoldingStyle.SHORT -> {
                mult = SHORT_STOP_ATR_MULT
                minPct = SHORT_STOP_MIN_PCT
                maxPct = SHORT_STOP_MAX_PCT
                fallback = SHORT_STOP_FALLBACK_PCT
            }
            HoldingStyle.MID -> {
                mult = MID_STOP_ATR_MULT
                minPct = MID_STOP_MIN_PCT
                maxPct = MID_STOP_MAX_PCT
                fallback = MID_STOP_FALLBACK_PCT
            }
        }
        if (atrPct == null || !atrPct.isFinite() || atrPct <= 0) return fallback
        return (-mult * atrPct).coerceIn(minPct, maxPct)
    }

    /**
     * 当前浮亏触及的检查点标签（风格纪律线、-10% 浮亏检查点），供逐档提醒与去重。
     * 深套线（-20% ATR 缩放）以下由 DEEP_T 框架接管，这里不重复列。
     */
    fun crossedCheckpoints(pnlPct: Double, style: HoldingStyle, atrPct: Double?): List<String> {
        if (!pnlPct.isFinite()) return emptyList()
        val result = mutableListOf<String>()
        val styleLine = styleStopPct(style, atrPct)
        if (pnlPct <= styleLine) result.add("风格纪律线 ${fmtPct(styleLine)}")
        if (pnlPct <= HEALTH_WATCH_PNL_PCT) result.add("浮亏检查点 ${fmtPct(HEALTH_WATCH_PNL_PCT)}")
        return result
    }

    /** 风险动作比例原则的三项缓释：无红灯 + 价格低位 + 轻仓；口径同 HoldingExitPolicy 的 NOTICE 缓释。 */
    fun mitigated(
        priceLocation: PriceLocation?,
        fundamentalAlert: Boolean,
        positionPct: Double?,
    ): Boolean = !fundamentalAlert &&
        priceLocation == PriceLocation.LOW &&
        positionPct != null && positionPct.isFinite() &&
        positionPct >= 0.0 && positionPct < HoldingExitPolicy.LIGHT_POSITION_PCT

    /** 风格相关的操作提示：短线按买入依据走，中线按结构走。 */
    fun styleHint(style: HoldingStyle): String = when (style) {
        HoldingStyle.SHORT -> "短线纪律：跌破5日线或买入依据即走，不拖成中线。"
        HoldingStyle.MID -> "中线纪律：破MA20/平台先减仓，结构失效再退出。"
    }

    fun userStopAlertText(
        price: Double,
        effectiveStop: Double,
        style: HoldingStyle,
        pnlPct: Double?,
        mitigated: Boolean,
    ): String {
        val pnlText = pnlPct?.takeIf { it.isFinite() }?.let { "（浮亏 ${fmtPct(it)}）" } ?: ""
        return if (mitigated) {
            "现价 ${priceText(price)} 已跌破你的止损价 ${priceText(effectiveStop)}$pnlText" +
                "（风格：${style.label}）。基本面无红灯、价格处低位、仓位轻——去留按你的风险偏好决定，不强制卖出；" +
                "若减，首次可评估减出约1/3可卖仓位；若留，盯后续走势。${styleHint(style)}$TRADE_CAVEAT"
        } else {
            "现价 ${priceText(price)} 已跌破你的止损价 ${priceText(effectiveStop)}$pnlText" +
                "（风格：${style.label}）。纪律线已触发，请按纪律执行离场评估，不必等反弹；" +
                "首次可评估减出约1/3可卖仓位，剩余按走势决定。${styleHint(style)}$TRADE_CAVEAT"
        }
    }

    fun bleedAlertText(cycles: Int, mitigated: Boolean): String =
        if (mitigated) {
            "当日已反复跌破支撑后回升 $cycles 次，磨损明显。基本面无红灯、价格处低位、仓位轻——" +
                "去留自定，不必等单次确认破位；若留，关注支撑是否有效。$TRADE_CAVEAT"
        } else {
            "当日已反复跌破支撑后回升 $cycles 次，磨损明显。反复磨损慢于一次大跌但同样伤本金，" +
                "建议按纪律评估离场而非继续观望，不必等单次确认破位。$TRADE_CAVEAT"
        }

    fun checkpointAlertText(
        pnlPct: Double,
        crossed: List<String>,
        style: HoldingStyle,
        mitigated: Boolean,
    ): String {
        val crossedText = crossed.joinToString("、")
        return if (mitigated) {
            "当前浮亏 ${fmtPct(pnlPct)}，已触及$crossedText（风格：${style.label}）。基本面无红灯、价格处低位、仓位轻——" +
                "请复核买入逻辑是否仍然成立，去留自定。深套不必急于割肉，但也不宜无限等待。${styleHint(style)}$TRADE_CAVEAT"
        } else {
            "当前浮亏 ${fmtPct(pnlPct)}，已触及$crossedText（风格：${style.label}）。请复核买入逻辑是否仍然成立，按纪律决定去留。" +
                "深套不因浮亏大就割肉，但若逻辑已破坏应评估离场。${styleHint(style)}$TRADE_CAVEAT"
        }
    }

    private fun priceText(value: Double): String = String.format(Locale.CHINA, "%.2f", value)

    private fun fmtPct(value: Double): String = String.format(Locale.CHINA, "%.1f%%", value)
}
