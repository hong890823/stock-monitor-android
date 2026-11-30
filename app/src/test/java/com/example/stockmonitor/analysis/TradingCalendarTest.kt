package com.example.stockmonitor.analysis

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * 成交额时间窗判定（2026-11-30 修复）：午休/盘前的槽位停发不是收盘。
 * 结算采样与全天预估的窗口判定必须把午休算进日盘，
 * 不能沿用 turnoverSlotMinute（isMarketOpen）的空档。
 */
class TradingCalendarTest {

    /** 2026-10-19 是周一。 */
    private fun at(minuteOfDay: Int): Calendar =
        Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai")).apply {
            set(2026, Calendar.OCTOBER, 19, minuteOfDay / 60, minuteOfDay % 60, 0)
            set(Calendar.MILLISECOND, 0)
        }

    /** 2026-10-17 是周六。 */
    private fun saturdayAt(minuteOfDay: Int): Calendar =
        Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai")).apply {
            set(2026, Calendar.OCTOBER, 17, minuteOfDay / 60, minuteOfDay % 60, 0)
            set(Calendar.MILLISECOND, 0)
        }

    @Test
    fun predictWindowCoversDaySessionIncludingLunchBreak() {
        assertFalse(TradingCalendar.inTurnoverPredictWindow(at(9 * 60 + 29)))
        assertTrue(TradingCalendar.inTurnoverPredictWindow(at(9 * 60 + 30)))
        assertTrue(TradingCalendar.inTurnoverPredictWindow(at(11 * 60 + 29)))
        // 午休：半天已过、外推仍有效，预估照常展示（回归：曾被 turnoverSlotMinute 空档误杀）。
        assertTrue(TradingCalendar.inTurnoverPredictWindow(at(11 * 60 + 48)))
        assertTrue(TradingCalendar.inTurnoverPredictWindow(at(13 * 60)))
        assertTrue(TradingCalendar.inTurnoverPredictWindow(at(14 * 60 + 59)))
        // 收盘后成交额是确定值，不再预估。
        assertFalse(TradingCalendar.inTurnoverPredictWindow(at(15 * 60)))
        assertFalse(TradingCalendar.inTurnoverPredictWindow(at(15 * 60 + 35)))
    }

    @Test
    fun predictWindowClosedOnWeekend() {
        assertFalse(TradingCalendar.inTurnoverPredictWindow(saturdayAt(10 * 60)))
    }

    @Test
    fun settleWindowIsAfterCloseOnly() {
        assertFalse(TradingCalendar.inTurnoverSettleWindow(at(9 * 60)))
        // 午休不是收盘：半日额不能钉成全天结算值（回归：曾被当成结算窗口）。
        assertFalse(TradingCalendar.inTurnoverSettleWindow(at(11 * 60 + 48)))
        assertFalse(TradingCalendar.inTurnoverSettleWindow(at(14 * 60 + 59)))
        assertTrue(TradingCalendar.inTurnoverSettleWindow(at(15 * 60)))
        // 上证终值修订到 ~15:35，晚间仍可补采。
        assertTrue(TradingCalendar.inTurnoverSettleWindow(at(15 * 60 + 35)))
        assertTrue(TradingCalendar.inTurnoverSettleWindow(at(20 * 60)))
    }

    @Test
    fun settleWindowClosedOnWeekend() {
        assertFalse(TradingCalendar.inTurnoverSettleWindow(saturdayAt(15 * 60 + 35)))
    }
}
