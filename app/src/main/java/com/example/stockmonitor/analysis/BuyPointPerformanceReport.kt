package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.BuyPointOutcome
import com.example.stockmonitor.core.ObservationStage
import java.util.Locale

/**
 * 「买点成功率」的复盘文本与 CSV（2026-12-15）。
 *
 * 口径固定为：入档日收盘价买入；T+n 为入档后第 n 个交易日收盘相对买入价的涨跌；
 * 3 日极值取其后最多 3 个交易日的最高/最低价；不含手续费。成功率 = 对应 horizon
 * 收盘涨跌 > 0 的样本占比；另列「最高涨幅≥+3%」看有没有可做的空间。
 */
object BuyPointPerformanceReport {

    private const val RECENT_LIMIT = 30
    private const val TOUCH_GAIN_PCT = 3.0

    data class HorizonStats(
        val horizon: Int,
        val samples: Int,
        val upCount: Int,
        val avgPct: Double,
    ) {
        val upRatePct: Double get() = if (samples > 0) upCount * 100.0 / samples else 0.0
    }

    data class TierStats(
        val tier: ObservationStage,
        val outcomes: Int,
        val settledCount: Int,
        val horizons: List<HorizonStats>,
        val maxGainSamples: Int,
        val avgMaxGainPct: Double?,
        val avgMaxDrawdownPct: Double?,
        val touchGainCount: Int,
    ) {
        val touchGainRatePct: Double
            get() = if (maxGainSamples > 0) touchGainCount * 100.0 / maxGainSamples else 0.0
    }

    fun tierLabel(tier: ObservationStage): String = when (tier) {
        ObservationStage.BUY_CANDIDATE -> "第一档 买点已确认"
        ObservationStage.NEAR_ENTRY -> "第二档 买点待确认"
        else -> tier.label
    }

    fun tierStats(outcomes: List<BuyPointOutcome>, tier: ObservationStage): TierStats {
        val items = outcomes.filter { it.tier == tier }
        val horizons = (1..BuyPointOutcome.MAX_FORWARD_DAYS).map { horizon ->
            val returns = items.mapNotNull { outcome ->
                outcome.closes.getOrNull(horizon - 1)?.let { outcome.returnPct(it.close) }
            }
            HorizonStats(
                horizon = horizon,
                samples = returns.size,
                upCount = returns.count { it > 0.0 },
                avgPct = returns.averageOrZero(),
            )
        }
        val gains = items.mapNotNull { it.maxGainPct }
        val drawdowns = items.mapNotNull { it.maxDrawdownPct }
        return TierStats(
            tier = tier,
            outcomes = items.size,
            settledCount = items.count { it.settled },
            horizons = horizons,
            maxGainSamples = gains.size,
            avgMaxGainPct = gains.takeIf { it.isNotEmpty() }?.average(),
            avgMaxDrawdownPct = drawdowns.takeIf { it.isNotEmpty() }?.average(),
            touchGainCount = gains.count { it >= TOUCH_GAIN_PCT },
        )
    }

    /** 复盘弹窗正文；没有样本时明确说明从今天收盘开始记录，不展示空统计。 */
    fun text(outcomes: List<BuyPointOutcome>, today: String): String {
        if (outcomes.isEmpty()) {
            return buildString {
                appendLine("还没有买点结算样本。")
                appendLine()
                appendLine("从今天（$today）收盘后开始记录：收盘时仍在「买点已确认 / 买点待确认」的股票，")
                appendLine("以入档日收盘价为买入点，之后每个交易日收盘补齐 T+1~T+3 的涨跌幅与 3 日内最高/最低价。")
                appendLine("同一档内连续停留只记一笔；离开该档后再次入档算新的一笔。")
            }
        }
        return buildString {
            appendLine("口径：入档日收盘价买入；T+n 为入档后第 n 个交易日收盘；")
            appendLine("3 日极值取其后最多 3 个交易日最高/最低价；不含手续费。")
            appendLine("成功 = 对应 horizon 收盘高于买入价；「最高涨幅≥+3%」另列。")
            appendLine()
            listOf(ObservationStage.BUY_CANDIDATE, ObservationStage.NEAR_ENTRY)
                .map { tierStats(outcomes, it) }
                .filter { it.outcomes > 0 }
                .forEach { stats ->
                    appendTierStats(stats, outcomes)
                    appendLine()
                }
            appendTierStats(allStats(outcomes), outcomes, label = "合计")
            appendLine()
            appendLine("最近记录（入档日倒序，最多 $RECENT_LIMIT 条）")
            outcomes.sortedWith(compareByDescending<BuyPointOutcome> { it.entryDate }.thenBy { it.code })
                .take(RECENT_LIMIT)
                .forEach { appendOutcomeLine(it) }
            val dates = outcomes.map { it.entryDate }.sorted()
            appendLine()
            appendLine(
                "数据范围：${dates.first()} ~ ${dates.last()}｜共 ${outcomes.size} 笔，" +
                    "已结算 ${outcomes.count { it.settled }} 笔",
            )
        }
    }

