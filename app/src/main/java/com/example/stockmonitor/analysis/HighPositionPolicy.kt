package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.DayBar
import kotlin.math.max

/** 高位横盘的时间衰减档：只作用于高位等待分支（低位久盘是筑底常态，不在此列）。 */
enum class StallAging {
    /** 横盘未达提示线。 */
    NONE,

    /** ≥5 日未创新高：变盘临近，止损宜收紧到平台下沿。 */
    NEAR,

    /** ≥8 日未创新高：久盘不攻，降档——减1/3锁定，止损收紧，破位即走。 */
    DOWN,
}

enum class HighPositionPhase(val label: String) {
    NONE("非高位区间"),
    EXTENDED_WATCH("高位待确认"),
    DISTRIBUTION_RISK("高位派发风险"),
    CONSOLIDATION("高位整理蓄势"),
    SECOND_WAVE_CANDIDATE("二波候选"),
    SECOND_WAVE_CONFIRMED("二波突破确认"),
    UNCERTAIN("高位证据冲突"),
}

data class HighPositionEvidence(
    val price: Double,
    val rangeHigh: Double,
    val rangeLow: Double,
    /** 与 [PricePosition] 同源的近60日位置；有值时高位风险必须遵循它。 */
    val priceLocation: PriceLocation? = null,
    val atrPct: Double,
    val gain5Pct: Double,
    val volumeRatio: Double?,
    val pullbackVolumeRatio: Double?,
    val recentLows: List<Double>,
    val recentHighs: List<Double>,
    val recentCloses: List<Double>,
    val support: Double,
    val marketHealthy: Boolean,
    /** null = 板块数据暂缺；false = 已知板块偏弱，仅提示不阻断。 */
    val sectorHealthy: Boolean?,
    val dualTimeframeAllowed: Boolean,
    val trend: TrendAssessment,
    /** 横盘计时（[HighPositionPolicy.stallDays]）：距上次向上突破的连续未创新高日数；创阶段新高清零。 */
    val stallDays: Int = 0,
) : java.io.Serializable

data class HighPositionDecision(
    val phase: HighPositionPhase,
    val reason: String,
    val allowBuy: Boolean,
    val allowSecondWaveEntry: Boolean,
    val allowHoldBase: Boolean,
    val riskPriority: Boolean,
    val stallDays: Int = 0,
    val stallAging: StallAging = StallAging.NONE,
    /** 久盘降档时的止损收紧目标（平台下沿）；未降档为 null。 */
    val stallStopPrice: Double? = null,
) : java.io.Serializable

object HighPositionPolicy {
    private const val HIGH_RANGE_RATIO = 0.95
    private const val BREAKOUT_BUFFER_PCT = 0.5
    private const val BREAKOUT_VOLUME_RATIO = 1.3
    private const val REBOUND_VOLUME_RATIO = 1.1
    private const val PULLBACK_VOLUME_RATIO = 0.8
    private const val MAX_RANGE_WIDTH_PCT = 5.0

    /** 横盘提示线：≥5 日未创新高提示「变盘临近」（费氏窗口）。 */
    private const val STALL_NEAR_DAYS = 5

    /** 横盘降档线：≥8 日未创新高按「久盘不攻」降档（费氏两档，用户批准口径）。 */
    private const val STALL_DOWN_DAYS = 8

    /**
     * 横盘计时：距上次向上突破（盘中高点 ≥ 前 60 日高点 ×[BREAKOUT_BUFFER_PCT]）的连续未创新高
     * 交易日数；创阶段新高清零，当日冲高即时清零。**只在高位分支有意义**——低位久盘是筑底常态，
     * 由 [evaluate] 的高位门控排除，不在这里做位置判断。
     */
    fun stallDays(bars: List<DayBar>): Int {
        var stall = 0
        for (i in bars.indices) {
            val priorHigh = bars.subList(max(0, i - 60), i).maxOfOrNull { it.high } ?: continue
            if (bars[i].high >= priorHigh * (1.0 + BREAKOUT_BUFFER_PCT / 100.0)) {
                stall = 0
            } else {
                stall += 1
            }
        }
        return stall
    }

