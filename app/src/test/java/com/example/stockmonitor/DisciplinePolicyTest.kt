package com.example.stockmonitor

import com.example.stockmonitor.analysis.DisciplinePolicy
import com.example.stockmonitor.analysis.PriceContext
import com.example.stockmonitor.analysis.PriceLocation
import com.example.stockmonitor.core.HoldingStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纪律止损防线（DisciplinePolicy）的口径测试：
 * 用户止损价/最大亏损%的换算与触发、短线/中线默认线的 ATR 缩放与截断、
 * 浮亏检查点的触及判定、比例原则三缓释。
 */
class DisciplinePolicyTest {

    // ── 用户止损：换算与触发 ──

    @Test
    fun userStopPriceBreachTriggersAlert() {
        // 跌破 0.5% 容忍才触发：9.5 × 0.995 = 9.4525
        assertTrue(DisciplinePolicy.userStopBreached(9.4, 9.5, null, 10.0))
        assertFalse(DisciplinePolicy.userStopBreached(9.47, 9.5, null, 10.0))
        assertFalse(DisciplinePolicy.userStopBreached(9.5, 9.5, null, 10.0))
    }

    @Test
    fun userStopPctConvertsToEffectivePrice() {
        assertEquals(9.5, DisciplinePolicy.effectiveStopPrice(null, -5.0, 10.0)!!, 0.001)
        assertTrue(DisciplinePolicy.userStopBreached(9.3, null, -5.0, 10.0))
    }

    @Test
    fun priceTakesPrecedenceOverPct() {
        assertEquals(9.5, DisciplinePolicy.effectiveStopPrice(9.5, -20.0, 10.0)!!, 0.001)
    }

    @Test
    fun neitherSetReturnsNullEffective() {
        assertNull(DisciplinePolicy.effectiveStopPrice(null, null, 10.0))
        assertFalse(DisciplinePolicy.userStopBreached(1.0, null, null, 10.0))
        // 成本缺失时百分比换算不出价格，视为未设
        assertNull(DisciplinePolicy.effectiveStopPrice(null, -5.0, 0.0))
    }

    // ── 短线/中线默认纪律线：ATR 缩放 + 区间截断 + 兜底 ──

    @Test
    fun styleStopShortScalesWithAtr() {
        // 短线 -3.0 × ATR：波动 2% → 纪律线 -6%
        assertEquals(-6.0, DisciplinePolicy.styleStopPct(HoldingStyle.SHORT, 2.0), 0.001)
    }

    @Test
    fun styleStopShortClipsAtBounds() {
        // 波动太小（银行股）截到 -5%（不因日常噪声触发）；波动太大（题材股）截到 -8%
        assertEquals(-5.0, DisciplinePolicy.styleStopPct(HoldingStyle.SHORT, 0.5), 0.001)
        assertEquals(-8.0, DisciplinePolicy.styleStopPct(HoldingStyle.SHORT, 4.0), 0.001)
    }

    @Test
    fun styleStopMidScalesWithAtr() {
        // 中线 -5.0 × ATR：波动 2.5% → 纪律线 -12.5%
        assertEquals(-12.5, DisciplinePolicy.styleStopPct(HoldingStyle.MID, 2.5), 0.001)
    }

    @Test
    fun styleStopMidClipsAtBounds() {
        assertEquals(-10.0, DisciplinePolicy.styleStopPct(HoldingStyle.MID, 1.0), 0.001)
        assertEquals(-15.0, DisciplinePolicy.styleStopPct(HoldingStyle.MID, 5.0), 0.001)
    }

    @Test
    fun styleStopFallbackWithoutAtr() {
        assertEquals(-6.0, DisciplinePolicy.styleStopPct(HoldingStyle.SHORT, null), 0.001)
        assertEquals(-12.0, DisciplinePolicy.styleStopPct(HoldingStyle.MID, null), 0.001)
        assertEquals(-6.0, DisciplinePolicy.styleStopPct(HoldingStyle.SHORT, 0.0), 0.001)
    }

    // ── 浮亏纪律检查点 ──

    @Test
    fun checkpointAtStyleLine() {
        // 短线 ATR=2 → 风格线 -6.0%；浮亏刚好越线，只触风格线不触 -10%
        val crossed = DisciplinePolicy.crossedCheckpoints(-6.0, HoldingStyle.SHORT, 2.0)
        assertEquals(1, crossed.size)
        assertTrue(crossed[0].contains("风格纪律线"))
    }

    @Test
    fun checkpointAtHealthWatch() {
        // 中线 ATR=3 → 风格线 -15%；浮亏 -12% 只触 -10% 检查点
        val crossed = DisciplinePolicy.crossedCheckpoints(-12.0, HoldingStyle.MID, 3.0)
        assertEquals(1, crossed.size)
        assertTrue(crossed[0].contains("浮亏检查点"))
    }

    @Test
    fun checkpointBothThresholds() {
        val crossed = DisciplinePolicy.crossedCheckpoints(-15.0, HoldingStyle.MID, 2.0)
        assertEquals(2, crossed.size)
    }

    @Test
    fun checkpointNoCrossWhenAbove() {
        assertTrue(DisciplinePolicy.crossedCheckpoints(-3.0, HoldingStyle.SHORT, 2.0).isEmpty())
        assertTrue(DisciplinePolicy.crossedCheckpoints(Double.NaN, HoldingStyle.SHORT, 2.0).isEmpty())
    }

    // ── 比例原则三缓释：低位 + 轻仓 + 无红灯 ──

    @Test
    fun mitigatedForLightLowUnflagged() {
        assertTrue(DisciplinePolicy.mitigated(PriceLocation.LOW, false, 2.0))
    }

    @Test
    fun mitigatedFalseForHighPosition() {
        // 高位不缓释；仓位 ≥5% 不缓释
        assertFalse(DisciplinePolicy.mitigated(PriceLocation.HIGH, false, 2.0))
        assertFalse(DisciplinePolicy.mitigated(PriceLocation.LOW, false, 8.0))
        assertFalse(DisciplinePolicy.mitigated(PriceLocation.LOW, false, null))
    }

    @Test
    fun mitigatedFalseForRedFlag() {
        assertFalse(DisciplinePolicy.mitigated(PriceLocation.LOW, true, 2.0))
    }

    // ── 文案分档 ──

    @Test
    fun userStopAlertTextSwitchesWordingByMitigation() {
        val soft = DisciplinePolicy.userStopAlertText(9.3, 9.5, HoldingStyle.SHORT, -7.0, true)
        assertTrue(soft.contains("去留"))
        assertTrue(soft.contains("不强制卖出"))
        val firm = DisciplinePolicy.userStopAlertText(9.3, 9.5, HoldingStyle.MID, -7.0, false)
        assertTrue(firm.contains("离场评估"))
        // 免责与风格提示两档都要带
        assertTrue(soft.contains(DisciplinePolicy.TRADE_CAVEAT))
        assertTrue(soft.contains("短线纪律"))
        assertTrue(firm.contains("中线纪律"))
    }

    @Test
    fun checkpointAndBleedTextRespectMitigation() {
        val soft = DisciplinePolicy.checkpointAlertText(-11.0, listOf("浮亏检查点 -10.0%"), HoldingStyle.MID, true)
        assertTrue(soft.contains("复核买入逻辑"))
        assertTrue(soft.contains("去留自定"))
        val firm = DisciplinePolicy.bleedAlertText(3, false)
        assertTrue(firm.contains("3 次"))
        assertTrue(firm.contains("评估离场"))
    }
}
