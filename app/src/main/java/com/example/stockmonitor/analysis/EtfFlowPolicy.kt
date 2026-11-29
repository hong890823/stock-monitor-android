package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.EtfFlowJson
import com.example.stockmonitor.core.EtfSharePoint
import com.example.stockmonitor.core.EtfSnapshot
import java.util.Locale

/**
 * ETF 资金证据（只读证据层，不动评分，用户批准口径）：
 * 宽基 ETF 的成交额 / 溢价率 / 份额申赎方向，用来区分程序原本分不出的两类局面——
 * 「两市缩量但宽基 ETF 持续净申购」= 大资金托底，「两市放量但净赎回」= 反弹出货。
 *
 * 全部**定性描述**不设定量档位：阈值档位等积累噪声数据后再定（口径记忆：阈值取舍先给噪声对比）。
 * 份额变动方向带 [SHARE_DEADBAND_PCT] 死区，只防小数噪声误给方向词，不是交易阈值。
 */
object EtfFlowPolicy {

    /** 份额变动小于这个幅度（%）算持平，防止小数噪声给出方向词。 */
    const val SHARE_DEADBAND_PCT = 0.05

    /** 溢价率超过这个幅度（%）才加情绪词；报告用词边界，不是交易档位。 */
    const val PREMIUM_NOTE_PCT = 0.5

    /** 组合证据行；没有有效快照返回 null，调用方不加行。 */
    fun evidenceText(snapshots: List<EtfSnapshot>, shareChanges: Map<String, Double?>): String? {
        val parts = snapshots.mapNotNull { snapshot -> clause(snapshot, shareChanges[snapshot.code]) }
        return if (parts.isEmpty()) null else "ETF资金：${parts.joinToString("；")}"
    }

    private fun clause(snapshot: EtfSnapshot, shareChangePct: Double?): String? {
        if (!snapshot.price.isFinite() || snapshot.price <= 0) return null
        return buildString {
            append(shortName(snapshot))
            append(" 成交")
            append(fmt(snapshot.turnoverYi))
            append("亿（")
            append(signed(snapshot.changePct))
            append("%）")
            snapshot.premiumPct?.takeIf { it.isFinite() }?.let { premium ->
                append("、溢价")
                append(signed(premium))
                append("%")
                if (premium >= PREMIUM_NOTE_PCT) append("，追价情绪偏高")
                if (premium <= -PREMIUM_NOTE_PCT) append("，折价有抛压")
            }
            append("、份额")
            when {
                shareChangePct == null -> append("对比暂缺")
                shareChangePct >= SHARE_DEADBAND_PCT -> {
                    append("较上个交易日 ")
                    append(signed(shareChangePct))
                    append("%")
                    append(directionWords(shareChangePct, snapshot.changePct))
                }
                shareChangePct <= -SHARE_DEADBAND_PCT -> {
                    append("较上个交易日 ")
                    append(signed(shareChangePct))
                    append("%")
                    append(directionWords(shareChangePct, snapshot.changePct))
                }
                else -> append("基本持平")
            }
        }
    }

    /** 份额方向 × 价格方向的定性解读：进场 / 托底 / 出货嫌疑 / 离场。 */
    private fun directionWords(shareChangePct: Double, changePct: Double): String = when {
        shareChangePct > 0 && changePct >= 0 -> "（净申购伴上涨，增量资金进场）"
        shareChangePct > 0 -> "（净申购但价格弱，疑似承接托底）"
        changePct > 0 -> "（净赎回伴上涨，警惕反弹出货）"
        else -> "（净赎回伴下跌，资金离场）"
    }

    private fun shortName(snapshot: EtfSnapshot): String = when (snapshot.code) {
        "510300" -> "300ETF"
        "159915" -> "创业板ETF"
        else -> snapshot.name
    }

    private fun fmt(value: Double): String = String.format(Locale.CHINA, "%.1f", value)

    private fun signed(value: Double): String = String.format(Locale.CHINA, "%+.1f", value)
}

/**
 * ETF 份额日史的内存账本：每个交易日记录一次总份额（同日多次只更新最新值），
 * 由此算「较上个交易日」的申赎方向；[snapshot] 供 Store 落盘，重启不丢基线。
 */
class EtfFlowTracker {
    private val shareHistory = mutableMapOf<String, MutableList<EtfSharePoint>>()

    @Synchronized
    fun load(history: Map<String, List<EtfSharePoint>>) {
        shareHistory.clear()
        history.forEach { (code, points) ->
            if (points.isNotEmpty()) {
                shareHistory[code] = points.sortedBy { it.date }.takeLast(EtfFlowJson.MAX_DAYS).toMutableList()
            }
        }
    }

    @Synchronized
    fun snapshot(): Map<String, List<EtfSharePoint>> =
        shareHistory.mapValues { (_, points) -> points.toList() }

    /**
     * 记录当日份额并返回各码「较上一记录日」的变化%（首日或份额无效为 null）。
     * 同一交易日重复记录只更新当日点，不产生虚假的「上一日」。
     */
    @Synchronized
    fun record(snapshots: List<EtfSnapshot>): Map<String, Double?> {
        val changes = mutableMapOf<String, Double?>()
        for (snapshot in snapshots) {
            if (snapshot.code.isBlank() || snapshot.quoteDate.isBlank() ||
                !snapshot.totalShares.isFinite() || snapshot.totalShares <= 0
            ) {
                changes[snapshot.code] = null
                continue
            }
            val points = shareHistory.getOrPut(snapshot.code) { mutableListOf() }
            val sameDay = points.indexOfFirst { it.date == snapshot.quoteDate }
            val previous = points.lastOrNull { it.date < snapshot.quoteDate }?.share
            if (sameDay >= 0) {
                points[sameDay] = EtfSharePoint(snapshot.quoteDate, snapshot.totalShares)
            } else {
                points.add(EtfSharePoint(snapshot.quoteDate, snapshot.totalShares))
                points.sortBy { it.date }
                while (points.size > EtfFlowJson.MAX_DAYS) points.removeAt(0)
            }
            changes[snapshot.code] = previous
                ?.takeIf { it.isFinite() && it > 0 }
                ?.let { (snapshot.totalShares / it - 1.0) * 100.0 }
        }
        return changes
    }
}