    /**
     * 久盘降档后处理：只改话术与档位标记，不动 allowBuy/allowHoldBase——
     * 久盘不攻不是卖出事实，是「纪律收紧 + 变盘临近」信号；破位仍走既有破位链。
     */
    private fun withStallAging(
        decision: HighPositionDecision,
        evidence: HighPositionEvidence,
    ): HighPositionDecision {
        val days = evidence.stallDays
        if (days < STALL_NEAR_DAYS) return decision
        val platformLow = minOf(evidence.recentLows.minOrNull() ?: evidence.support, evidence.support)
        val aging = if (days >= STALL_DOWN_DAYS) StallAging.DOWN else StallAging.NEAR
        val stopText = String.format(java.util.Locale.CHINA, "%.2f", platformLow)
        val note = when (aging) {
            StallAging.DOWN ->
                "；已横盘 $days 日未创新高，久盘不攻、变盘临近——按纪律减1/3锁定利润，" +
                    "止损收紧到平台下沿 $stopText，破位即走"
            else ->
                "；已横盘 $days 日未创新高，变盘临近，止损宜收紧到平台下沿 $stopText"
        }
        return decision.copy(
            reason = decision.reason + note,
            stallDays = days,
            stallAging = aging,
            stallStopPrice = platformLow,
        )
    }

    /** 久盘降档的盘中提醒文案（高位不享受比例原则缓释，直接给纪律动作）。 */
    fun stallAlertText(name: String, decision: HighPositionDecision): String {
        val stop = decision.stallStopPrice?.let { String.format(java.util.Locale.CHINA, "%.2f", it) } ?: "平台下沿"
        return "$name 高位横盘 ${decision.stallDays} 日未创新高，久盘不攻、变盘临近：按纪律减1/3锁定利润，" +
            "止损收紧到平台下沿 $stop，破位即走。卖出受T+1、跌停及流动性限制，不保证成交。"
    }

    fun evaluate(evidence: HighPositionEvidence): HighPositionDecision {
        if (!valid(evidence)) {
            return decision(
                phase = HighPositionPhase.UNCERTAIN,
                reason = "高位结构数据缺失或异常，继续观察",
                allowBuy = false,
                allowSecondWaveEntry = false,
                allowHoldBase = false,
                riskPriority = false,
            )
        }
        // 自选、持仓和候选池统一使用 PricePosition 的「60日区间上方1/3 + 累计涨幅≥20%」高位口径。
        // 未提供位置的旧调用保留原有 95% 区间高点兼容逻辑，避免无位置数据被误判为低位。
        val highPosition = evidence.priceLocation?.let { it == PriceLocation.HIGH }
            ?: (evidence.price >= evidence.rangeHigh * HIGH_RANGE_RATIO)
        if (!highPosition) {
            return decision(
                phase = HighPositionPhase.NONE,
                reason = "价格未进入高位区间",
                allowBuy = false,
                allowSecondWaveEntry = false,
                allowHoldBase = false,
                riskPriority = false,
            )
        }
        val trendCanEnter = evidence.trend.allowsOrdinaryBuy || evidence.trend.allowsBottomReversal
        val rangeWidthPct = (evidence.rangeHigh - evidence.rangeLow) / evidence.rangeLow * 100.0
        val volumeConfirmed = evidence.volumeRatio ?: 0.0
        val breakout = evidence.price >= evidence.rangeHigh * (1.0 + BREAKOUT_BUFFER_PCT / 100.0) &&
            volumeConfirmed >= BREAKOUT_VOLUME_RATIO &&
            evidence.dualTimeframeAllowed &&
            trendCanEnter
        if (breakout) {
            return decision(
                phase = HighPositionPhase.SECOND_WAVE_CONFIRMED,
                reason = "放量突破高位区间上沿，15/30分钟条件允许执行" + sectorHealthNote(evidence),
                allowBuy = true,
                allowSecondWaveEntry = true,
                allowHoldBase = true,
                riskPriority = false,
            )
        }
        val lowerHighs = evidence.recentHighs.size >= 3 &&
            evidence.recentHighs.zipWithNext().all { (previous, current) -> current <= previous } &&
            evidence.recentHighs.last() < evidence.recentHighs.first()
        val noPriceProgress = evidence.gain5Pct <= max(1.0, evidence.atrPct * 0.5)
        val volumeWithoutProgress = volumeConfirmed >= BREAKOUT_VOLUME_RATIO && noPriceProgress
        val supportBroken = evidence.price < evidence.support
        if (lowerHighs || volumeWithoutProgress || supportBroken) {
            return decision(
                phase = HighPositionPhase.DISTRIBUTION_RISK,
                reason = when {
                    supportBroken -> "高位区间支撑已经跌破"
                    lowerHighs -> "高位高点逐步下移，出现派发风险"
                    else -> "放量但价格缺乏进展，出现滞涨派发风险"
                },
                allowBuy = false,
                allowSecondWaveEntry = false,
                allowHoldBase = false,
                riskPriority = true,
            )
        }
        val stableRange = rangeWidthPct <= max(MAX_RANGE_WIDTH_PCT, evidence.atrPct * 3.0)
        val contractedPullback = evidence.pullbackVolumeRatio?.let { it <= PULLBACK_VOLUME_RATIO } == true
        val higherLows = evidence.recentLows.size >= 3 &&
            evidence.recentLows.zipWithNext().all { (previous, current) -> current >= previous } &&
            evidence.recentLows.last() > evidence.recentLows.first()
        val consolidation = stableRange && contractedPullback && higherLows
        if (!consolidation) {
            return withStallAging(
                decision(
                    phase = HighPositionPhase.EXTENDED_WATCH,
                    reason = "处于高位区间，但整理质量不足，不视为二波结构",
                    allowBuy = false,
                    allowSecondWaveEntry = false,
                    allowHoldBase = false,
                    riskPriority = false,
                ),
                evidence,
            )
        }
        val closesRising = evidence.recentCloses.size >= 2 &&
            evidence.recentCloses.last() > evidence.recentCloses[evidence.recentCloses.lastIndex - 1]
        val candidate = volumeConfirmed >= REBOUND_VOLUME_RATIO &&
            closesRising &&
            evidence.marketHealthy &&
            trendCanEnter
        return withStallAging(
            if (candidate) {
                decision(
                    phase = HighPositionPhase.SECOND_WAVE_CANDIDATE,
                    reason = "高位缩量整理后出现量能配合的抬高低点，等待突破确认" + sectorHealthNote(evidence),
                    allowBuy = false,
                    allowSecondWaveEntry = false,
                    allowHoldBase = true,
                    riskPriority = false,
                )
            } else {
                decision(
                    phase = HighPositionPhase.CONSOLIDATION,
                    reason = "高位回踩缩量且低点抬高，先保留底仓等待突破" + sectorHealthNote(evidence),
                    allowBuy = false,
                    allowSecondWaveEntry = false,
                    allowHoldBase = true,
                    riskPriority = false,
                )
            },
            evidence,
        )
    }

