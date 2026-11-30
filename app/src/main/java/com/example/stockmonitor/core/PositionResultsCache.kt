package com.example.stockmonitor.core

import com.example.stockmonitor.analysis.PositionResult
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.util.Base64

/**
 * 持仓逐股分析结果（[PositionResult]）的落盘缓存（2026-11-30）。
 *
 * 完整 [PositionResult] 嵌套层级多、字段大，不值得手写逐字段 JSON 编解码；这里用 JDK 序列化
 * + Base64 存进 [Store.portfolioResults]，重启恢复到 [com.example.stockmonitor.monitor.Repo.portfolioResults]，
 * 让「今日要点」不再常驻待分析。本质是缓存不是事实来源——类结构变化导致反序列化失败时
 * 安静退回空列表，由「空则补跑」重新分析，不抛错不猜。
 */
object PositionResultsCache {

    fun encode(results: List<PositionResult>): String? = runCatching {
        val bytes = ByteArrayOutputStream().use { out ->
            ObjectOutputStream(out).use { it.writeObject(ArrayList(results)) }
            out.toByteArray()
        }
        Base64.getEncoder().encodeToString(bytes)
    }.getOrNull()

    fun decode(raw: String?): List<PositionResult> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val bytes = Base64.getDecoder().decode(raw)
            @Suppress("UNCHECKED_CAST")
            val decoded = ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() as? ArrayList<PositionResult> }
            decoded.orEmpty()
        }.getOrDefault(emptyList())
    }
}
