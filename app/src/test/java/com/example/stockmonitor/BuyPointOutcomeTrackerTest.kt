package com.example.stockmonitor

import com.example.stockmonitor.analysis.BuyPointOutcomeTracker
import com.example.stockmonitor.analysis.BuyPointPerformanceReport
import com.example.stockmonitor.core.BuyPointClose
import com.example.stockmonitor.core.BuyPointOutcome
import com.example.stockmonitor.core.BuyPointOutcomeJson
import com.example.stockmonitor.core.DayBar
import com.example.stockmonitor.core.ObservationCandidate
import com.example.stockmonitor.core.ObservationSnapshot
import com.example.stockmonitor.core.ObservationStage
import com.example.stockmonitor.core.ObservationStatusChange
import com.example.stockmonitor.core.ObservationStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 买点盈亏结算口径测试（2026-12-15）：最高两档、入档日收盘买入、T+1~T+3、
 * 同档连续只记一笔、离开后再次入档算新的一笔。
 */
class BuyPointOutcomeTrackerTest {

    private fun snapshot(
        date: String,
        stage: ObservationStage,
        code: String = "sh600000",
        name: String = "测试股",
    ) = ObservationSnapshot(
        code = code,
        name = name,
        date = date,
        stage = stage,
        strategy = ObservationStrategy.PRE_BREAKOUT,
        score = 2,
        price = 10.0,
        changePct = 0.0,
        weakDays = 0,
        observedDays = 1,
        stopPrice = 9.0,
        reason = "",
    )

    private fun candidate(
        stage: ObservationStage,
        evaluatedDate: String,
        code: String = "sh600000",
        strategy: ObservationStrategy = ObservationStrategy.PRE_BREAKOUT,
    ) = ObservationCandidate(
        code = code,
        name = "测试股",
        addedDate = "2026-12-01",
        lastEvaluatedDate = evaluatedDate,
        stage = stage,
        score = 2,
        weakDays = 0,
        strategy = strategy,
    )

    private fun bar(
        date: String,
        close: Double,
        high: Double = close,
        low: Double = close,
    ) = DayBar(date = date, open = close, high = high, low = low, close = close, volume = 1000.0)

    @Test
    fun tierOnlyCoversTopTwoStages() {
        assertEquals(ObservationStage.BUY_CANDIDATE, BuyPointOutcomeTracker.tierOf(ObservationStage.BUY_CANDIDATE))
        assertEquals(ObservationStage.NEAR_ENTRY, BuyPointOutcomeTracker.tierOf(ObservationStage.NEAR_ENTRY))
        assertNull(BuyPointOutcomeTracker.tierOf(ObservationStage.OBSERVING))
        assertNull(BuyPointOutcomeTracker.tierOf(ObservationStage.ELIMINATED))
    }

    @Test
    fun sameTierNextDayDoesNotCreateNewEntry() {
        val events = BuyPointOutcomeTracker.todayEntryEvents(
            pool = listOf(candidate(ObservationStage.NEAR_ENTRY, "2026-12-15")),
            snapshots = listOf(snapshot("2026-12-12", ObservationStage.NEAR_ENTRY)),
            today = "2026-12-15",
        )
        assertTrue(events.isEmpty())
    }

    @Test
    fun enteringTierFromObservingCreatesEntry() {
        val events = BuyPointOutcomeTracker.todayEntryEvents(
            pool = listOf(candidate(ObservationStage.NEAR_ENTRY, "2026-12-15")),
            snapshots = listOf(snapshot("2026-12-12", ObservationStage.OBSERVING)),
            today = "2026-12-15",
        )
        assertEquals(1, events.size)
        assertEquals(ObservationStage.NEAR_ENTRY, events.single().tier)
        assertEquals("2026-12-15", events.single().date)
    }

    @Test
    fun downgradeFromConfirmedCountsAsNearEntry() {
        val events = BuyPointOutcomeTracker.todayEntryEvents(
            pool = listOf(candidate(ObservationStage.NEAR_ENTRY, "2026-12-15")),
            snapshots = listOf(snapshot("2026-12-12", ObservationStage.BUY_CANDIDATE)),
            today = "2026-12-15",
        )
        assertEquals(ObservationStage.NEAR_ENTRY, events.single().tier)
    }

    @Test
    fun staleEvaluationDoesNotCreateEntry() {
        val events = BuyPointOutcomeTracker.todayEntryEvents(
            pool = listOf(candidate(ObservationStage.BUY_CANDIDATE, "2026-12-12")),
            snapshots = emptyList(),
            today = "2026-12-15",
        )
        assertTrue(events.isEmpty())
    }

