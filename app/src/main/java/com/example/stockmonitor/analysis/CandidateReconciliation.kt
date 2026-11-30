package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.ObservationCandidate
import com.example.stockmonitor.core.ObservationSnapshot
import com.example.stockmonitor.core.ObservationStage
import com.example.stockmonitor.core.Quote
import java.time.LocalDate

/**
 * 可参与候选的隔日对账（2026-11-30）：「昨天还是可参与、今天就不是」不再无声消失。
 *
 * - [droppedFromYesterday]：最近一个快照日还是「买点已确认」、今天已掉出的名单（带今日涨跌）。
 * - [nextDayStats]：近 20 个有买点的交易日里，买点已确认票的**次日**表现——
 *   先量化「被埋概率」，数据难看再谈收紧门槛（阈值取舍先给数据对比）。
 *
 * 次日收益用下一复评日的当日涨跌近似（按收盘买入口径，含隔夜跳空）；只作统计参考，
 * 不是收益承诺。今日尚未复评的票不算掉榜（判定不了就不冤枉）。
 */
object CandidateReconciliation {

    data class DroppedCandidate(
        val code: String,
        val name: String,
        val todayStageLabel: String,
        val todayChangePct: Double?,
        /** 今日状态机给出的降级/待确认理由（如「等待回踩企稳及连续复评确认」），直接回答"为什么掉"。 */
        val reason: String? = null,
    )

    data class NextDayStats(
        val samples: Int,
        val upCount: Int,
        val avgChangePct: Double,
        val sinceDate: String,
        val untilDate: String,
    ) {
        val upRatePct: Double get() = if (samples > 0) upCount * 100.0 / samples else 0.0
    }

    /** 昨日（最近快照日）买点已确认、今天不再成立的名单。 */
    fun droppedFromYesterday(
        snapshots: List<ObservationSnapshot>,
        currentByCode: Map<String, ObservationCandidate>,
        today: String,
        quotes: Map<String, Quote> = emptyMap(),
    ): List<DroppedCandidate> {
        val yesterday = snapshots.map { it.date }.filter { it < today }.maxOrNull() ?: return emptyList()
        return snapshots
            .filter { it.date == yesterday && it.stage == ObservationStage.BUY_CANDIDATE }
            .groupBy { it.code }
            .mapNotNull { (code, rows) ->
                val current = currentByCode[code]
                when {
                    // 今日已复评仍在买点：没掉榜。
                    current != null && current.lastEvaluatedDate == today &&
                        current.stage == ObservationStage.BUY_CANDIDATE -> return@mapNotNull null
                    // 今日还没复评：判定不了，不算掉榜，别冤枉。
                    current != null && current.lastEvaluatedDate != today -> return@mapNotNull null
                }
                DroppedCandidate(
                    code = code,
                    name = rows.first().name,
                    todayStageLabel = current?.stage?.label ?: "已不在观察池",
                    todayChangePct = quotes[code]?.changePct?.takeIf { it.isFinite() },
                    reason = current?.reason?.takeIf { it.isNotBlank() },
                )
            }
            .sortedBy { it.code }
    }

    /** 买点已确认票的次日表现统计；没有可配对的样本时返回 null。 */
    fun nextDayStats(snapshots: List<ObservationSnapshot>, today: String): NextDayStats? {
        data class Sample(val buyDate: String, val nextChangePct: Double)
        val samples = mutableListOf<Sample>()
        snapshots.groupBy { it.code }.values.forEach { rows ->
            val byDate = rows.groupBy { it.date }
                .mapValues { (_, sameDate) ->
                    // 同日多策略：任一条目在买点即算买点日（与失效口径一致）。
                    sameDate.firstOrNull { it.stage == ObservationStage.BUY_CANDIDATE } ?: sameDate.first()
                }
                .toSortedMap()
            val ordered = byDate.values.toList()
            for (index in 0 until ordered.size - 1) {
                val buyDay = ordered[index]
                val nextDay = ordered[index + 1]
                if (buyDay.stage != ObservationStage.BUY_CANDIDATE) continue
                if (buyDay.date >= today || nextDay.date >= today) continue
                if (!nextDay.changePct.isFinite()) continue
                // 只认相邻复评日：周末（周五→周一）放行，长假/断档跳过，别拿多日波动冒充次日。
                val gap = runCatching {
                    LocalDate.parse(nextDay.date).toEpochDay() - LocalDate.parse(buyDay.date).toEpochDay()
                }.getOrNull() ?: continue
                if (gap !in 1..3) continue
                samples.add(Sample(buyDay.date, nextDay.changePct))
            }
        }
        if (samples.isEmpty()) return null
        val recentDates = samples.map { it.buyDate }.distinct().sorted().takeLast(20).toSet()
        val recent = samples.filter { it.buyDate in recentDates }
        return NextDayStats(
            samples = recent.size,
            upCount = recent.count { it.nextChangePct > 0 },
            avgChangePct = recent.map { it.nextChangePct }.average(),
            sinceDate = recentDates.min(),
            untilDate = recentDates.max(),
        )
    }
}
