package com.example.stockmonitor

import com.example.stockmonitor.analysis.ObservationFollowupAlert
import com.example.stockmonitor.core.ObservationCandidate
import com.example.stockmonitor.core.ObservationStage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 买点前后向补充提醒的口径测试：布防/进度的触发转换、失效反向的降级判定、
 * 与「观察级提示，不等同买入确认」「早前提醒作废」等关键话术。
 */
class ObservationFollowupAlertTest {

    private fun candidate(
        stage: ObservationStage = ObservationStage.OBSERVING,
        score: Int = 1,
        stopPrice: Double? = 8.0,
        rounds: Int = 0,
        required: Int = 2,
        triggerPrice: Double = 0.0,
        reason: String = "测试原因",
    ) = ObservationCandidate(
        code = "sh600000",
        name = "测试股",
        addedDate = "2026-11-30",
        lastEvaluatedDate = "2026-11-30",
        stage = stage,
        score = score,
        weakDays = 0,
        lastPrice = 10.0,
        stopPrice = stopPrice,
        entryConfirmationRounds = rounds,
        entryConfirmationRequiredRounds = required,
        entryTriggerPrice = triggerPrice,
        reason = reason,
    )

    // ── 布防：OBSERVING → NEAR_ENTRY ──

    @Test
    fun defenseNotifiesOnNearEntryTransition() {
        assertTrue(
            ObservationFollowupAlert.shouldNotifyDefense(
                candidate(stage = ObservationStage.OBSERVING),
                candidate(stage = ObservationStage.NEAR_ENTRY),
            ),
        )
    }

    @Test
    fun defenseRequiresFreshTransitionAndActionableSetup() {
        // 已在待确认：不重复布防
        assertFalse(
            ObservationFollowupAlert.shouldNotifyDefense(
                candidate(stage = ObservationStage.NEAR_ENTRY),
                candidate(stage = ObservationStage.NEAR_ENTRY),
            ),
        )
        // 无止损参考或资格为 0：不算可布防的结构
        assertFalse(
            ObservationFollowupAlert.shouldNotifyDefense(
                candidate(stage = ObservationStage.OBSERVING),
                candidate(stage = ObservationStage.NEAR_ENTRY, stopPrice = null),
            ),
        )
        assertFalse(
            ObservationFollowupAlert.shouldNotifyDefense(
                candidate(stage = ObservationStage.OBSERVING),
                candidate(stage = ObservationStage.NEAR_ENTRY, score = 0),
            ),
        )
        // 淘汰后不布防（走重新入池语义）
        assertFalse(
            ObservationFollowupAlert.shouldNotifyDefense(
                candidate(stage = ObservationStage.ELIMINATED),
                candidate(stage = ObservationStage.NEAR_ENTRY),
            ),
        )
    }

    // ── 进度：确认轮次推进 ──

    @Test
    fun progressNotifiesOnRoundIncrementBeforeConfirmation() {
        assertTrue(
            ObservationFollowupAlert.shouldNotifyProgress(
                candidate(stage = ObservationStage.NEAR_ENTRY, rounds = 0),
                candidate(stage = ObservationStage.NEAR_ENTRY, rounds = 1),
            ),
        )
        assertTrue(
            ObservationFollowupAlert.shouldNotifyProgress(
                candidate(stage = ObservationStage.NEAR_ENTRY, rounds = 1),
                candidate(stage = ObservationStage.NEAR_ENTRY, rounds = 2),
            ),
        )
    }

    @Test
    fun progressSilentWhenNoAdvanceOrAlreadyConfirmed() {
        assertFalse(
            ObservationFollowupAlert.shouldNotifyProgress(
                candidate(stage = ObservationStage.NEAR_ENTRY, rounds = 1),
                candidate(stage = ObservationStage.NEAR_ENTRY, rounds = 1),
            ),
        )
        // 已确认阶段由买点提醒接管，不再推「形成中」
        assertFalse(
            ObservationFollowupAlert.shouldNotifyProgress(
                candidate(stage = ObservationStage.NEAR_ENTRY, rounds = 1),
                candidate(stage = ObservationStage.BUY_CANDIDATE, rounds = 2),
            ),
        )
    }

    // ── 失效反向：买点降级 ──

    @Test
    fun invalidationNotifiesOnBuyDemotion() {
        assertTrue(
            ObservationFollowupAlert.shouldNotifyInvalidation(
                candidate(stage = ObservationStage.BUY_CANDIDATE),
                candidate(stage = ObservationStage.NEAR_ENTRY),
            ),
        )
        assertTrue(
            ObservationFollowupAlert.shouldNotifyInvalidation(
                candidate(stage = ObservationStage.BUY_CANDIDATE),
                candidate(stage = ObservationStage.OBSERVING),
            ),
        )
        // 当日直接淘汰也算失效
        assertTrue(
            ObservationFollowupAlert.shouldNotifyInvalidation(
                candidate(stage = ObservationStage.BUY_CANDIDATE),
                candidate(stage = ObservationStage.ELIMINATED),
            ),
        )
    }

    @Test
    fun invalidationNotFiredWithoutBuyPointDeparture() {
        assertFalse(
            ObservationFollowupAlert.shouldNotifyInvalidation(
                candidate(stage = ObservationStage.BUY_CANDIDATE),
                candidate(stage = ObservationStage.BUY_CANDIDATE),
            ),
        )
        // 没被通知过的阶段间流转不算失效（由调用方的已通知判定兜底）
        assertFalse(
            ObservationFollowupAlert.shouldNotifyInvalidation(
                candidate(stage = ObservationStage.NEAR_ENTRY),
                candidate(stage = ObservationStage.OBSERVING),
            ),
        )
    }

    // ── 关键话术 ──

    @Test
    fun textsCarryTheGuardPhrases() {
        val near = candidate(stage = ObservationStage.NEAR_ENTRY)
        val defense = ObservationFollowupAlert.defenseBody(near)
        assertTrue(defense.contains("不等同买入确认"))
        assertTrue(defense.contains("8.00"))

        val forming = candidate(stage = ObservationStage.NEAR_ENTRY, rounds = 1, required = 2, triggerPrice = 9.5)
        val progress = ObservationFollowupAlert.progressBody(forming)
        assertTrue(progress.contains("1/2"))
        assertTrue(progress.contains("9.50"))
        assertTrue(progress.contains("形成中不等于已确认"))

        val dead = candidate(stage = ObservationStage.NEAR_ENTRY, reason = "放量滞涨")
        val invalidation = ObservationFollowupAlert.invalidationBody(dead)
        assertTrue(invalidation.contains("作废"))
        assertTrue(invalidation.contains("放量滞涨"))

        val tail = ObservationFollowupAlert.tailFinalBody(candidate(stage = ObservationStage.BUY_CANDIDATE))
        assertTrue(tail.contains("尾盘复核"))
        assertTrue(tail.contains("隔夜风险"))
    }
}
