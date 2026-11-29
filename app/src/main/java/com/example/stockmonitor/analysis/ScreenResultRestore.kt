package com.example.stockmonitor.analysis

import com.example.stockmonitor.core.CachedScreen
import com.example.stockmonitor.core.ScreenResult
import com.example.stockmonitor.core.ScreenResultJson

/**
 * 落盘扫描结果的恢复口径（[CachedScreen] → [ScreenResult]）：
 * 监控服务启动恢复与选股页首屏兜底共用一份——过保质期的组不回填，
 * 几天前的命中断章取义，不如空着等新扫描。
 */
object ScreenResultRestore {

    /** 恢复结果；两组都过期时返回空结果（调用方决定是否当「无数据」处理）。 */
    fun result(cached: CachedScreen, keepIndicator: Boolean, keepPattern: Boolean): ScreenResult =
        when {
            keepIndicator && keepPattern -> cached.result.copy(
                trend = TrendScreenSelection.select(cached.result.trend),
                relaxed = RelaxedScreenSelection.select(cached.result.relaxed),
            )
            keepIndicator -> ScreenResult(
                cached.result.strict,
                RelaxedScreenSelection.select(cached.result.relaxed),
            )
            keepPattern -> ScreenResult(
                emptyList(),
                emptyList(),
                cached.result.fiveOneThree,
                cached.result.fiveOneThreeStats,
                TrendScreenSelection.select(cached.result.trend),
            )
            else -> ScreenResult(emptyList(), emptyList())
        }

    /** 从落盘原文恢复；两组都过期或无内容时返回 null（页面兜底据此退回「暂无数据」）。 */
    fun fromRaw(raw: String?, nowMs: Long = System.currentTimeMillis()): ScreenResult? {
        val cached = ScreenResultJson.decode(raw) ?: return null
        val restored = result(
            cached,
            keepIndicator = ScreenResultJson.isRetained(cached.indicatorAtMs, nowMs),
            keepPattern = ScreenResultJson.isRetained(cached.patternAtMs, nowMs),
        )
        return restored.takeIf {
            it.strict.isNotEmpty() || it.relaxed.isNotEmpty() || it.fiveOneThree.isNotEmpty() || it.trend.isNotEmpty()
        }
    }
}
