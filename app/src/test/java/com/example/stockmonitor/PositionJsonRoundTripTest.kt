package com.example.stockmonitor

import com.example.stockmonitor.core.HoldingStyle
import com.example.stockmonitor.core.Portfolio
import com.example.stockmonitor.core.PortfolioJson
import com.example.stockmonitor.core.Position
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * portfolio.json 纪律止损三字段（stop_loss_price / stop_loss_pct / holding_style）的
 * 向后兼容与往返一致性：旧档没有这些键 → 未设/未设/中线；未设字段不落键。
 */
class PositionJsonRoundTripTest {

    @Test
    fun oldJsonWithoutNewFieldsParsesDefaults() {
        val old = """
            {"total_capital":100000,"available_capital_delta":50000,
             "positions":[{"code":"sh600000","name":"浦发银行","quantity":1000,"cost":8.5}]}
        """.trimIndent()
        val portfolio = PortfolioJson.decode(old)
        val position = portfolio.positions.single()
        assertNull(position.stopLossPrice)
        assertNull(position.stopLossPct)
        assertEquals(HoldingStyle.MID, position.holdingStyle)
    }

    @Test
    fun newJsonRoundTripsAllFields() {
        val portfolio = Portfolio(
            totalCapital = 100_000.0,
            positions = mutableListOf(
                Position(
                    "sh600000", "浦发银行", 1_000.0, 8.5,
                    stopLossPrice = 8.0,
                    stopLossPct = -5.0,
                    holdingStyle = HoldingStyle.SHORT,
                ),
            ),
        )
        val decoded = PortfolioJson.decode(PortfolioJson.encode(portfolio).toString())
        val position = decoded.positions.single()
        assertEquals(8.0, position.stopLossPrice!!, 0.001)
        assertEquals(-5.0, position.stopLossPct!!, 0.001)
        assertEquals(HoldingStyle.SHORT, position.holdingStyle)
    }

    @Test
    fun invalidHoldingStyleFallsBackToMid() {
        val raw = """
            {"total_capital":0,"available_capital_delta":0,
             "positions":[{"code":"sh600000","name":"浦发银行","quantity":1000,"cost":8.5,
             "holding_style":"UNKNOWN"}]}
        """.trimIndent()
        assertEquals(HoldingStyle.MID, PortfolioJson.decode(raw).positions.single().holdingStyle)
    }

    @Test
    fun negativeStopLossPctPreservedAndPositiveRejected() {
        val raw = """
            {"total_capital":0,"available_capital_delta":0,
             "positions":[
               {"code":"sh600000","name":"浦发银行","quantity":1000,"cost":8.5,"stop_loss_pct":-5.0},
               {"code":"sz000001","name":"平安银行","quantity":500,"cost":10.0,"stop_loss_pct":5.0}]}
        """.trimIndent()
        val positions = PortfolioJson.decode(raw).positions
        assertEquals(-5.0, positions[0].stopLossPct!!, 0.001)
        // 正数的止损百分比按未设处理（边界口径）
        assertNull(positions[1].stopLossPct)
    }

    @Test
    fun nullStopFieldsOmittedFromJson() {
        val portfolio = Portfolio(
            positions = mutableListOf(Position("sh600000", "浦发银行", 1_000.0, 8.5)),
        )
        val item = PortfolioJson.encode(portfolio).getJSONArray("positions").getJSONObject(0)
        assertEquals(false, item.has("stop_loss_price"))
        assertEquals(false, item.has("stop_loss_pct"))
        assertEquals(HoldingStyle.MID.name, item.getString("holding_style"))
    }
}
