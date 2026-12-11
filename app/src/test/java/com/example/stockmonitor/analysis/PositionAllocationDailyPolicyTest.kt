package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.PositionAllocationSuggestion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PositionAllocationDailyPolicyTest {
    @Test
    fun recommendationBecomesADatedSuggestion() {
        val recommendation = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(
                quantity = 1_000.0,
                fundamentalLevel = HealthLevel.NEUTRAL,
            ),
        )

        val suggestion = PositionAllocationDailyPolicy.suggestion(
            code = "sh600000",
            date = "2026-12-04",
            quantity = 1_000.0,
            recommendation = recommendation,
            priorBaseRatio = 0.40,
        )

        assertEquals("sh600000", suggestion!!.code)
        assertEquals("2026-12-04", suggestion.computedDate)
        assertEquals(400.0, suggestion.baseQuantityTarget, 0.000001)
        assertEquals(600.0, suggestion.rollingQuantityAtCalc, 0.000001)
        assertEquals(0.40, suggestion.priorBaseRatio!!, 0.000001)
    }

    @Test
    fun invalidQuantityDoesNotCreateASuggestion() {
        val recommendation = PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(
                quantity = 1_000.0,
                fundamentalLevel = HealthLevel.NEUTRAL,
            ),
        )

        assertNull(
            PositionAllocationDailyPolicy.suggestion(
                code = "sh600000",
                date = "2026-12-04",
                quantity = 0.0,
                recommendation = recommendation,
                priorBaseRatio = null,
            ),
        )
    }

    @Test
    fun sameDayRecomputeKeepsThePriorDayAsTheLimitBaseline() {
        val previous = PositionAllocationSuggestion(
            code = "sh600000",
            computedDate = "2026-12-04",
            baseRatio = 0.50,
            baseQuantityTarget = 500.0,
            quantityAtCalc = 1_000.0,
            confidence = 60,
            priorBaseRatio = 0.60,
        )

        assertEquals(0.60, PositionAllocationDailyPolicy.priorRatioFor("2026-12-04", previous)!!, 0.000001)
    }

    @Test
    fun nextDayUsesThePreviousSuggestionRatioAsTheLimitBaseline() {
        val previous = PositionAllocationSuggestion(
            code = "sh600000",
            computedDate = "2026-12-04",
            baseRatio = 0.50,
            baseQuantityTarget = 500.0,
            quantityAtCalc = 1_000.0,
            confidence = 60,
            priorBaseRatio = 0.60,
        )

        assertEquals(0.50, PositionAllocationDailyPolicy.priorRatioFor("2026-12-05", previous)!!, 0.000001)
    }
}