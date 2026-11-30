package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.ObservationCandidate
import com.example.stockmonitor.core.ObservationStage
import java.util.Locale

/**
 * 买点前后向补充（2026-11-30 三轮收敛后）：**全部不推送、失效与布防也不再展示**，
 * 选股 Tab「买点跟踪」卡只保留两块内容——
 * 「今日仍成立的买点」（[isStillBuy] / [stillValidTitle] / [stillValidBody]）与「候选对账」
 * （掉榜名单与次日命中率，见 [CandidateReconciliation]）。
 * 布防中的票在持续观察池待确认段可见，失效的隔日影响由「昨日掉榜」承接。
 *
 * 买点确认本身（🟢 可执行 / 🟡 结构确认）照常推送。本处均为提示类：
 * 不生成买卖指令，不参与资格评分与状态机判定。
 */
object ObservationFollowupAlert {

    /** 当日已提醒的买点当前仍成立（选股 Tab 状态行）。 */
    fun isStillBuy(candidate: ObservationCandidate, today: String): Boolean =
        candidate.stage == ObservationStage.BUY_CANDIDATE && candidate.lastEvaluatedDate == today

    fun stillValidTitle(name: String): String = "🟢 $name·买点仍成立"

    fun stillValidBody(candidate: ObservationCandidate): String = buildString {
        append(candidate.code)
        append("｜今日买点提醒仍有效｜现价 ")
        append(price(candidate.lastPrice))
        candidate.stopPrice?.let {
            append("｜止损参考 ")
            append(price(it))
        }
        append("。执行仍以止损与仓位纪律为准。")
    }

    private fun price(value: Double): String = String.format(Locale.CHINA, "%.2f", value)
}
