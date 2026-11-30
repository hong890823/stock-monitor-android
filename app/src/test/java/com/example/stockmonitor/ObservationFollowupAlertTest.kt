package com.example.stockmonitor

import com.example.stockmonitor.analysis.ObservationFollowupAlert
import com.example.stockmonitor.core.ObservationCandidate
import com.example.stockmonitor.core.ObservationStage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 买点跟踪卡的口径测试（2026-11-30 三轮收敛后）：只展示「今日仍成立的买点」，
 * 失效/布防不展示；关键话术与状态判定钉在这里。
 */
class ObservationFollowupAlertTest {

    private fun candidate(
        stage: ObservationStage = ObservationStage.BUY_CANDIDATE,
    ) = ObservationCandidate(
        code = "sh600000",
        name = "测试股",
        addedDate = "2026-11-30",
        lastEvaluatedDate = "2026-11-30",
        stage = stage,
        score = 2,
        weakDays = 0,
        lastPrice = 10.0,
        stopPrice = 8.0,
    )

    @Test
    fun stillBuyRequiresBuyStageEvaluatedToday() {
        assertTrue(
            ObservationFollowupAlert.isStillBuy(candidate(), "2026-11-30"),
        )
        assertFalse(
            ObservationFollowupAlert.isStillBuy(candidate(stage = ObservationStage.NEAR_ENTRY), "2026-11-30"),
        )
        assertFalse(
            ObservationFollowupAlert.isStillBuy(candidate(stage = ObservationStage.ELIMINATED), "2026-11-30"),
        )
        // 非当日复评的旧买点不算「仍成立」
        assertFalse(
            ObservationFollowupAlert.isStillBuy(candidate(), "2026-12-01"),
        )
    }

    @Test
    fun stillValidTextCarriesGuardPhrases() {
        val body = ObservationFollowupAlert.stillValidBody(candidate())
        assertTrue(body.contains("仍有效"))
        assertTrue(body.contains("止损"))
        assertTrue(body.contains("8.00"))
        assertTrue(ObservationFollowupAlert.stillValidTitle("测试股").contains("买点仍成立"))
    }
}
