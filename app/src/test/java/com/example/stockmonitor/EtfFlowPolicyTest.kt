package com.example.stockmonitor

import com.example.stockmonitor.analysis.EtfFlowPolicy
import com.example.stockmonitor.analysis.EtfFlowTracker
import com.example.stockmonitor.core.EtfFlowJson
import com.example.stockmonitor.core.EtfSharePoint
import com.example.stockmonitor.core.EtfSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ETF 资金证据（只读证据层）的口径测试：份额方向 × 价格方向的定性解读、
 * 溢价情绪词、份额死区、份额日史的记录与落盘往返。
 */
class EtfFlowPolicyTest {

    private fun snap(
        code: String = "510300",
        changePct: Double = 1.0,
        turnoverYi: Double = 100.0,
        premiumPct: Double? = 0.2,
        totalShares: Double = 1.0e10,
        quoteDate: String = "2026-11-27",
    ) = EtfSnapshot(
        code = code,
        name = if (code == "510300") "沪深300ETF华泰柏瑞" else "创业板ETF易方达",
        price = 4.0,
        prevClose = 3.96,
        changePct = changePct,
        turnoverYi = turnoverYi,
        totalShares = totalShares,
        nav = 3.99,
        premiumPct = premiumPct,
        quoteDate = quoteDate,
    )

    // ── 份额方向 × 价格方向的四象限 ──

    @Test
    fun netSubscriptionWithRisingPriceReadsAsEntry() {
        val text = EtfFlowPolicy.evidenceText(listOf(snap(changePct = 2.0)), mapOf("510300" to 1.2))!!
        assertTrue(text.contains("净申购伴上涨，增量资金进场"))
    }

    @Test
    fun netSubscriptionWithWeakPriceReadsAsSupport() {
        val text = EtfFlowPolicy.evidenceText(listOf(snap(changePct = -1.0)), mapOf("510300" to 0.8))!!
        assertTrue(text.contains("净申购但价格弱，疑似承接托底"))
    }

    @Test
    fun netRedemptionWithRisingPriceWarnsDistribution() {
        val text = EtfFlowPolicy.evidenceText(listOf(snap(changePct = 2.0)), mapOf("510300" to -0.9))!!
        assertTrue(text.contains("净赎回伴上涨，警惕反弹出货"))
    }

    @Test
    fun netRedemptionWithFallingPriceReadsAsExit() {
        val text = EtfFlowPolicy.evidenceText(listOf(snap(changePct = -2.0)), mapOf("510300" to -0.9))!!
        assertTrue(text.contains("净赎回伴下跌，资金离场"))
    }

    // ── 死区 / 缺数据 / 溢价词 ──

    @Test
    fun tinyShareMoveIsFlatNotDirectional() {
        val text = EtfFlowPolicy.evidenceText(listOf(snap()), mapOf("510300" to 0.03))!!
        assertTrue(text.contains("基本持平"))
        assertTrue(!text.contains("净申购"))
    }

    @Test
    fun missingShareComparisonIsSaidNotGuessed() {
        val text = EtfFlowPolicy.evidenceText(listOf(snap()), mapOf("510300" to null))!!
        assertTrue(text.contains("对比暂缺"))
    }

    @Test
    fun premiumWordsOnlyBeyondNoteBound() {
        val hot = EtfFlowPolicy.evidenceText(listOf(snap(premiumPct = 0.9)), mapOf("510300" to null))!!
        assertTrue(hot.contains("追价情绪偏高"))
        val cold = EtfFlowPolicy.evidenceText(listOf(snap(premiumPct = -0.8)), mapOf("510300" to null))!!
        assertTrue(cold.contains("折价有抛压"))
        val mild = EtfFlowPolicy.evidenceText(listOf(snap(premiumPct = 0.3)), mapOf("510300" to null))!!
        assertTrue(!mild.contains("追价") && !mild.contains("抛压"))
    }

    @Test
    fun emptySnapshotsProduceNoLine() {
        assertNull(EtfFlowPolicy.evidenceText(emptyList(), emptyMap()))
    }

    @Test
    fun usesShortNamesForBothEtfs() {
        val text = EtfFlowPolicy.evidenceText(
            listOf(snap(code = "510300"), snap(code = "159915")),
            mapOf("510300" to null, "159915" to null),
        )!!
        assertTrue(text.contains("300ETF"))
        assertTrue(text.contains("创业板ETF"))
    }

    // ── 份额日史账本 ──

    @Test
    fun trackerComparesAgainstPreviousTradingDay() {
        val tracker = EtfFlowTracker()
        // 首日：无对比基线
        val first = tracker.record(listOf(snap(totalShares = 1.0e10, quoteDate = "2026-11-26")))
        assertNull(first["510300"])
        // 次日份额 +1%：对比上一交易日
        val second = tracker.record(listOf(snap(totalShares = 1.01e10, quoteDate = "2026-11-27")))
        assertEquals(1.0, second["510300"]!!, 0.01)
        // 同日多次记录只更新当日点，不产生虚假「上一日」
        val sameDay = tracker.record(listOf(snap(totalShares = 1.011e10, quoteDate = "2026-11-27")))
        assertEquals(1.1, sameDay["510300"]!!, 0.01)
    }

    @Test
    fun historySurvivesJsonRoundTripAndCapsDays() {
        val points = (1..12).map { EtfSharePoint("2026-11-%02d".format(it), 1000.0 + it) }
        val decoded = EtfFlowJson.decode(EtfFlowJson.encode(mapOf("510300" to points)))
        val restored = decoded["510300"]!!
        // 超过 MAX_DAYS 的旧点被裁掉，顺序保持
        assertEquals(EtfFlowJson.MAX_DAYS, restored.size)
        assertEquals("2026-11-03", restored.first().date)
        assertEquals("2026-11-12", restored.last().date)

        val tracker = EtfFlowTracker()
        tracker.load(decoded)
        val change = tracker.record(listOf(snap(totalShares = 1010.0, quoteDate = "2026-11-13")))
        // 对比上一记录日（11-12 的 1012）：1010/1012-1 ≈ -0.20%
        assertEquals(-0.20, change["510300"]!!, 0.01)
    }
}
