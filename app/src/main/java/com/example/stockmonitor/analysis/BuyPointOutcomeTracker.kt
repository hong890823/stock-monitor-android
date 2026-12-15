package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.BuyPointClose
import com.example.stockmonitor.core.BuyPointOutcome
import com.example.stockmonitor.core.DayBar
import com.example.stockmonitor.core.ObservationCandidate
import com.example.stockmonitor.core.ObservationSnapshot
import com.example.stockmonitor.core.ObservationStage
import java.time.LocalDate

/**
 * 选股最高两档的买点结算（2026-12-15 用户口径）。
 *
 * 入档 = 收盘时状态为「买点已确认」或「买点待确认」。买入价取**入档当天收盘价**；
 * 同一档内连续停留只记一笔，离开该档后再次入档算新的一笔（升/降档也算进入新档）。
 *
 * 结算只用日线收盘，不猜盘中路径：T+n 是入档后第 n 个交易日的收盘涨跌，
 * 3 日极值取同一段日线的最高/最低价。数据缺失时保持未结算，等下一交易日补齐。
 */
object BuyPointOutcomeTracker {

    /** 本地最多保留的结算记录数；按入档日倒序，超出裁掉最旧的。 */
    private const val MAX_RECORDS = 2000

    /** 入档后超过这个自然日仍拿不到 3 天数据，按停牌/退市处理并结算已有部分。 */
    private const val SETTLE_TIMEOUT_DAYS = 10L

    data class EntryEvent(
        val code: String,
        val name: String,
        val tier: ObservationStage,
        val date: String,
    )

    /** 只认最高两档；其余状态返回 null。 */
    fun tierOf(stage: ObservationStage): ObservationStage? = when (stage) {
        ObservationStage.BUY_CANDIDATE, ObservationStage.NEAR_ENTRY -> stage
        else -> null
    }

    /**
     * 今日新入档事件。
     *
     * 只认今天复评过的候选（`lastEvaluatedDate == today`），用「今天开盘前的档位」和
     * 今天的收盘档位做收盘对收盘比较：盘中来回抖但收盘仍在同档，不算新入档。
     * 状态变更史优先（快照同日只留最后一条，多策略下可能失真）；旧缓存没有变更史时
     * 退回上一个快照日的档位；两者都没有的新票按首次入档处理。
     */
    fun todayEntryEvents(
        pool: List<ObservationCandidate>,
        snapshots: List<ObservationSnapshot>,
        today: String,
    ): List<EntryEvent> {
        val todayByCode = pool
            .filter { it.lastEvaluatedDate == today }
            .groupBy { it.code }
        if (todayByCode.isEmpty()) return emptyList()
        val previous = latestStageBefore(snapshots, today)
        return todayByCode.mapNotNull { (code, items) ->
            val bestRank = items.maxOf { it.stage.promotionRank }
            val best = items.filter { it.stage.promotionRank == bestRank }
            val tier = tierOf(best.first().stage) ?: return@mapNotNull null
            // 以「今天开盘前的档位」做收盘对收盘比较：盘中来回抖（买点→观察→买点）
            // 只要收盘仍在同档，就不算新入档。状态变更史优先于快照（快照同日只留最后一条）。
            val previousTier = if (best.any { it.statusChanges.isNotEmpty() }) {
                best.mapNotNull { previousTierOf(it, today) }.maxByOrNull { it.promotionRank }
            } else {
                previous[code]?.let(::tierOf)
            }
            if (previousTier == tier) return@mapNotNull null
            EntryEvent(
                code = code,
                name = best.first().name,
                tier = tier,
                date = today,
            )
        }.sortedWith(compareBy({ it.code }, { it.tier.promotionRank }))
    }

    /**
     * 候选在「今天开盘前」所处的档位。
     *
     * 有今天的第一次状态变更时，用它的 `previousStage`（即开盘时的状态）；今天没有变更，
     * 当前状态就是昨天的收盘状态。今天才入池的票返回 null（未知 = 按首次入档处理）。
     */
    private fun previousTierOf(candidate: ObservationCandidate, today: String): ObservationStage? {
        if (candidate.addedDate == today) return null
        val firstChangeToday = candidate.statusChanges.firstOrNull { it.date == today }
        if (firstChangeToday != null) {
            return firstChangeToday.previousStage?.let(::tierOf)
        }
        return tierOf(candidate.stage)
    }

    /**
     * 历史回填事件：从快照里找档位变化。
     *
     * 每只票最早一天的快照无法判断「之前是否已在档内」，跳过这一天，避免把中途样本
     * 伪装成入档首日。今天及以后不在回填范围内（今日事件另由 [todayEntryEvents] 判定）。
     */
    fun backfillEntryEvents(
        snapshots: List<ObservationSnapshot>,
        today: String,
    ): List<EntryEvent> = snapshots
        .filter { it.date < today }
        .groupBy { it.code }
        .flatMap { (code, rows) ->
            val bestByDate: Map<String, ObservationSnapshot> = rows
                .groupBy { it.date }
                .mapNotNull { (_, sameDate) -> sameDate.maxByOrNull { it.stage.promotionRank } }
                .associateBy { it.date }
            val dates = bestByDate.keys.sorted()
            buildList {
                for (index in 1 until dates.size) {
                    val previous = bestByDate.getValue(dates[index - 1])
                    val current = bestByDate.getValue(dates[index])
                    val tier = tierOf(current.stage) ?: continue
                    if (tierOf(previous.stage) == tier) continue
                    add(EntryEvent(code = code, name = current.name, tier = tier, date = current.date))
                }
            }
        }
        .sortedWith(compareBy({ it.date }, { it.code }, { it.tier.promotionRank }))

