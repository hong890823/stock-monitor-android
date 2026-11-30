package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.ObservationCandidate
import com.example.stockmonitor.core.ObservationSnapshot
import com.example.stockmonitor.core.ObservationStage
import com.example.stockmonitor.core.ObservationStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 可参与候选隔日对账（2026-11-30）：掉榜名单不冤枉未复评的票，
 * 次日命中率只认相邻复评日、不拿多日波动冒充次日。
 */
class CandidateReconciliationTest {

    private fun snap(
        code: String,
        date: String,
        stage: ObservationStage = ObservationStage.BUY_CANDIDATE,
        changePct: Double = 0.0,
    ) = ObservationSnapshot(
        code = code,
        name = "股$code",
        date = date,
        stage = stage,
        strategy = ObservationStrategy.PRE_BREAKOUT,
        score = 2,
        price = 10.0,
        changePct = changePct,
        weakDays = 0,
        observedDays = 1,
        stopPrice = 9.0,
        reason = "",
    )

    private fun candidate(
        code: String,
        stage: ObservationStage,
        today: String,
        reason: String = "",
    ) = ObservationCandidate(
        code = code,
        name = "股$code",
        addedDate = today,
        lastEvaluatedDate = today,
        stage = stage,
        score = 2,
        weakDays = 0,
        reason = reason,
    )

    @Test
    fun droppedFromYesterdayListsFailedBuysAndSparesUnjudgedOnes() {
        val today = "2026-11-30"
        val yesterday = "2026-11-27"
        val snapshots = listOf(
            snap("A", yesterday),
            snap("B", yesterday),
            snap("C", yesterday),
            snap("D", yesterday, stage = ObservationStage.NEAR_ENTRY),
        )
        val current = mapOf(
            "A" to candidate(
                "A",
                ObservationStage.NEAR_ENTRY,
                today,
                reason = "等待回踩企稳及连续复评确认",
            ), // 今日复评掉榜
            "B" to candidate("B", ObservationStage.BUY_CANDIDATE, today), // 仍成立
            "C" to candidate("C", ObservationStage.BUY_CANDIDATE, "2026-11-27"), // 今日未复评
        )
        val dropped = CandidateReconciliation.droppedFromYesterday(snapshots, current, today)
        assertEquals(listOf("A"), dropped.map { it.code })
        assertEquals("买点待确认", dropped.first().todayStageLabel)
        // 掉榜行带上状态机理由，直接回答"为什么掉"。
        assertEquals("等待回踩企稳及连续复评确认", dropped.first().reason)
    }

    @Test
    fun droppedFromYesterdayMarksGoneFromPool() {
        val dropped = CandidateReconciliation.droppedFromYesterday(
            snapshots = listOf(snap("X", "2026-11-27")),
            currentByCode = emptyMap(),
            today = "2026-11-30",
        )
        assertEquals(1, dropped.size)
        assertEquals("已不在观察池", dropped.first().todayStageLabel)
    }

    @Test
    fun nextDayStatsCountsAdjacentSessionReturns() {
        // 周五买点 → 周一表现：+1.5% / -2.0% 各一，命中率 50%、均值 -0.25%。
        val snapshots = listOf(
            snap("A", "2026-11-27"),
            snap("A", "2026-11-30", stage = ObservationStage.NEAR_ENTRY, changePct = 1.5),
            snap("B", "2026-11-27"),
            snap("B", "2026-11-30", stage = ObservationStage.NEAR_ENTRY, changePct = -2.0),
        )
        val stats = CandidateReconciliation.nextDayStats(snapshots, today = "2026-12-01")
        assertEquals(2, stats!!.samples)
        assertEquals(1, stats.upCount)
        assertEquals(50.0, stats.upRatePct, 0.001)
        assertEquals(-0.25, stats.avgChangePct, 0.001)
        assertEquals("2026-11-27", stats.sinceDate)
    }

    @Test
    fun nextDayStatsSkipsGapsAndIncompleteToday() {
        // 长假/断档（间隔 > 3 天）不冒充次日；以今日收尾的 pair 也不算。
        val snapshots = listOf(
            snap("A", "2026-11-20"),
            snap("A", "2026-11-27", changePct = 5.0),
            snap("B", "2026-11-30"),
        )
        assertNull(CandidateReconciliation.nextDayStats(snapshots, today = "2026-11-30"))
        // 非买点日不产生样本。
        val none = listOf(snap("C", "2026-11-27", stage = ObservationStage.OBSERVING))
        assertNull(CandidateReconciliation.nextDayStats(none, today = "2026-12-01"))
    }

    @Test
    fun nextDayStatsHonorsTwentyDateWindow() {
        val snapshots = mutableListOf<ObservationSnapshot>()
        // 25 个买点日，每个都配对次日 +1%：窗口只取最近 20 个买点日的样本。
        for (day in 1..25) {
            val date = "2026-10-${day.toString().padStart(2, '0')}"
            val next = "2026-10-${(day + 1).toString().padStart(2, '0')}"
            snapshots.add(snap("A", date))
            snapshots.add(snap("A", next, stage = ObservationStage.NEAR_ENTRY, changePct = 1.0))
        }
        val stats = CandidateReconciliation.nextDayStats(snapshots, today = "2026-11-30")!!
        assertTrue(stats.samples <= 20)
        assertTrue(stats.sinceDate > "2026-10-05")
    }
}