    @Test
    fun multipleStrategiesUseBestStage() {
        val pool = listOf(
            candidate(ObservationStage.OBSERVING, "2026-12-15", strategy = ObservationStrategy.PRE_BREAKOUT),
            candidate(ObservationStage.BUY_CANDIDATE, "2026-12-15", strategy = ObservationStrategy.LEADER),
        )
        val events = BuyPointOutcomeTracker.todayEntryEvents(
            pool = pool,
            snapshots = listOf(snapshot("2026-12-12", ObservationStage.OBSERVING)),
            today = "2026-12-15",
        )
        assertEquals(ObservationStage.BUY_CANDIDATE, events.single().tier)
    }

    @Test
    fun statusChangeTodayWinsOverConflictingSnapshot() {
        val enteredToday = candidate(ObservationStage.NEAR_ENTRY, "2026-12-15").copy(
            statusChanges = listOf(
                ObservationStatusChange(
                    date = "2026-12-15",
                    atMs = 0L,
                    previousStage = ObservationStage.OBSERVING,
                    stage = ObservationStage.NEAR_ENTRY,
                    reason = "",
                ),
            ),
        )
        val events = BuyPointOutcomeTracker.todayEntryEvents(
            pool = listOf(enteredToday),
            // 快照在 12-12 已是同档（例如中途离开又回来），以今天的状态变更为准。
            snapshots = listOf(snapshot("2026-12-12", ObservationStage.NEAR_ENTRY)),
            today = "2026-12-15",
        )
        assertEquals(1, events.size)
    }

    @Test
    fun noStatusChangeTodayMeansNoNewEntry() {
        val enteredEarlier = candidate(ObservationStage.BUY_CANDIDATE, "2026-12-15").copy(
            statusChanges = listOf(
                ObservationStatusChange(
                    date = "2026-12-10",
                    atMs = 0L,
                    previousStage = ObservationStage.OBSERVING,
                    stage = ObservationStage.BUY_CANDIDATE,
                    reason = "",
                ),
            ),
        )
        val events = BuyPointOutcomeTracker.todayEntryEvents(
            pool = listOf(enteredEarlier),
            snapshots = emptyList(),
            today = "2026-12-15",
        )
        assertTrue(events.isEmpty())
    }

    @Test
    fun intradayWobbleBackToSameTierIsNotNewEntry() {
        val wobbled = candidate(ObservationStage.BUY_CANDIDATE, "2026-12-15").copy(
            statusChanges = listOf(
                ObservationStatusChange(
                    date = "2026-12-15",
                    atMs = 0L,
                    previousStage = ObservationStage.BUY_CANDIDATE,
                    stage = ObservationStage.OBSERVING,
                    reason = "",
                ),
                ObservationStatusChange(
                    date = "2026-12-15",
                    atMs = 1L,
                    previousStage = ObservationStage.OBSERVING,
                    stage = ObservationStage.BUY_CANDIDATE,
                    reason = "",
                ),
            ),
        )
        val events = BuyPointOutcomeTracker.todayEntryEvents(
            pool = listOf(wobbled),
            snapshots = emptyList(),
            today = "2026-12-15",
        )
        assertTrue(events.isEmpty())
    }

    @Test
    fun backfillSkipsFirstSnapshotAndCountsTierChanges() {
        val events = BuyPointOutcomeTracker.backfillEntryEvents(
            snapshots = listOf(
                snapshot("2026-12-01", ObservationStage.NEAR_ENTRY),
                snapshot("2026-12-02", ObservationStage.NEAR_ENTRY),
                snapshot("2026-12-03", ObservationStage.BUY_CANDIDATE),
                snapshot("2026-12-04", ObservationStage.NEAR_ENTRY),
            ),
            today = "2026-12-15",
        )
        assertEquals(listOf("2026-12-03", "2026-12-04"), events.map { it.date })
        assertEquals(
            listOf(ObservationStage.BUY_CANDIDATE, ObservationStage.NEAR_ENTRY),
            events.map { it.tier },
        )
    }

    @Test
    fun settleFillsThreeClosesAndExtremes() {
        val outcome = BuyPointOutcome(
            code = "sh600000",
            name = "测试股",
            tier = ObservationStage.BUY_CANDIDATE,
            entryDate = "2026-12-01",
            entryPrice = 10.0,
        )
        val settled = BuyPointOutcomeTracker.settle(
            outcome = outcome,
            bars = listOf(
                bar("2026-12-01", 10.0),
                bar("2026-12-02", 10.2, high = 10.3, low = 10.1),
                bar("2026-12-03", 9.9, high = 10.0, low = 9.8),
                bar("2026-12-04", 10.5, high = 10.6, low = 10.4),
                bar("2026-12-05", 11.0),
            ),
            today = "2026-12-15",
        )
        assertTrue(settled.settled)
        assertEquals(3, settled.closes.size)
        assertEquals(listOf(10.2, 9.9, 10.5), settled.closes.map { it.close })
        assertEquals(10.6, settled.highPrice!!, 0.0001)
        assertEquals(9.8, settled.lowPrice!!, 0.0001)
        assertEquals(6.0, settled.maxGainPct!!, 0.0001)
        assertEquals(-2.0, settled.maxDrawdownPct!!, 0.0001)
    }

