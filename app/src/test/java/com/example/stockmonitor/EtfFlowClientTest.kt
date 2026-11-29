package com.example.stockmonitor

import com.example.stockmonitor.core.EtfFlowClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 腾讯 ETF 行情解析的字段口径测试。样本值取自 2026-11-27 真实行情
 * （510300 现价 4.162、总份额 57637387700、净值 4.1276、溢价 0.83%），
 * 用真实字段布局构造输入，防止字段索引漂移。
 */
class EtfFlowClientTest {

    /** 按腾讯 ~ 分隔的 88 字段布局构造一行报价，只填解析用得到的位置。 */
    private fun etfLine(
        market: String,
        name: String,
        code: String,
        price: String,
        prevClose: String,
        open: String,
        quoteTime: String,
        changePct: String,
        turnoverWan: String,
        totalShares: String,
        premiumPct: String,
        nav: String,
    ): String {
        val fields = Array(88) { "" }
        fields[0] = market
        fields[1] = name
        fields[2] = code
        fields[3] = price
        fields[4] = prevClose
        fields[5] = open
        fields[30] = quoteTime
        fields[32] = changePct
        fields[37] = turnoverWan
        fields[72] = totalShares
        fields[77] = premiumPct
        fields[78] = nav
        return "v_$market$code=\"${fields.joinToString("~")}\";"
    }

    private val sh300 = etfLine(
        market = "sh", name = "沪深300ETF华泰柏瑞", code = "510300",
        price = "4.162", prevClose = "3.959", open = "3.973",
        quoteTime = "20261127161500", changePct = "5.13", turnoverWan = "1236993",
        totalShares = "57637387700", premiumPct = "0.83", nav = "4.1276",
    )
    private val szCyb = etfLine(
        market = "sz", name = "创业板ETF易方达", code = "159915",
        price = "2.471", prevClose = "2.217", open = "2.215",
        quoteTime = "20261127161415", changePct = "11.46", turnoverWan = "2208727",
        totalShares = "56987454936", premiumPct = "0.35", nav = "2.4624",
    )

    @Test
    fun parsesRealFieldLayoutForBothEtfs() {
        val snapshots = EtfFlowClient.parse(sh300 + szCyb)
        assertEquals(2, snapshots.size)
        val s300 = snapshots.first { it.code == "510300" }
        assertEquals("沪深300ETF华泰柏瑞", s300.name)
        assertEquals(4.162, s300.price, 0.001)
        assertEquals(3.959, s300.prevClose, 0.001)
        assertEquals(5.13, s300.changePct, 0.001)
        // 成交额万 → 亿：1236993 万 ≈ 123.7 亿
        assertEquals(123.6993, s300.turnoverYi, 0.001)
        assertEquals(57637387700.0, s300.totalShares, 1.0)
        assertEquals(4.1276, s300.nav!!, 0.0001)
        assertEquals(0.83, s300.premiumPct!!, 0.001)
        assertEquals("2026-11-27", s300.quoteDate)
        val cyb = snapshots.first { it.code == "159915" }
        assertEquals(220.8727, cyb.turnoverYi, 0.001)
        assertEquals("2026-11-27", cyb.quoteDate)
    }

    @Test
    fun skipsNonEtfAndBrokenLines() {
        // 字段数不够（非 ETF 报价）与残缺行都不进结果
        val broken = "v_sh000001=\"1~上证指数~000001~3000.0~2990.0~\";"
        val snapshots = EtfFlowClient.parse(broken + sh300)
        assertEquals(1, snapshots.size)
        assertEquals("510300", snapshots.single().code)
        assertTrue(EtfFlowClient.parse("").isEmpty())
    }

    @Test
    fun premiumMatchesPriceOverNav() {
        val snapshot = EtfFlowClient.parse(sh300).single()
        val computed = (snapshot.price / snapshot.nav!! - 1) * 100
        assertEquals(snapshot.premiumPct!!, computed, 0.01)
    }
}
