package com.example.stockmonitor

import com.example.stockmonitor.analysis.HoldingBreakTracker
import com.example.stockmonitor.core.Quote
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 破位→收复循环计数（HoldingBreakTracker.cycleCount）：阴跌磨损升级的数据源。
 * 计数独立于 episode 生命周期——收复后 episode 已删，次数仍要可读。
 */
class HoldingBreakCycleTest {

    private val today = "2026-11-30"

    private fun quote(code: String, price: Double) = Quote(
        code = code,
        name = "测试股",
        price = price,
        prevClose = 20.0,
        open = 20.0,
        high = maxOf(price, 20.0),
        low = minOf(price, 20.0),
        volume = 100_000.0,
        turnover = 1_000_000.0,
        quoteDate = today,
    )

    @Test
    fun breakThenRecoverIncrementsCycleCount() {
        val tracker = HoldingBreakTracker()
        // 跌破支撑 20×(1-0.5%)：episode 建立（破位事实）
        tracker.observe(quote("sh600000", 19.0), support = 20.0, atrPct = 1.0, today = today, nowMs = 1_000L)
        assertEquals(0, tracker.cycleCount("sh600000"))
        // 收回支撑上方：一轮破位→收复走完，计数 +1
        tracker.observe(quote("sh600000", 20.5), support = 20.0, atrPct = 1.0, today = today, nowMs = 2_000L)
        assertEquals(1, tracker.cycleCount("sh600000"))
        // 再破再收：第二轮
        tracker.observe(quote("sh600000", 19.5), support = 20.0, atrPct = 1.0, today = today, nowMs = 3_000L)
        tracker.observe(quote("sh600000", 20.1), support = 20.0, atrPct = 1.0, today = today, nowMs = 4_000L)
        assertEquals(2, tracker.cycleCount("sh600000"))
    }

    @Test
    fun noIncrementWithoutPriorBreak() {
        val tracker = HoldingBreakTracker()
        // 从未破位，直接在支撑上方：什么都不计
        tracker.observe(quote("sh600000", 20.5), support = 20.0, atrPct = 1.0, today = today, nowMs = 1_000L)
        assertEquals(0, tracker.cycleCount("sh600000"))
        // 无效行情（日期不符）清 episode 但不计数
        tracker.observe(quote("sh600000", 19.0), support = 20.0, atrPct = 1.0, today = today, nowMs = 2_000L)
        tracker.observe(
            quote("sh600000", 20.5).copy(quoteDate = "2026-11-29"),
            support = 20.0, atrPct = 1.0, today = today, nowMs = 3_000L,
        )
        assertEquals(0, tracker.cycleCount("sh600000"))
    }

    @Test
    fun clearResetsCycleCount() {
        val tracker = HoldingBreakTracker()
        tracker.observe(quote("sh600000", 19.0), support = 20.0, atrPct = 1.0, today = today, nowMs = 1_000L)
        tracker.observe(quote("sh600000", 20.5), support = 20.0, atrPct = 1.0, today = today, nowMs = 2_000L)
        assertEquals(1, tracker.cycleCount("sh600000"))
        tracker.clear()
        assertEquals(0, tracker.cycleCount("sh600000"))
    }

    @Test
    fun retainCodesKeepsCycleCounts() {
        val tracker = HoldingBreakTracker()
        tracker.observe(quote("sh600000", 19.0), support = 20.0, atrPct = 1.0, today = today, nowMs = 1_000L)
        tracker.observe(quote("sh600000", 20.5), support = 20.0, atrPct = 1.0, today = today, nowMs = 2_000L)
        tracker.retainCodes(setOf("sh600000"))
        assertEquals(1, tracker.cycleCount("sh600000"))
        tracker.retainCodes(emptySet())
        assertEquals(0, tracker.cycleCount("sh600000"))
    }
}