    @Test
    fun settleKeepsOpenWhenFewerThanThreeDays() {
        val outcome = BuyPointOutcome(
            code = "sh600000",
            name = "测试股",
            tier = ObservationStage.NEAR_ENTRY,
            entryDate = "2026-12-01",
            entryPrice = 10.0,
        )
        val settled = BuyPointOutcomeTracker.settle(
            outcome = outcome,
            bars = listOf(bar("2026-12-02", 10.2)),
            today = "2026-12-02",
        )
        assertFalse(settled.settled)
        assertEquals(1, settled.closes.size)
    }

    @Test
    fun settleFallsBackToTodayQuoteAndDoesNotWipeExistingCloses() {
        val outcome = BuyPointOutcome(
            code = "sh600000",
            name = "测试股",
            tier = ObservationStage.BUY_CANDIDATE,
            entryDate = "2026-12-01",
            entryPrice = 10.0,
            closes = listOf(BuyPointClose("2026-12-02", 10.2)),
        )
        // 日线缺今天那根：用当日行情补齐，不能把已有的 T+1 清掉。
        val withQuote = BuyPointOutcomeTracker.settle(
            outcome = outcome,
            bars = listOf(bar("2026-12-01", 10.0), bar("2026-12-02", 10.2)),
            today = "2026-12-03",
            todayClose = 10.4,
        )
        assertEquals(listOf("2026-12-02", "2026-12-03"), withQuote.closes.map { it.date })
        // 接口临时失败（空日线）时保持原记录，不清空已补齐的 T+n。
        val withEmptyBars = BuyPointOutcomeTracker.settle(
            outcome = outcome,
            bars = emptyList(),
            today = "2026-12-03",
        )
        assertEquals(outcome, withEmptyBars)
    }

    @Test
    fun mergeKeepsRicherRecordForSameKey() {
        val key = "BUY_CANDIDATE|sh600000|2026-12-01"
        val open = BuyPointOutcome(
            code = "sh600000",
            name = "测试股",
            tier = ObservationStage.BUY_CANDIDATE,
            entryDate = "2026-12-01",
            entryPrice = 10.0,
        )
        val settled = open.copy(
            closes = listOf(
                BuyPointClose("2026-12-02", 10.2),
                BuyPointClose("2026-12-03", 10.3),
                BuyPointClose("2026-12-04", 10.4),
            ),
            settled = true,
            updatedDate = "2026-12-04",
        )
        val merged = BuyPointOutcomeTracker.merge(listOf(settled), listOf(open))
        assertEquals(1, merged.size)
        assertEquals(key, merged.single().key)
        assertTrue(merged.single().settled)
    }

    @Test
    fun jsonRoundTripKeepsSettlementFields() {
        val outcome = BuyPointOutcome(
            code = "sh600000",
            name = "测试股",
            tier = ObservationStage.NEAR_ENTRY,
            entryDate = "2026-12-01",
            entryPrice = 10.0,
            closes = listOf(
                BuyPointClose("2026-12-02", 10.2),
                BuyPointClose("2026-12-03", 9.9),
            ),
            highPrice = 10.4,
            lowPrice = 9.8,
            settled = false,
            updatedDate = "2026-12-03",
        )
        val decoded = BuyPointOutcomeJson.decode(BuyPointOutcomeJson.encode(listOf(outcome)))
        assertEquals(listOf(outcome), decoded)
    }

    @Test
    fun reportComputesWinRatePerHorizon() {
        fun outcome(tier: ObservationStage, closes: List<Double>) = BuyPointOutcome(
            code = "sh600000",
            name = "测试股",
            tier = tier,
            entryDate = "2026-12-01",
            entryPrice = 10.0,
            closes = closes.mapIndexed { index, close ->
                BuyPointClose("2026-12-0${index + 2}", close)
            },
            settled = true,
        )
        val outcomes = listOf(
            outcome(ObservationStage.BUY_CANDIDATE, listOf(10.1, 10.2, 10.3)),
            outcome(ObservationStage.BUY_CANDIDATE, listOf(9.8, 9.9, 9.7)),
            outcome(ObservationStage.BUY_CANDIDATE, listOf(10.3, 10.4, 10.5)),
        )
        val stats = BuyPointPerformanceReport.tierStats(outcomes, ObservationStage.BUY_CANDIDATE)
        val t1 = stats.horizons.first { it.horizon == 1 }
        assertEquals(3, t1.samples)
        assertEquals(2, t1.upCount)
        assertEquals(2 * 100.0 / 3, t1.upRatePct, 0.0001)
        assertTrue(BuyPointPerformanceReport.text(outcomes, "2026-12-15").contains("第一档 买点已确认"))
        assertTrue(BuyPointPerformanceReport.csv(outcomes).startsWith("entry_date,code,name,tier"))
    }
}