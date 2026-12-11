package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.PositionAllocationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PositionAllocationRecommendationPolicyTest {
    @Test
    fun soundFundamentalsAndStrongTechnicalRecommendHealthyBaseAndRollingSplit() {
        val recommendation = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(
                quantity = 1_000.0,
                technicalScore = 82,
                technicalAllowsAdd = true,
                majorTrend = MajorTrend.UP,
                fundamentalLevel = HealthLevel.SOUND,
            ),
        )

        assertEquals(PositionAllocationMode.NORMAL, recommendation.mode)
        assertEquals(0.60, recommendation.baseRatio!!, 0.000001)
        assertEquals(600.0, recommendation.recommendedBaseQuantity!!, 0.000001)
        assertEquals(400.0, recommendation.recommendedRollingQuantity!!, 0.000001)
        assertTrue(recommendation.reasons.any { it.contains("基本面") })
        assertTrue(recommendation.reasons.any { it.contains("技术") })
    }

    @Test
    fun fundamentalAlertDoesNotAutomaticallyEraseTheHoldingPlan() {
        val recommendation = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(
                quantity = 1_000.0,
                technicalScore = 88,
                technicalAllowsAdd = true,
                majorTrend = MajorTrend.UP,
                fundamentalLevel = HealthLevel.ALERT,
            ),
        )

        assertEquals(PositionAllocationMode.NORMAL, recommendation.mode)
        assertTrue(recommendation.recommendedBaseQuantity!! > 0.0)
        assertTrue(recommendation.recommendedRollingQuantity!! > 0.0)
        assertTrue(recommendation.reasons.any { it.contains("亮红灯") })
    }

    @Test
    fun weakTechnicalTrendLowersBaseByOneTierButKeepsADefaultPlan() {
        val recommendation = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(
                quantity = 1_000.0, technicalScore = 25, trendWeak = true,
                majorTrend = MajorTrend.DOWN, fundamentalLevel = HealthLevel.NEUTRAL,
            ),
        )

        assertEquals(PositionAllocationMode.NORMAL, recommendation.mode)
        assertEquals(0.30, recommendation.baseRatio!!, 0.000001)
        assertEquals(300.0, recommendation.recommendedBaseQuantity!!, 0.000001)
        assertEquals(700.0, recommendation.recommendedRollingQuantity!!, 0.000001)
        assertTrue(recommendation.reasons.any { it.contains("下调一档") })
        assertTrue(recommendation.reasons.any { it.contains("持有价值") })
    }

    @Test
    fun technicalScoreAloneStillProducesTheDefaultAllocation() {
        val low = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(quantity = 1_000.0, technicalScore = 25, trendWeak = false),
        )
        val high = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(quantity = 1_000.0, technicalScore = 82, trendWeak = false),
        )

        assertEquals(500.0, low.recommendedBaseQuantity!!, 0.000001)
        assertEquals(500.0, high.recommendedBaseQuantity!!, 0.000001)
        assertTrue(low.dataGaps.any { it.contains("基本面") })
    }

    @Test
    fun missingFundamentalEvidenceFallsBackToDefaultRatioAndExplainsDataGaps() {
        val recommendation = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(quantity = 1_000.0),
        )

        assertEquals(PositionAllocationMode.NORMAL, recommendation.mode)
        assertEquals(0.45, recommendation.baseRatio!!, 0.000001)
        assertEquals(500.0, recommendation.recommendedBaseQuantity!!, 0.000001)
        assertEquals(500.0, recommendation.recommendedRollingQuantity!!, 0.000001)
        assertTrue(recommendation.summary.contains("45%"))
        assertTrue(recommendation.dataGaps.any { it.contains("基本面") })
        assertTrue(recommendation.reasons.any { it.contains("起步") })
    }

    @Test
    fun weakMarketLowersOneTierAndBullMarketRaisesOneTier() {
        val weak = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(
                quantity = 1_000.0,
                fundamentalLevel = HealthLevel.SOUND,
                marketRegime = MarketRegime.WEAK,
            ),
        )
        val strong = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(
                quantity = 1_000.0,
                fundamentalLevel = HealthLevel.NEUTRAL,
                technicalScore = 82,
                technicalAllowsAdd = true,
                marketRegime = MarketRegime.BULL,
            ),
        )

        assertEquals(500.0, weak.recommendedBaseQuantity!!, 0.000001)
        assertEquals(500.0, strong.recommendedBaseQuantity!!, 0.000001)
    }

    @Test
    fun dailyChangeIsCappedAtTenPercentagePoints() {
        val recommendation = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(
                quantity = 1_000.0,
                fundamentalLevel = HealthLevel.SOUND,
                marketRegime = MarketRegime.COLLAPSE,
                previousBaseRatio = 0.60,
            ),
        )

        // 基本面 60% 下调一档到 50%，本身就在单日 10 个百分点以内。
        assertEquals(0.50, recommendation.baseRatio!!, 0.000001)

        val forcedReset = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(
                quantity = 1_000.0,
                fundamentalLevel = HealthLevel.ALERT,
                marketRegime = MarketRegime.COLLAPSE,
                previousBaseRatio = 0.60,
            ),
        )
        // 25% - 10% = 15%，再按单日限幅只能先到 50%，并下限 20%。
        assertEquals(0.50, forcedReset.baseRatio!!, 0.000001)
    }

    @Test
    fun recommendationWithFundamentalEvidenceRoundsBaseToLots() {
        val recommendation = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(quantity = 800.0, fundamentalLevel = HealthLevel.NEUTRAL),
        )

        assertEquals(300.0, recommendation.recommendedBaseQuantity!!, 0.000001)
        assertEquals(500.0, recommendation.recommendedRollingQuantity!!, 0.000001)
        assertTrue(recommendation.summary.contains("建议底仓 300 股"))
        assertTrue(recommendation.summary.contains("滚动仓 500 股"))
    }
}