    /** 建一笔入档记录；入档日收盘缺失时返回 null，宁可不记也不拿错价。 */
    fun createOutcome(
        event: EntryEvent,
        entryClose: Double?,
        today: String,
    ): BuyPointOutcome? {
        if (entryClose == null || !entryClose.isFinite() || entryClose <= 0.0) return null
        return BuyPointOutcome(
            code = event.code,
            name = event.name,
            tier = event.tier,
            entryDate = event.date,
            entryPrice = entryClose,
            updatedDate = today,
        )
    }

    /**
     * 用日线补齐 T+1..T+3 收盘与区间极值。
     *
     * [todayClose] 是收盘后行情兜底：腾讯日线偶尔还没补上今天那根，此时用当日收盘价
     * 作为一根只含收盘的 K 线，宁可少一根极值也不让 T+n 永远缺一天。
     */
    fun settle(
        outcome: BuyPointOutcome,
        bars: List<DayBar>,
        today: String,
        todayClose: Double? = null,
    ): BuyPointOutcome {
        if (outcome.settled) return outcome
        val source = bars
            .filter { it.date > outcome.entryDate && it.close.isFinite() && it.close > 0.0 }
            .sortedBy { it.date }
            .toMutableList()
        if (source.none { it.date == today } &&
            today > outcome.entryDate &&
            todayClose != null && todayClose.isFinite() && todayClose > 0.0
        ) {
            source.add(
                DayBar(
                    date = today,
                    open = todayClose,
                    high = todayClose,
                    low = todayClose,
                    close = todayClose,
                    volume = 0.0,
                ),
            )
            source.sortBy { it.date }
        }
        // 日线接口临时失败时不能把已补齐的 T+n 清空；保持原记录等下一轮。
        if (source.isEmpty()) return outcome
        if (source.size < outcome.closes.size) return outcome.copy(updatedDate = today)
        val forward = source.take(BuyPointOutcome.MAX_FORWARD_DAYS)
        val closes = forward.map { BuyPointClose(date = it.date, close = it.close) }
        val high = forward.mapNotNull { it.high.takeIf { value -> value.isFinite() && value > 0.0 } }.maxOrNull()
        val low = forward.mapNotNull { it.low.takeIf { value -> value.isFinite() && value > 0.0 } }.minOrNull()
        val complete = closes.size >= BuyPointOutcome.MAX_FORWARD_DAYS
        val timedOut = !complete && isTimedOut(outcome.entryDate, today)
        return outcome.copy(
            closes = closes,
            highPrice = high ?: outcome.highPrice,
            lowPrice = low ?: outcome.lowPrice,
            settled = complete || timedOut,
            updatedDate = today,
        )
    }

    /**
     * 合并记录：同一 `档位|代码|入档日` 只留一条；优先保留数据更全、已结算的那条，
     * 避免结算协程与回填重叠时互相覆盖。按入档日倒序保留最近 [MAX_RECORDS] 条。
     */
    fun merge(
        existing: List<BuyPointOutcome>,
        incoming: List<BuyPointOutcome>,
    ): List<BuyPointOutcome> {
        val byKey = LinkedHashMap<String, BuyPointOutcome>()
        existing.forEach { byKey[it.key] = it }
        incoming.forEach { record ->
            val old = byKey[record.key]
            if (old == null || richer(record, old) >= 0) {
                byKey[record.key] = record
            }
        }
        return byKey.values
            .sortedWith(
                compareByDescending<BuyPointOutcome> { it.entryDate }
                    .thenByDescending { it.tier.promotionRank }
                    .thenBy { it.code },
            )
            .take(MAX_RECORDS)
    }

    /** 同一 key 的两条记录谁更完整：先看已结算，再看收盘条数，最后看更新时间。 */
    private fun richer(left: BuyPointOutcome, right: BuyPointOutcome): Int {
        if (left.settled != right.settled) return if (left.settled) 1 else -1
        if (left.closes.size != right.closes.size) return left.closes.size.compareTo(right.closes.size)
        return left.updatedDate.compareTo(right.updatedDate)
    }

    /** 每个代码在 [today] 之前最后一个快照日的最强状态。 */
    private fun latestStageBefore(
        snapshots: List<ObservationSnapshot>,
        today: String,
    ): Map<String, ObservationStage> = snapshots
        .filter { it.date < today }
        .groupBy { it.code }
        .mapValues { (_, rows) ->
            val latestDate = rows.maxOf { it.date }
            rows.filter { it.date == latestDate }.maxByOrNull { it.stage.promotionRank }!!.stage
        }

    private fun isTimedOut(entryDate: String, today: String): Boolean = runCatching {
        LocalDate.parse(today).toEpochDay() - LocalDate.parse(entryDate).toEpochDay() >= SETTLE_TIMEOUT_DAYS
    }.getOrDefault(false)
}