    /** 复制给复盘用的 CSV；数值不带 %，方便直接解析。 */
    fun csv(outcomes: List<BuyPointOutcome>): String = buildString {
        appendLine(
            "entry_date,code,name,tier,entry_price,t1_date,t1_pct,t2_date,t2_pct,t3_date,t3_pct," +
                "max_gain_pct,max_drawdown_pct,settled",
        )
        outcomes.sortedWith(compareByDescending<BuyPointOutcome> { it.entryDate }.thenBy { it.code })
            .forEach { outcome ->
                val closes = outcome.closes
                append(
                    listOf(
                        outcome.entryDate,
                        outcome.code,
                        csvField(outcome.name),
                        csvField(tierLabel(outcome.tier)),
                        formatPrice(outcome.entryPrice),
                        closes.getOrNull(0)?.date.orEmpty(),
                        formatPct(outcome.returnPct(closes.getOrNull(0)?.close)),
                        closes.getOrNull(1)?.date.orEmpty(),
                        formatPct(outcome.returnPct(closes.getOrNull(1)?.close)),
                        closes.getOrNull(2)?.date.orEmpty(),
                        formatPct(outcome.returnPct(closes.getOrNull(2)?.close)),
                        formatPct(outcome.maxGainPct),
                        formatPct(outcome.maxDrawdownPct),
                        if (outcome.settled) "1" else "0",
                    ).joinToString(","),
                )
                appendLine()
            }
    }

    private fun allStats(outcomes: List<BuyPointOutcome>): TierStats {
        val horizons = (1..BuyPointOutcome.MAX_FORWARD_DAYS).map { horizon ->
            val returns = outcomes.mapNotNull { outcome ->
                outcome.closes.getOrNull(horizon - 1)?.let { outcome.returnPct(it.close) }
            }
            HorizonStats(
                horizon = horizon,
                samples = returns.size,
                upCount = returns.count { it > 0.0 },
                avgPct = returns.averageOrZero(),
            )
        }
        val gains = outcomes.mapNotNull { it.maxGainPct }
        val drawdowns = outcomes.mapNotNull { it.maxDrawdownPct }
        return TierStats(
            tier = ObservationStage.OBSERVING,
            outcomes = outcomes.size,
            settledCount = outcomes.count { it.settled },
            horizons = horizons,
            maxGainSamples = gains.size,
            avgMaxGainPct = gains.takeIf { it.isNotEmpty() }?.average(),
            avgMaxDrawdownPct = drawdowns.takeIf { it.isNotEmpty() }?.average(),
            touchGainCount = gains.count { it >= TOUCH_GAIN_PCT },
        )
    }

    private fun StringBuilder.appendTierStats(
        stats: TierStats,
        outcomes: List<BuyPointOutcome>,
        label: String = tierLabel(stats.tier),
    ) {
        appendLine("【$label】样本 ${stats.outcomes} 笔（已结算 ${stats.settledCount} 笔）")
        stats.horizons.forEach { horizon ->
            if (horizon.samples == 0) {
                appendLine("T+${horizon.horizon}：暂无样本")
            } else {
                appendLine(
                    "T+${horizon.horizon}：上涨 ${horizon.upCount}/${horizon.samples}" +
                        "（${formatRate(horizon.upRatePct)}）｜平均 ${formatSignedPct(horizon.avgPct)}",
                )
            }
        }
        val gain = stats.avgMaxGainPct
        val drawdown = stats.avgMaxDrawdownPct
        if (stats.maxGainSamples == 0) {
            appendLine("3日内：暂无样本")
        } else {
            appendLine(
                "3日内：平均最高 ${gain?.let(::formatSignedPct) ?: "—"}｜" +
                    "平均最低 ${drawdown?.let(::formatSignedPct) ?: "—"}｜" +
                    "最高涨幅≥+3% 的 ${stats.touchGainCount}/${stats.maxGainSamples}" +
                    "（${formatRate(stats.touchGainRatePct)}）",
            )
        }
        if (stats.outcomes > 0) {
            val pending = outcomes.count { it.tier == stats.tier && !it.settled }
            if (pending > 0 && stats.tier != ObservationStage.OBSERVING) {
                appendLine("其中 $pending 笔还在等后续交易日收盘，不参与已完成的 3 日结论。")
            }
        }
    }

    private fun StringBuilder.appendOutcomeLine(outcome: BuyPointOutcome) {
        val closes = outcome.closes
        fun pct(index: Int): String =
            outcome.returnPct(closes.getOrNull(index)?.close)?.let(::formatSignedPct) ?: "—"
        appendLine(
            "${outcome.entryDate} ${outcome.name}(${outcome.code}) ${tierLabel(outcome.tier)}｜" +
                "买入 ${formatPrice(outcome.entryPrice)}｜" +
                "T+1 ${pct(0)}｜T+2 ${pct(1)}｜T+3 ${pct(2)}｜" +
                "最高 ${outcome.maxGainPct?.let(::formatSignedPct) ?: "—"}｜" +
                "最低 ${outcome.maxDrawdownPct?.let(::formatSignedPct) ?: "—"}｜" +
                if (outcome.settled) "已结算" else "未结算",
        )
    }

    private fun formatPrice(value: Double): String =
        if (value.isFinite() && value > 0.0) String.format(Locale.CHINA, "%.2f", value) else ""

    private fun formatPct(value: Double?): String =
        if (value != null && value.isFinite()) String.format(Locale.CHINA, "%.2f", value) else ""

    private fun formatSignedPct(value: Double): String =
        if (value.isFinite()) String.format(Locale.CHINA, "%+.1f%%", value) else "—"

    private fun formatRate(value: Double): String =
        String.format(Locale.CHINA, "%.0f%%", value)

    private fun csvField(value: String): String =
        if (value.any { it == ',' || it == '"' || it == '\n' }) {
            "\"" + value.replace("\"", "\"\"") + "\""
        } else {
            value
        }

    private fun List<Double>.averageOrZero(): Double = if (isEmpty()) 0.0 else average()
}