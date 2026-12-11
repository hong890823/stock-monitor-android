package com.example.stockmonitor.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PositionAllocationJsonTest {
    @Test
    fun roundTripPreservesIndependentConfigs() {
        val source = mapOf(
            "sh600000" to PositionAllocationConfig.normal(600.0),
            "sz000001" to PositionAllocationConfig.riskObservation(),
        )

        val decoded = PositionAllocationJson.decode(PositionAllocationJson.encode(source))

        assertEquals(source, decoded)
    }

    @Test
    fun malformedJsonIsRejectedSoStoreCanKeepOriginalRawValue() {
        assertThrows(IllegalArgumentException::class.java) {
            PositionAllocationJson.decode("{broken")
        }
    }

    @Test
    fun suggestionRoundTripPreservesDailyFields() {
        val source = mapOf(
            "sh600000" to PositionAllocationSuggestion(
                code = "sh600000",
                computedDate = "2026-12-04",
                baseRatio = 0.5,
                baseQuantityTarget = 500.0,
                quantityAtCalc = 1_000.0,
                confidence = 72,
                priorBaseRatio = 0.6,
                reasons = listOf("基本面未见恶化", "大盘偏弱下调一档"),
                dataGaps = listOf("板块环境暂缺"),
            ),
        )

        val decoded = PositionAllocationSuggestionJson.decode(
            PositionAllocationSuggestionJson.encode(source),
        )

        assertEquals(source, decoded)
    }

    @Test
    fun malformedSuggestionIsRejectedSoStoreCanRegenerate() {
        assertThrows(IllegalArgumentException::class.java) {
            PositionAllocationSuggestionJson.decode("{broken")
        }
    }

    @Test
    fun invalidEntryIsSkippedInsteadOfWipingEveryOtherConfig() {
        val decoded = PositionAllocationJson.decode(
            "{\"sh600000\":{\"mode\":\"NORMAL\",\"base_quantity_target\":600}," +
                "\"sz000001\":{\"mode\":\"NOT_A_MODE\",\"base_quantity_target\":100}," +
                "\"sz000002\":{\"mode\":\"NORMAL\",\"base_quantity_target\":-1}}",
        )

        assertEquals(setOf("sh600000"), decoded.keys)
        assertEquals(PositionAllocationConfig.normal(600.0), decoded["sh600000"])
    }
}
