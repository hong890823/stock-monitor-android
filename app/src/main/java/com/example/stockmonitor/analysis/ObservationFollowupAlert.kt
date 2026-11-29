package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.ObservationCandidate
import com.example.stockmonitor.core.ObservationStage
import java.util.Locale

/**
 * 买点提醒的前后向补充（用户批准口径）：
 * - **布防/进度**：买点「形成中」提前可见——候选进入待确认、确认轮次推进时就提示
 *   （观察级，不等同买入确认）。提前量来自「告诉你正在发生什么」，确认节奏（15 分钟/轮）不动。
 * - **失效反向**：当日已发买点提醒的候选降级时明确说「买点失效」，堵住
 *   「盘中成立、尾盘翻脸没人吭声」——已发提醒不再代表可买。
 * - **尾盘定型**：14:30 复核已通知候选，仍成立给「定型」，不成立给「失效」。
 *
 * 全部为提示类：不生成买卖指令，不参与资格评分与状态机判定。
 */
object ObservationFollowupAlert {

    /** 降级防抖：失效提醒要求降级持续这么久，避免单轮量比抖动误报「失效」后又回不来。 */
    const val INVALIDATION_CONFIRM_MS = 90_000L

    /** 进入「买点待确认」（NEAR_ENTRY）即布防：状态机自己的语义就是「回踩条件初步满足」。 */
    fun shouldNotifyDefense(previous: ObservationCandidate, current: ObservationCandidate): Boolean =
        previous.stage != ObservationStage.NEAR_ENTRY &&
            previous.stage != ObservationStage.ELIMINATED &&
            current.stage == ObservationStage.NEAR_ENTRY &&
            current.stopPrice != null &&
            current.stopPrice.isFinite() && current.stopPrice > 0 &&
            current.score >= 1

    /** 确认轮次推进（还没到 BUY_CANDIDATE）：买点形成中 1/2 轮…… */
    fun shouldNotifyProgress(previous: ObservationCandidate, current: ObservationCandidate): Boolean =
        current.entryConfirmationRounds > previous.entryConfirmationRounds &&
            current.entryConfirmationRounds >= 1 &&
            current.stage != ObservationStage.BUY_CANDIDATE

    /** 当日已通知的买点降级（含淘汰）：失效反向提醒（调用方负责「已通知」与防抖判定）。 */
    fun shouldNotifyInvalidation(previous: ObservationCandidate, current: ObservationCandidate): Boolean =
        previous.stage == ObservationStage.BUY_CANDIDATE &&
            current.stage != ObservationStage.BUY_CANDIDATE

    fun defenseTitle(name: String): String = "🔭 $name·买点布防"

    fun defenseBody(candidate: ObservationCandidate): String = buildString {
        append(candidate.code)
        append("｜买点进入待确认（资格 ")
        append(candidate.score)
        append("/3）｜现价 ")
        append(price(candidate.lastPrice))
        append("｜止损参考 ")
        append(candidate.stopPrice?.let { price(it) } ?: "暂缺")
        append("。等待回踩企稳或突破确认；确认启动后每轮约 15 分钟，届时有「买点形成中」进度提示。")
        append("观察级提示，不等同买入确认，勿提前下单。")
    }

    fun progressTitle(name: String, rounds: Int, required: Int): String = "📡 $name·买点形成中 $rounds/$required 轮"

    fun progressBody(candidate: ObservationCandidate): String = buildString {
        append(candidate.code)
        append("｜确认第 ")
        append(candidate.entryConfirmationRounds)
        append("/")
        append(candidate.entryConfirmationRequiredRounds)
        append(" 轮（每轮间隔约 15 分钟）｜现价 ")
        append(price(candidate.lastPrice))
        candidate.entryTriggerPrice.takeIf { it.isFinite() && it > 0 }?.let {
            append("｜触发价 ")
            append(price(it))
        }
        candidate.stopPrice?.let {
            append("｜止损参考 ")
            append(price(it))
        }
        if (candidate.reason.isNotBlank()) {
            append("｜")
            append(candidate.reason)
        }
        append("。形成中不等于已确认，勿提前下单。")
    }

    fun invalidationTitle(name: String): String = "🔻 $name·买点失效"

    fun invalidationBody(candidate: ObservationCandidate): String = buildString {
        append(candidate.code)
        append("｜今日买点提醒后已降级为「")
        append(candidate.stage.label)
        append("」")
        if (candidate.reason.isNotBlank()) {
            append("：")
            append(candidate.reason)
        }
        append("。早前的买点提醒作废，勿按旧提醒追入；等重新形成买点再评估。")
    }

    fun tailFinalTitle(name: String): String = "⏰ $name·尾盘定型"

    fun tailFinalBody(candidate: ObservationCandidate): String = buildString {
        append(candidate.code)
        append("｜尾盘复核：买点仍成立｜现价 ")
        append(price(candidate.lastPrice))
        candidate.stopPrice?.let {
            append("｜止损参考 ")
            append(price(it))
        }
        append("。收盘后时效递减，明日执行注意隔夜风险与高开低走。")
    }

    private fun price(value: Double): String = String.format(Locale.CHINA, "%.2f", value)
}