    fun evaluateIntraday(
        evidence: HighPositionEvidence,
        price: Double,
        volumeRatio: Double?,
        dualTimeframeAllowed: Boolean,
    ): HighPositionDecision = evaluate(
        evidence.copy(
            price = price,
            volumeRatio = volumeRatio,
            dualTimeframeAllowed = dualTimeframeAllowed,
        ),
    )

    private fun sectorHealthNote(evidence: HighPositionEvidence): String =
        if (evidence.sectorHealthy == false) "；所属板块偏弱，延续性打折" else ""

    private fun valid(evidence: HighPositionEvidence): Boolean {
        val finitePositive = listOf(
            evidence.price,
            evidence.rangeHigh,
            evidence.rangeLow,
            evidence.atrPct,
            evidence.support,
        )
        return finitePositive.all { it.isFinite() && it > 0.0 } &&
            evidence.rangeHigh > evidence.rangeLow &&
            evidence.gain5Pct.isFinite() &&
            (evidence.volumeRatio == null || evidence.volumeRatio.isFinite()) &&
            (evidence.pullbackVolumeRatio == null || evidence.pullbackVolumeRatio.isFinite()) &&
            evidence.recentLows.all { it.isFinite() && it > 0.0 } &&
            evidence.recentHighs.all { it.isFinite() && it > 0.0 } &&
            evidence.recentCloses.all { it.isFinite() && it > 0.0 }
    }

    private fun decision(
        phase: HighPositionPhase,
        reason: String,
        allowBuy: Boolean,
        allowSecondWaveEntry: Boolean,
        allowHoldBase: Boolean,
        riskPriority: Boolean,
    ) = HighPositionDecision(
        phase = phase,
        reason = reason,
        allowBuy = allowBuy,
        allowSecondWaveEntry = allowSecondWaveEntry,
        allowHoldBase = allowHoldBase,
        riskPriority = riskPriority,
    )
}
