package com.example.stockmonitor

import com.example.stockmonitor.analysis.HighPositionDecision
import com.example.stockmonitor.analysis.HighPositionEvidence
import com.example.stockmonitor.analysis.HighPositionPhase
import com.example.stockmonitor.analysis.HighPositionPolicy
import com.example.stockmonitor.analysis.MajorTrend
import com.example.stockmonitor.analysis.ShortTermTrend
import com.example.stockmonitor.analysis.StallAging
import com.example.stockmonitor.analysis.TrendAssessment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HighPositionPolicyTest {
    private val upwardTrend = TrendAssessment(
        shortTerm = ShortTermTrend.UP,
        major = MajorTrend.UP,
        reason = "测试趋势向上",
        allowsOrdinaryBuy = true,
        allowsAddPosition = true,
        allowsTBuy = true,
        allowsTSell = true,
        allowsBottomReversal = false,
        riskOnly = false,
    )

    private fun evidence(
        price: Double = 11.85,
        rangeHigh: Double = 12.0,
        rangeLow: Double = 11.6,
        atrPct: Double = 1.5,
        gain5Pct: Double = 1.0,
        volumeRatio: Double? = 0.8,
        pullbackVolumeRatio: Double? = 0.6,
        recentLows: List<Double> = listOf(11.60, 11.65, 11.70, 11.75),
        recentHighs: List<Double> = listOf(11.85, 11.90, 11.95, 12.00),
        recentCloses: List<Double> = listOf(11.70, 11.75, 11.80, 11.85),
        support: Double = 11.60,
        marketHealthy: Boolean = true,
        sectorHealthy: Boolean = true,
        dualTimeframeAllowed: Boolean = true,
        trend: TrendAssessment = upwardTrend,
        stallDays: Int = 0,
    ) = HighPositionEvidence(
        price = price,
        rangeHigh = rangeHigh,
        rangeLow = rangeLow,
        atrPct = atrPct,
        gain5Pct = gain5Pct,
        volumeRatio = volumeRatio,
        pullbackVolumeRatio = pullbackVolumeRatio,
        recentLows = recentLows,
        recentHighs = recentHighs,
        recentCloses = recentCloses,
        support = support,
        marketHealthy = marketHealthy,
        sectorHealthy = sectorHealthy,
        dualTimeframeAllowed = dualTimeframeAllowed,
        trend = trend,
        stallDays = stallDays,
    )

    @Test
    fun elevatedVolumeWithoutPriceProgressIsDistributionRisk() {
        val result = HighPositionPolicy.evaluate(
            evidence(
                price = 11.95,
                gain5Pct = 0.4,
                volumeRatio = 1.8,
                pullbackVolumeRatio = 1.2,
                recentHighs = listOf(12.00, 11.98, 11.96, 11.95),
            ),
        )

        assertEquals(HighPositionPhase.DISTRIBUTION_RISK, result.phase)
        assertTrue(result.riskPriority)
        assertFalse(result.allowBuy)
        assertFalse(result.allowSecondWaveEntry)
    }

    @Test
    fun tightRangeWithContractedPullbackVolumeIsConsolidation() {
        val result = HighPositionPolicy.evaluate(evidence())

        assertEquals(HighPositionPhase.CONSOLIDATION, result.phase)
        assertTrue(result.allowHoldBase)
        assertFalse(result.allowBuy)
    }

    @Test
    fun healthyVolumeReboundPromotesConsolidationToSecondWaveCandidate() {
        val result = HighPositionPolicy.evaluate(evidence(volumeRatio = 1.2))

        assertEquals(HighPositionPhase.SECOND_WAVE_CANDIDATE, result.phase)
        assertTrue(result.allowHoldBase)
        assertFalse(result.allowSecondWaveEntry)
    }

    @Test
    fun rangeBreakoutNeedsVolumeAndDualTimeframeApproval() {
        val confirmed = HighPositionPolicy.evaluate(
            evidence(
                price = 12.07,
                volumeRatio = 1.5,
                recentCloses = listOf(11.80, 11.90, 12.00, 12.07),
                recentHighs = listOf(11.90, 11.95, 12.00, 12.07),
            ),
        )
        val waiting = HighPositionPolicy.evaluate(
            evidence(
                price = 12.07,
                volumeRatio = 1.5,
                recentCloses = listOf(11.80, 11.90, 12.00, 12.07),
                recentHighs = listOf(11.90, 11.95, 12.00, 12.07),
                dualTimeframeAllowed = false,
            ),
        )

        assertEquals(HighPositionPhase.SECOND_WAVE_CONFIRMED, confirmed.phase)
        assertTrue(confirmed.allowSecondWaveEntry)
        assertNotEquals(HighPositionPhase.SECOND_WAVE_CONFIRMED, waiting.phase)
        assertFalse(waiting.allowSecondWaveEntry)
    }

    private fun assertNotEquals(expected: HighPositionPhase, actual: HighPositionPhase) {
        org.junit.Assert.assertNotEquals(expected, actual)
    }

    @Test
    fun invalidEvidenceCannotAuthorizeSecondWave() {
        val result: HighPositionDecision = HighPositionPolicy.evaluate(
            evidence(volumeRatio = Double.NaN),
        )

        assertEquals(HighPositionPhase.UNCERTAIN, result.phase)
        assertFalse(result.allowSecondWaveEntry)
    }

    @Test
    fun intradayEvaluationUsesLivePriceVolumeAndRealDualTimeframeGate() {
        val staleEvidence = evidence(
            price = 95.0,
            volumeRatio = 0.8,
            dualTimeframeAllowed = true,
        )

        val confirmed = HighPositionPolicy.evaluateIntraday(
            evidence = staleEvidence,
            price = 101.0,
            volumeRatio = 1.5,
            dualTimeframeAllowed = true,
        )
        val waiting = HighPositionPolicy.evaluateIntraday(
            evidence = staleEvidence,
            price = 101.0,
            volumeRatio = 1.5,
            dualTimeframeAllowed = false,
        )

        assertEquals(HighPositionPhase.SECOND_WAVE_CONFIRMED, confirmed.phase)
        assertTrue(confirmed.allowSecondWaveEntry)
        assertNotEquals(HighPositionPhase.SECOND_WAVE_CONFIRMED, waiting.phase)
        assertFalse(waiting.allowSecondWaveEntry)
    }

    // ── 久盘降档（时间衰减，5/8 费氏两档）──

    private fun bar(day: Int, high: Double) = com.example.stockmonitor.core.DayBar(
        "2026-11-%02d".format(day), high - 0.1, high, high - 0.3, high - 0.1, 1000.0,
    )

    @Test
    fun stallDaysCountsConsecutiveBarsWithoutNewHighAndResetsOnBreakout() {
        val bars = listOf(
            bar(1, 10.0),   // 首根无参照，不计
            bar(2, 10.5),   // 上攻（≥前高×1.005），清零
            bar(3, 10.4),   // 未创新高 → 1
            bar(4, 10.45),  // → 2
            bar(5, 10.6),   // 上攻突破，清零
            bar(6, 10.5),   // → 1
        )
        assertEquals(1, HighPositionPolicy.stallDays(bars))
        // 连续平台 8 根不攻 → 8
        val plateau = listOf(bar(1, 10.0)) + (2..9).map { bar(it, 10.02) }
        assertEquals(8, HighPositionPolicy.stallDays(plateau))
    }

    @Test
    fun stallAgingWarnsAtFiveDaysAndDowngradesAtEight() {
        val near = HighPositionPolicy.evaluate(evidence(stallDays = 5))
        assertEquals(HighPositionPhase.CONSOLIDATION, near.phase)
        assertEquals(StallAging.NEAR, near.stallAging)
        assertTrue(near.reason.contains("变盘临近"))
        assertFalse(near.reason.contains("减1/3"))
        assertEquals(11.60, near.stallStopPrice!!, 0.001)

        val down = HighPositionPolicy.evaluate(evidence(stallDays = 8))
        assertEquals(StallAging.DOWN, down.stallAging)
        assertTrue(down.reason.contains("久盘不攻"))
        assertTrue(down.reason.contains("减1/3锁定"))
        assertTrue(down.reason.contains("破位即走"))
        // 话术降档不动授权档位：久盘不是卖出事实
        assertTrue(down.allowHoldBase)
        assertFalse(down.allowBuy)

        val quiet = HighPositionPolicy.evaluate(evidence(stallDays = 4))
        assertEquals(StallAging.NONE, quiet.stallAging)
        assertFalse(quiet.reason.contains("横盘"))
    }

    @Test
    fun stallAgingAlsoAppliesToExtendedWatchAndCandidate() {
        val extended = HighPositionPolicy.evaluate(evidence(pullbackVolumeRatio = 1.2, stallDays = 8))
        assertEquals(HighPositionPhase.EXTENDED_WATCH, extended.phase)
        assertEquals(StallAging.DOWN, extended.stallAging)

        val candidate = HighPositionPolicy.evaluate(evidence(volumeRatio = 1.2, stallDays = 8))
        assertEquals(HighPositionPhase.SECOND_WAVE_CANDIDATE, candidate.phase)
        assertEquals(StallAging.DOWN, candidate.stallAging)
    }

    @Test
    fun stallAgingNeverAppliesOutsideHighPosition() {
        // 低位久盘是筑底常态（用户口径）：非高位区间永远不降档
        val low = HighPositionPolicy.evaluate(evidence(price = 10.0, stallDays = 99))
        assertEquals(HighPositionPhase.NONE, low.phase)
        assertEquals(StallAging.NONE, low.stallAging)
        assertFalse(low.reason.contains("横盘"))
    }

    @Test
    fun distributionRiskIsNotDoubledByStallAging() {
        val risk = HighPositionPolicy.evaluate(
            evidence(
                price = 11.95,
                gain5Pct = 0.4,
                volumeRatio = 1.8,
                pullbackVolumeRatio = 1.2,
                recentHighs = listOf(12.00, 11.98, 11.96, 11.95),
                stallDays = 8,
            ),
        )
        assertEquals(HighPositionPhase.DISTRIBUTION_RISK, risk.phase)
        assertTrue(risk.riskPriority)
        assertEquals(StallAging.NONE, risk.stallAging)
        assertFalse(risk.reason.contains("久盘"))
    }

    @Test
    fun stallAlertTextCarriesDisciplineAction() {
        val down = HighPositionPolicy.evaluate(evidence(stallDays = 8))
        val text = HighPositionPolicy.stallAlertText("测试股", down)
        assertTrue(text.contains("久盘不攻"))
        assertTrue(text.contains("减1/3"))
        assertTrue(text.contains("11.60"))
    }
}
