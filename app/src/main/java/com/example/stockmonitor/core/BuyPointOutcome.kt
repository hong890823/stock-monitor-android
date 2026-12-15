package com.example.stockmonitor.core

/**
 * 选股最高两档的买点结算记录（2026-12-15 用户口径）。
 *
 * - 入档日（首次进入「买点已确认」或「买点待确认」）的**收盘价**当买入点；
 * - 逐日记录买入后最长 3 个交易日（T+1/T+2/T+3）的收盘涨跌；
 * - 同时记录这 3 个交易日内的最高价/最低价，换算成最大浮盈/最大回撤；
 * - 同一档内连续停留只记一笔；离开该档后再次入档算新的一笔。
 *
 * 只用于统计选股买点的成功率，不是收益承诺，也不参与持仓/提醒逻辑。
 */
data class BuyPointOutcome(
    val code: String,
    val name: String,
    /** 只允许 [ObservationStage.BUY_CANDIDATE] / [ObservationStage.NEAR_ENTRY]。 */
    val tier: ObservationStage,
    val entryDate: String,
    /** 入档日收盘价（买入点）。 */
    val entryPrice: Double,
    /** 入档后按交易日顺序的收盘记录，最多 [MAX_FORWARD_DAYS] 条。 */
    val closes: List<BuyPointClose> = emptyList(),
    /** 入档后最长 3 个交易日内的最高价；还没有后续行情时为空。 */
    val highPrice: Double? = null,
    /** 入档后最长 3 个交易日内的最低价；还没有后续行情时为空。 */
    val lowPrice: Double? = null,
    /** 3 个交易日已走完，或确认已经拿不到更多数据。 */
    val settled: Boolean = false,
    val updatedDate: String = "",
) {
    val key: String get() = "${tier.name}|$code|$entryDate"

    /** 相对入档收盘价的涨跌幅（%）；入档价缺失时返回 null。 */
    fun returnPct(price: Double?): Double? {
        if (price == null || !price.isFinite() || price <= 0.0) return null
        if (!entryPrice.isFinite() || entryPrice <= 0.0) return null
        return (price / entryPrice - 1.0) * 100.0
    }

    val maxGainPct: Double? get() = returnPct(highPrice)
    val maxDrawdownPct: Double? get() = returnPct(lowPrice)

    companion object {
        /** 买入后跟踪的最长交易日数。 */
        const val MAX_FORWARD_DAYS = 3
    }
}

data class BuyPointClose(
    val date: String,
    val close: Double,
)