package com.example.stockmonitor.ui

import android.content.Context
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import androidx.core.widget.NestedScrollView
import com.example.stockmonitor.R
import com.example.stockmonitor.analysis.FiveOneThreeHit
import com.example.stockmonitor.analysis.FiveOneThreeStage
import com.example.stockmonitor.analysis.FundFlowDisplayPolicy
import com.example.stockmonitor.analysis.FirstBoardReclaimValidationPolicy
import com.example.stockmonitor.analysis.SelectionCardPriority
import com.example.stockmonitor.analysis.VolumePrice
import com.example.stockmonitor.analysis.VolumePriceSignal
import com.example.stockmonitor.analysis.ObservationBuyAlert
import com.example.stockmonitor.analysis.ObservationEligibility
import com.example.stockmonitor.analysis.ObservationDisplayRankingPolicy
import com.example.stockmonitor.analysis.ObservationFollowupAlert
import com.example.stockmonitor.analysis.CandidateReconciliation
import com.example.stockmonitor.analysis.LimitUpFilterPolicy
import com.example.stockmonitor.analysis.StrongSectorRankingPolicy
import com.example.stockmonitor.analysis.TimeUtils
import com.example.stockmonitor.core.ScreenHit
import com.example.stockmonitor.core.Store
import com.example.stockmonitor.core.FirstBoardReclaimObservationBook
import com.example.stockmonitor.core.TrendScreenHit
import com.example.stockmonitor.core.LimitStock
import com.example.stockmonitor.core.ObservationAlertState
import com.example.stockmonitor.core.ObservationCandidate
import com.example.stockmonitor.core.ObservationStage
import com.example.stockmonitor.core.ObservationStrategy
import com.example.stockmonitor.monitor.MonitorService
import com.example.stockmonitor.monitor.Repo
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import java.util.Locale

/**
 * 选股页。布局跟着两套刷新逻辑走：
 * - 状态卡：两套扫描共享的运行时状态（当前扫描、进度、结果缓存时间）；
 * - 快扫卡：指标两档（严格/宽松），池子是成交量前 200，秒级，卡内自带刷新按钮；
 * - 深扫卡：趋势入场 + 513 形态，池子是全市场，几分钟，卡内自带深扫按钮。
 * 盘中不自动扫描；盘后自动全市场深扫一次，结果落盘、重启后仍在。
 */
class ScreenFragment : BaseFragment(R.layout.fragment_scroll) {
    private val strongRankingCache = mutableMapOf<String, StrongSectorRankingPolicy.Result>()
    private var strongRankingCachedAtMs = 0L

    /** 排名缓存有效期：板块强弱盘中演进，缓存只扛住重建风暴，不扛一整天。 */
    private val STRONG_RANKING_TTL_MS = 5 * 60_000L

    /** 整页重建的最小间隔：15 秒 tick 与扫描进度的突发通知合并成一拍。 */
    private val RENDER_MIN_INTERVAL_MS = 500L
    private var lastRenderAtMs = 0L

    /** 服务恢复落盘扫描结果前的解码缓存，避免每次渲染重复解 JSON。 */
    private var cachedScreenResult: com.example.stockmonitor.core.ScreenResult? = null
    private val store by lazy { Store(requireContext().applicationContext) }
    private var renderPending = false
    private var selectionScrolling = false
    /** 候选池搜索的查询词；页面重建后保留。 */
    private var searchQuery: String = ""
    private val selectionScrollIdleRunnable = Runnable {
        selectionScrolling = false
        renderIfStale()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val scrollView = (view as? android.view.ViewGroup)?.getChildAt(0) as? NestedScrollView
        scrollView?.setOnScrollChangeListener { _, _, _, _, _ ->
            selectionScrolling = true
            view.removeCallbacks(selectionScrollIdleRunnable)
            view.postDelayed(selectionScrollIdleRunnable, 160)
        }
    }

    override fun onDestroyView() {
        view?.removeCallbacks(selectionScrollIdleRunnable)
        selectionScrolling = false
        super.onDestroyView()
    }

    private fun screenCard(context: Context, key: String, title: String): UiKit.Card {
        val preferences = context.getSharedPreferences("screen_card_expansion", Context.MODE_PRIVATE)
        return UiKit.collapsibleCard(context, title, preferences.getBoolean(key, true)) { expanded ->
            preferences.edit().putBoolean(key, expanded).apply()
        }
    }

    /**
     * 卡内整宽小按钮（与持仓页「交易工具」按钮同款式）。
     * 此前裸 MaterialButton 默认样式宽窄不一、长文案换行挤压，观感错乱。
     */
    private fun cardActionButton(context: Context, text: String, onClick: () -> Unit): MaterialButton =
        MaterialButton(context).apply {
            this.text = text
            textSize = 13f
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = UiKit.dp(context, 6)
                bottomMargin = UiKit.dp(context, 2)
            }
            setOnClickListener { onClick() }
        }

    private data class SelectionRowData(
        val key: String,
        val name: String,
        val code: String,
        val price: String,
        val changePct: Double,
        val summary: CharSequence,
        /** 明细懒算：只在所在分页真正建行时构建——renderNow 会对全池建行数据，这是首屏空白主因之一。 */
        val detailsProvider: () -> List<UiKit.DetailRow>,
        /** null 表示这行不属于候选池，沿用通用选股列表的板块综合排序。 */
        val observationCandidate: ObservationCandidate? = null,
        /** 仅由真实 TechnicalTrendSnapshot 填入；缺失时不允许用资格分回退。 */
        val technicalScore: Int? = null,
        val weeklyTrendLabel: String = "数据不足",
        val monthlyTrendLabel: String = "数据不足",
    )

    private data class BoardMetric(
        val name: String,
        val change: Double,
        val volume: Double,
        val code: String? = null,
        val changeRankPct: Double? = null,
        val turnoverRankPct: Double? = null,
    )

    private data class SelectionRankingContext(
        val observationByCode: Map<String, com.example.stockmonitor.core.ObservationCandidate>,
        val limitByCode: Map<String, LimitStock>,
        val turnoverRankByCode: Map<String, Double>,
        val industryBoards: List<BoardMetric>,
        val conceptBoards: List<BoardMetric>,
    )

    private fun selectionRankingContext(
        observationPool: List<ObservationCandidate>,
    ): SelectionRankingContext = SelectionRankingContext(
        observationByCode = ObservationEligibility
            .deduplicateCandidates(observationPool)
            .associateBy { it.code },
        limitByCode = Repo.limits?.up.orEmpty().associateBy { it.code },
        turnoverRankByCode = rankPercentilesByCode(Repo.quotes.map { it.key to it.value.turnover }),
        industryBoards = withBoardRanks(
            Repo.sectors?.all.orEmpty().map {
                BoardMetric(name = it.name, change = it.change, volume = it.volume)
            },
        ),
        conceptBoards = withBoardRanks(
            Repo.conceptSummary?.sectors.orEmpty().map {
                BoardMetric(name = it.name, change = it.change, volume = it.volume, code = it.code)
            },
        ),
    )

    private fun strongSectorRanking(
        rankingContext: SelectionRankingContext,
        code: String,
        stockChangePct: Double,
    ): StrongSectorRankingPolicy.Result {
        strongRankingCache[code]?.let { return it }
        val observationCandidate = rankingContext.observationByCode[code]
        val boardNames = buildSet {
            Repo.sectorContexts[code]?.industry?.name?.let(::add)
            observationCandidate?.boards.orEmpty().forEach(::add)
            rankingContext.limitByCode[code]?.boards.orEmpty().forEach(::add)
        }
        val stockChange = stockChangePct.takeIf { it.isFinite() } ?: Repo.quotes[code]?.changePct
        val stockTurnoverRankPct = rankingContext.turnoverRankByCode[code]
        val limitStock = rankingContext.limitByCode[code]
        val limitStreak = limitStock?.limitStreak ?: observationCandidate?.limitStreak
        val sealQualityScore = limitStock?.sealQualityScore ?: observationCandidate?.sealQualityScore
        val sealQualityCoveragePct =
            limitStock?.sealQualityCoveragePct ?: observationCandidate?.sealQualityCoveragePct
        val industryBoards = rankingContext.industryBoards
        val conceptBoards = rankingContext.conceptBoards
        val best = boardNames.mapNotNull { boardName ->
            val industryItem = industryBoards.firstOrNull {
                StrongSectorRankingPolicy.boardNamesMatch(it.name, boardName)
            }
            val conceptItem = conceptBoards.firstOrNull {
                StrongSectorRankingPolicy.boardNamesMatch(it.name, boardName)
            }
            val item = industryItem ?: conceptItem ?: return@mapNotNull null
            val boardCode = Repo.sectorContexts[code]?.industry?.boardCode?.takeIf {
                StrongSectorRankingPolicy.boardNamesMatch(
                    Repo.sectorContexts[code]?.industry?.name.orEmpty(),
                    boardName,
                )
            } ?: conceptItem?.code
            val kind = if (industryItem != null) {
                com.example.stockmonitor.analysis.BoardKind.INDUSTRY
            } else {
                com.example.stockmonitor.analysis.BoardKind.CONCEPT
            }
            val currentPoint = com.example.stockmonitor.analysis.SectorStrengthPoint(
                kind = kind,
                date = Repo.quotes[code]?.quoteDate?.take(10)
                    ?: com.example.stockmonitor.analysis.TimeUtils.todayText(),
                name = item.name,
                code = boardCode,
                changePct = item.change,
                changeRankPct = item.changeRankPct,
                turnoverRankPct = item.turnoverRankPct,
                mainNetRatioPct = boardCode?.let { Repo.sectorFlows[it]?.mainNetRatio },
            )
            val mainline = com.example.stockmonitor.analysis.MainlineStrengthPolicy.assess(
                history = Repo.sectorStrengthHistory,
                current = currentPoint,
            )
            val result = StrongSectorRankingPolicy.score(
                sectorChangePct = item.change,
                sectorChangeRankPct = item.changeRankPct,
                sectorMainNetRatioPct = boardCode?.let { Repo.sectorFlows[it]?.mainNetRatio },
                sectorTurnoverRankPct = item.turnoverRankPct,
                stockTurnoverRankPct = stockTurnoverRankPct,
                stockChangePct = stockChange,
                limitStreak = limitStreak,
                sealQualityScore = sealQualityScore,
                sealQualityCoveragePct = sealQualityCoveragePct,
                mainline = mainline,
            )
            result.copy(boardName = boardName)
        }.maxByOrNull { it.total } ?: StrongSectorRankingPolicy.score(
            sectorChangePct = null,
            sectorChangeRankPct = null,
            sectorMainNetRatioPct = null,
            sectorTurnoverRankPct = null,
            stockTurnoverRankPct = stockTurnoverRankPct,
            stockChangePct = stockChange,
            limitStreak = limitStreak,
            sealQualityScore = sealQualityScore,
            sealQualityCoveragePct = sealQualityCoveragePct,
            mainline = com.example.stockmonitor.analysis.MainlineStrengthPolicy.assess(
                history = Repo.sectorStrengthHistory,
                current = com.example.stockmonitor.analysis.SectorStrengthPoint(
                    kind = com.example.stockmonitor.analysis.BoardKind.INDUSTRY,
                    date = Repo.quotes[code]?.quoteDate?.take(10)
                        ?: com.example.stockmonitor.analysis.TimeUtils.todayText(),
                    name = boardNames.firstOrNull().orEmpty(),
                    changePct = stockChange ?: Double.NaN,
                    changeRankPct = null,
                    turnoverRankPct = null,
                ),
            ),
        )
        return best.also { strongRankingCache[code] = it }
    }

    private fun withBoardRanks(items: List<BoardMetric>): List<BoardMetric> {
        val sortedChanges = sortedFiniteValues(items.map { it.change })
        val sortedTurnover = sortedFiniteValues(items.map { it.volume })
        return items.map {
            it.copy(
                changeRankPct = rankPercentile(sortedChanges, it.change),
                turnoverRankPct = rankPercentile(sortedTurnover, it.volume),
            )
        }
    }

    private fun rankPercentilesByCode(items: List<Pair<String, Double>>): Map<String, Double> {
        val sorted = sortedFiniteValues(items.map { it.second })
        return items.mapNotNull { (code, value) ->
            rankPercentile(sorted, value)?.let { code to it }
        }.toMap()
    }

    private fun sortedFiniteValues(values: List<Double>): List<Double> =
        values.filter { it.isFinite() }.sorted()

    private fun rankPercentile(sortedValues: List<Double>, current: Double): Double? {
        if (!current.isFinite() || sortedValues.size < 2) return null
        var low = 0
        var high = sortedValues.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (sortedValues[middle] <= current) low = middle + 1 else high = middle
        }
        return (sortedValues.size - low).toDouble() / (sortedValues.size - 1)
    }

    private fun UiKit.Card.addExpandableSelectionSection(
        context: Context,
        rankingContext: SelectionRankingContext,
        title: String,
        items: List<SelectionRowData>,
        pageKey: String,
        titleColor: Int? = null,
        emptyText: String = "暂无符合条件的股票。",
        /** 当日已提醒的股票；仅观察池分组生效，置顶到本组首行。 */
        alertedCodes: Set<String> = emptySet(),
    ) {
        val isObservationSection = items.isNotEmpty() && items.all { it.observationCandidate != null }
        val rankedItems = if (isObservationSection) {
            val rowsByCode = items.associateBy { requireNotNull(it.observationCandidate).code }
            ObservationDisplayRankingPolicy.rank(
                candidates = rowsByCode.keys.map { code ->
                    requireNotNull(rowsByCode.getValue(code).observationCandidate)
                },
                tierOf = ObservationEligibility::displayTier,
                boardTieBreakOf = { candidate ->
                    val row = rowsByCode.getValue(candidate.code)
                    strongSectorRanking(rankingContext, row.code, row.changePct)
                },
            ).map { candidate -> rowsByCode.getValue(candidate.code) }
        } else {
            StrongSectorRankingPolicy.rankByCombined(
                items,
                scoreOf = { strongSectorRanking(rankingContext, it.code, it.changePct) },
                technicalScoreOf = { it.technicalScore },
            ).map { it.item }
        }
        // 今日已提醒的候选置顶；sortedWith 是稳定排序，组内其余顺序保持不变。
        val orderedItems = if (isObservationSection && alertedCodes.isNotEmpty()) {
            rankedItems.sortedWith(compareByDescending { it.code in alertedCodes })
        } else {
            rankedItems
        }
        val heading = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(context, 5), 0, UiKit.dp(context, 2))
        }
        heading.addView(
            UiKit.body(context, title, 13f, titleColor).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
            },
        )
        val toggle = android.widget.TextView(context).apply {
            textSize = 12f
            setTextColor(UiKit.color(context, R.color.brand_primary))
            gravity = android.view.Gravity.END
            setPadding(UiKit.dp(context, 8), UiKit.dp(context, 4), 0, UiKit.dp(context, 4))
        }
        heading.addView(toggle)
        add(heading)
        if (items.isEmpty()) {
            toggle.visibility = android.view.View.GONE
            addText(emptyText, 12f)
            return
        }

        val pageSize = ObservationEligibility.PAGE_SIZE
        val lastPage = (orderedItems.size - 1) / pageSize
        val pages = context.getSharedPreferences("screen_list_pages", Context.MODE_PRIVATE)
        val pageContent = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        add(pageContent)
        var currentPage = pages.getInt(pageKey, 0).coerceIn(0, lastPage)
        var rowKeys = emptyList<String>()
        var rows = emptyList<UiKit.ExpandableQuoteRowView>()
        fun updateToggle() {
            toggle.text = when {
                QuoteRowExpansionState.allExpanded(rowKeys) && lastPage > 0 -> "本页收起 ▴"
                QuoteRowExpansionState.allExpanded(rowKeys) -> "全部收起 ▴"
                lastPage > 0 -> "本页展开 ▾"
                else -> "全部展开 ▾"
            }
        }
        fun showPage(targetPage: Int, scrollToFirstItem: Boolean = false) {
            currentPage = targetPage.coerceIn(0, lastPage)
            pages.edit().putInt(pageKey, currentPage).apply()
            pageContent.removeAllViews()
            val visibleItems = orderedItems.drop(currentPage * pageSize).take(pageSize)
            rowKeys = visibleItems.map { "selection:${it.key}" }
            val pageRows = mutableListOf<UiKit.ExpandableQuoteRowView>()
            visibleItems.forEach { item ->
                val ranking = strongSectorRanking(rankingContext, item.code, item.changePct)
                val observation = item.observationCandidate
                val markerParts = buildList {
                    val sustainedMainline = ranking.labels.any { it.startsWith("主线板块") }
                    if (sustainedMainline) {
                        add("🔥 持续主线：${ranking.boardName ?: "已识别"}")
                    } else if (ranking.mainlineDiverging) {
                        add("🟡 主线分歧：${ranking.boardName ?: "已识别"}（暂保留1个交易日）")
                    } else if (ranking.sectorScore > 0) {
                        add("⚡ 单日强势：${ranking.boardName ?: "已识别"}（未形成主线）")
                    }
                    if ("容量中军" in ranking.labels) add("容量中军")
                    if ("情绪核心" in ranking.labels) add("情绪核心")
                }
                val markerText = markerParts.joinToString("｜")
                val rankedSummary: SpannableStringBuilder
                val rankingDetails: List<UiKit.DetailRow>
                if (observation != null) {
                    val relativeStrength = observation.relativeStrengthPct?.takeIf { it.isFinite() }
                        ?.let { String.format(Locale.CHINA, "%+.1f%%", it) } ?: "数据暂缺"
                    val marketRisk = observation.marketRisk?.label ?: "数据暂缺"
                    val technicalSnapshot = item.technicalScore?.let { "技术 $it/100" } ?: "技术快照暂缺"
                    val priorityLine = "排序：${observation.structureQuality.label}｜资格${observation.score.coerceIn(0, 3)}/3｜相对强度 $relativeStrength｜市场风险 $marketRisk｜$technicalSnapshot"
                    rankedSummary = SpannableStringBuilder()
                        .append(priorityLine)
                        .append("\n")
                        .apply {
                            if (markerText.isNotBlank()) append("$markerText\n")
                        }
                        .append(item.summary)
                    rankingDetails = listOf(
                        UiKit.DetailRow(
                            "结构 / 相对强度",
                            "${observation.structureQuality.label}｜$relativeStrength",
                        ),
                        UiKit.DetailRow(
                            "市场 / 技术",
                            "$marketRisk｜$technicalSnapshot｜周K${item.weeklyTrendLabel}｜月K${item.monthlyTrendLabel}",
                        ),
                    )
                } else {
                    val breakdown = StrongSectorRankingPolicy.scoreBreakdown(item.technicalScore, ranking)
                    val overallScore = breakdown.total
                    rankedSummary = SpannableStringBuilder()
                        .append("综合质量分 $overallScore/100")
                        .append("\n")
                        .apply {
                            if (markerText.isNotBlank()) append("$markerText\n")
                        }
                        .append(item.summary)
                    rankingDetails = listOf(
                        UiKit.DetailRow("综合质量分", "$overallScore/100"),
                        UiKit.DetailRow(
                            "评分构成",
                            "技术 ${breakdown.technicalPoints}/35（原始${item.technicalScore ?: "暂缺"}/100）｜板块 ${breakdown.sectorPoints}/35｜" +
                                "核心角色 ${breakdown.rolePoints}/20｜数据可信度 ${breakdown.confidencePoints}/10",
                        ),
                        UiKit.DetailRow("技术趋势", "周K${item.weeklyTrendLabel}｜月K${item.monthlyTrendLabel}"),
                    )
                }
                val mainlineDetails = if (ranking.mainlineWindowDays > 0) {
                    val mainlineStatus = when {
                        ranking.mainlineDiverging -> "｜主线正常分歧，暂保留1个交易日"
                        ranking.labels.any { it.startsWith("主线板块") } -> "｜已形成持续主线"
                        else -> "｜未形成持续主线"
                    }
                    listOf(
                        UiKit.DetailRow("主线持续", "最近${ranking.mainlineWindowDays}个记录日强势${ranking.mainlineStrongDays}日$mainlineStatus"),
                    )
                } else {
                    emptyList()
                }
                val rankedDetails = if (markerParts.isEmpty()) {
                    item.detailsProvider() + rankingDetails + mainlineDetails
                } else {
                    item.detailsProvider() + rankingDetails + mainlineDetails + UiKit.DetailRow("板块标记", markerText)
                }
                val row = UiKit.expandableQuoteRow(
                    context = context,
                    stateKey = "selection:${item.key}",
                    name = item.name,
                    code = item.code,
                    price = item.price,
                    changePct = item.changePct,
                    summary = rankedSummary,
                    details = rankedDetails,
                    onExpansionChanged = { updateToggle() },
                )
                pageRows.add(row)
                pageContent.addView(row.view)
            }
            rows = pageRows
            updateToggle()
            if (lastPage > 0) {
                pageContent.addView(
                    android.widget.LinearLayout(context).apply {
                        orientation = android.widget.LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        fun pageButton(icon: Int, label: String, target: Int) =
                            android.widget.ImageButton(context).apply {
                                setImageResource(icon)
                                contentDescription = label
                                tooltipText = label
                                background = null
                                imageTintList = android.content.res.ColorStateList.valueOf(
                                    UiKit.color(context, R.color.text_secondary),
                                )
                                isEnabled = target in 0..lastPage
                                alpha = if (isEnabled) 1f else 0.3f
                                layoutParams = android.widget.LinearLayout.LayoutParams(
                                    UiKit.dp(context, 44),
                                    UiKit.dp(context, 44),
                                )
                                setOnClickListener {
                                    showPage(target, scrollToFirstItem = true)
                                }
                            }
                        addView(pageButton(android.R.drawable.ic_media_previous, "上一页", currentPage - 1))
                        addView(
                            UiKit.body(
                                context,
                                "${currentPage + 1}/${lastPage + 1} 页 · 共${items.size}只",
                                12f,
                            ).apply {
                                gravity = android.view.Gravity.CENTER
                                layoutParams = android.widget.LinearLayout.LayoutParams(
                                    0,
                                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                                    1f,
                                )
                            },
                        )
                        addView(pageButton(android.R.drawable.ic_media_next, "下一页", currentPage + 1))
                    },
                )
            }
            if (scrollToFirstItem) {
                pageContent.post {
                    pageContent.requestRectangleOnScreen(
                        android.graphics.Rect(
                            0,
                            0,
                            pageContent.width,
                            1,
                        ),
                        true,
                    )
                }
            }
        }
        toggle.setOnClickListener {
            val expanded = QuoteRowExpansionState.toggleAll(rowKeys)
            rows.forEach { it.setExpanded(expanded) }
            updateToggle()
        }
        showPage(currentPage)
    }

    private fun limitFilterSnapshot(
        rankingContext: SelectionRankingContext,
        code: String,
        name: String,
    ): LimitUpFilterPolicy.Stock {
        val limit = rankingContext.limitByCode[code]
        return LimitUpFilterPolicy.Stock(
            code = code,
            name = limit?.name ?: name,
            isLimitUp = limit != null,
        )
    }

    private fun filterLimitUpRows(
        rows: List<SelectionRowData>,
        option: LimitUpFilterPolicy.Option,
        rankingContext: SelectionRankingContext,
    ): List<SelectionRowData> = LimitUpFilterPolicy.filterBy(rows, option) {
        limitFilterSnapshot(rankingContext, it.code, it.name)
    }

    /** 候选池按证券本身的 10cm/20cm/30cm 涨跌停制度筛选，不要求当前涨停。 */
    private fun <T> filterObservationBandItems(
        items: List<T>,
        option: LimitUpFilterPolicy.Option,
        rankingContext: SelectionRankingContext,
        codeOf: (T) -> String,
        nameOf: (T) -> String,
    ): List<T> = LimitUpFilterPolicy.filterByMarketBand(items, option) {
        limitFilterSnapshot(rankingContext, codeOf(it), nameOf(it))
    }

    private fun currentLimitFilter(context: Context): LimitUpFilterPolicy.Option {
        val saved = context.getSharedPreferences("screen_limit_filter", Context.MODE_PRIVATE)
            .getString("value", LimitUpFilterPolicy.Option.ALL.name)
        return LimitUpFilterPolicy.Option.values().firstOrNull { it.name == saved }
            ?: LimitUpFilterPolicy.Option.ALL
    }

    private fun addLimitFilter(
        context: Context,
        selected: LimitUpFilterPolicy.Option,
    ) {
        val preferences = context.getSharedPreferences("screen_limit_filter", Context.MODE_PRIVATE)
        val group = MaterialButtonToggleGroup(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            isSingleSelection = true
            isSelectionRequired = true
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = UiKit.dp(context, 6)
            }
        }
        val buttonIds = mutableMapOf<LimitUpFilterPolicy.Option, Int>()
        LimitUpFilterPolicy.Option.values().zip(
            listOf("全部", "10cm", "20cm", "30cm"),
        ).forEach { (option, filterLabel) ->
            val button = MaterialButton(
                context,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                id = android.view.View.generateViewId()
                text = filterLabel
                contentDescription = option.label
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
            }
            buttonIds[option] = button.id
            group.addView(button)
        }
        group.check(buttonIds.getValue(selected))
        group.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val option = buttonIds.entries.firstOrNull { it.value == checkedId }?.key ?: return@addOnButtonCheckedListener
            if (option == selected) return@addOnButtonCheckedListener
            preferences.edit().putString("value", option.name).apply()
            context.getSharedPreferences("screen_list_pages", Context.MODE_PRIVATE).edit().clear().apply()
            render()
        }
        content?.addView(group)
    }

    private fun renderNow(): Unit = rebuild { container ->
        lastRenderAtMs = System.currentTimeMillis()
        // 排名缓存按时间窗失效（板块强弱盘中会变）；此前每帧清缓存全量重算，是重建成本大头之一。
        val nowMs = System.currentTimeMillis()
        if (nowMs - strongRankingCachedAtMs > STRONG_RANKING_TTL_MS) {
            strongRankingCache.clear()
            strongRankingCachedAtMs = nowMs
        }
        val context = requireContext()
        // 监控服务把落盘结果恢复进 Repo 前 screenResult 是空的：先用本地落盘兜底（解码缓存一次），
        // 免得首屏先出空扫描卡、服务恢复后再整页重建一次，内容闪两回。
        val result = Repo.screenResult.takeIf {
            it.strict.isNotEmpty() || it.relaxed.isNotEmpty() || it.fiveOneThree.isNotEmpty() || it.trend.isNotEmpty()
        } ?: cachedScreenResult
            ?: com.example.stockmonitor.analysis.ScreenResultRestore.fromRaw(store.lastScreenResult)
                ?.also { cachedScreenResult = it }
            ?: Repo.screenResult
        // 观察池落盘在本地：监控服务没跑时内存里的 Repo 是空的，页面上不能因此看不见已保存的池子。
        val observationPool = Repo.observationPool.ifEmpty { store.observationPool.toList() }
        // 当日已实际提醒过的股票：在持续观察池里标记并置顶，避免发过提醒却要翻好几页才能找到。
        val alertedCodes = store.alertedStockCodes(TimeUtils.todayText())
        val rankingContext = selectionRankingContext(observationPool)
        val limitFilter = currentLimitFilter(context)
        addLimitFilter(context, limitFilter)
        // 精简模式（2026-11-30 用户口径）：只展示买点确定性高的「买点跟踪」「持续观察池」两档，
        // 搜索/扫描状态/涨停晋级/快扫/深扫默认收起；说明卡里可随时恢复。
        val showAllCards = context.getSharedPreferences("screen_ui", Context.MODE_PRIVATE)
            .getBoolean("show_all_cards", false)
        // 卡片买点优先级（2026-11-26）：股票卡按卡内最好买点档位降序挂载、同档比只数；
        // 没有买点相关行的卡不展示。「扫描状态」固定顶部、「说明」固定底部不参与。
        val stockCards = mutableListOf<Pair<SelectionCardPriority.CardPriority, android.view.View>>()

        // ── 候选池搜索（2026-11-26）：按名称/代码在持续观察池、快扫/深扫命中和涨停晋级
        // 记录里查找，命中即给选股详情。查询词存 fragment 字段，页面重建后不丢。
        val searchResults = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        fun refreshSearchResults() {
            searchResults.removeAllViews()
            fun line(text: String, colorRes: Int? = null, size: Float = 12f) {
                searchResults.addView(
                    android.widget.TextView(context).apply {
                        this.text = text
                        textSize = size
                        setTextColor(UiKit.color(context, colorRes ?: R.color.text_primary))
                        setPadding(0, UiKit.dp(context, 2), 0, UiKit.dp(context, 2))
                    },
                )
            }
            val query = searchQuery.trim()
            if (query.isEmpty()) {
                line(
                    "输入股票名称或代码（如：科达制造 / 600499），在持续观察池、快扫/深扫命中和涨停晋级记录里查找。",
                    R.color.text_secondary,
                    11.5f,
                )
                return
            }
            val pool = Repo.observationPool.ifEmpty { store.observationPool.toList() }
            val scan = Repo.screenResult
            val reclaims = Repo.firstBoardReclaimObservations
            fun hitLists(code: String): List<String> = buildList {
                if (scan.strict.any { it.code == code }) add("快扫-严格")
                if (scan.relaxed.any { it.code == code }) add("快扫-宽松")
                if (scan.fiveOneThree.any { it.code == code }) add("513形态")
                if (scan.trend.any { it.code == code }) add("趋势精选")
            }
            fun matchesQuery(code: String, name: String): Boolean =
                code.contains(query, ignoreCase = true) || name.contains(query, ignoreCase = true)

            // 同代码多策略各存一条（观察池键 = 策略:代码）；搜索按代码合并，
            // 与观察池卡片同一去重口径（取最优代表，合并来源/评分/板块）。
            val poolDeduped = ObservationEligibility.deduplicateCandidates(pool)
            val poolMatches = poolDeduped.filter { matchesQuery(it.code, it.name) }.take(5)
            // 三个扫描列表元素类型不同，统一成 (code, name, price) 再匹配。
            val scanEntries: List<Triple<String, String, Double>> = buildList {
                scan.strict.forEach { add(Triple(it.code, it.name, it.price)) }
                scan.relaxed.forEach { add(Triple(it.code, it.name, it.price)) }
                scan.fiveOneThree.forEach { add(Triple(it.code, it.name, it.price)) }
                scan.trend.forEach { add(Triple(it.code, it.name, it.price)) }
            }
            val scanOnlyMatches = scanEntries
                .filter { matchesQuery(it.first, it.second) && pool.none { p -> p.code == it.first } }
                .distinctBy { it.first }
                .take(5)
            // 同票多天的晋级记录归成一组，不拆成多块。
            val reclaimOnly = reclaims
                .filter { matchesQuery(it.code, it.name) }
                .filter { r -> poolMatches.none { it.code == r.code } && scanOnlyMatches.none { it.first == r.code } }
                .groupBy { it.code }
                .values
                .map { group -> group.sortedByDescending { it.tradingDay } }
                .take(5)
            if (poolMatches.isEmpty() && scanOnlyMatches.isEmpty() && reclaimOnly.isEmpty()) {
                line("「$query」不在候选池，快扫/深扫命中和涨停晋级记录里也没有。", R.color.text_secondary)
                return
            }
            poolMatches.forEach { candidate ->
                line("【候选池】${candidate.name}（${candidate.code}）", R.color.brand_primary, 13f)
                val stageText = buildString {
                    append(candidate.stage.label)
                    candidate.highestStage?.takeIf { it != candidate.stage }?.let {
                        append("｜曾达 ${it.label}${candidate.highestStageDate?.let { d -> "（$d）" } ?: ""}")
                    }
                }
                line(
                    "${if (candidate.stage == com.example.stockmonitor.core.ObservationStage.ELIMINATED) "已淘汰" else "在池"}·$stageText" +
                        "｜策略 ${candidate.strategy.label}｜结构 ${candidate.structureQuality.label}",
                )
                line(
                    "评分 ${candidate.score}｜技术 ${candidate.technicalScore ?: "—"}" +
                        "｜周/月 ${candidate.weeklyTrendLabel ?: "—"}/${candidate.monthlyTrendLabel ?: "—"}" +
                        "｜相对强 ${candidate.relativeStrengthPct?.let { String.format(Locale.CHINA, "%+.1f%%", it) } ?: "—"}",
                )
                line(
                    "入池 ${candidate.addedDate}（${candidate.allSources.joinToString("、")}）" +
                        "｜观察 ${candidate.observedDays} 天" +
                        "｜止损参考 ${candidate.stopPrice?.let { String.format(Locale.CHINA, "%.2f", it) } ?: "—"}" +
                        "｜板块 ${candidate.boards.joinToString("、").ifBlank { "—" }}",
                )
                if (candidate.reason.isNotBlank()) {
                    line("状态原因：${candidate.reason}", R.color.text_secondary, 11.5f)
                }
                hitLists(candidate.code).takeIf { it.isNotEmpty() }?.let {
                    line("扫描命中：${it.joinToString("、")}", R.color.text_secondary, 11.5f)
                }
                reclaims.filter { it.code == candidate.code }.forEach { record ->
                    line(
                        "涨停晋级：${record.tradingDay} 触发（首板后第${record.tradingDaysAfterBoard ?: "?"}交易日）" +
                            "｜触发价 ${String.format(Locale.CHINA, "%.2f", record.price)}" +
                            "｜${record.fundFlowReason.ifBlank { record.fundFlowEvidence }.ifBlank { "资金数据暂缺" }}",
                        R.color.text_secondary,
                        11.5f,
                    )
                }
            }
            scanOnlyMatches.forEach { (code, name, price) ->
                line("【扫描命中】$name（$code）", R.color.brand_primary, 13f)
                line(
                    "不在候选池；命中：${hitLists(code).joinToString("、")}" +
                        "｜现价 ${String.format(Locale.CHINA, "%.2f", price)}",
                    R.color.text_secondary,
                    11.5f,
                )
            }
            reclaimOnly.forEach { records ->
                val head = records.first()
                line("【涨停晋级】${head.name}（${head.code}）", R.color.brand_primary, 13f)
                line("不在候选池；最近 ${records.size} 条晋级记录：", R.color.text_secondary, 11.5f)
                records.forEach { record ->
                    line(
                        "${record.tradingDay} 触发（首板后第${record.tradingDaysAfterBoard ?: "?"}交易日）" +
                            "｜触发价 ${String.format(Locale.CHINA, "%.2f", record.price)}",
                        R.color.text_secondary,
                        11.5f,
                    )
                }
            }
        }
        if (showAllCards) screenCard(context, "pool_search", "🔎 候选池搜索").apply {
            add(
                android.widget.EditText(context).apply {
                    hint = "输入股票名称或代码，如：科达制造 / 600499"
                    setText(searchQuery)
                    addTextChangedListener(
                        object : android.text.TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                            override fun afterTextChanged(s: android.text.Editable?) {
                                searchQuery = s?.toString().orEmpty()
                                refreshSearchResults()
                            }
                        },
                    )
                },
            )
            add(searchResults)
            container.addView(view)
        }
        refreshSearchResults()

        if (showAllCards) screenCard(context, "scan_status", "📡 扫描状态").apply {
            addKeyValue("当前状态", Repo.screenStatus)
            Repo.screenProgress?.let { addKeyValue("进度", it) }
            if (Repo.screenStale) {
                addText(
                    "提示：部分档位本次无命中，保留 ${Repo.screenStaleAt ?: "最近一次"} 的结果（超过 3 天自动清）。",
                    12f,
                    UiKit.color(context, R.color.warn),
                )
            }
            addText(
                "盘中不自动扫描，需要时在下面两组各自手动刷新。" +
                    "盘后 18:00–06:00 自动全市场深扫一次（成功即停，失败 90 分钟重试最多 8 次）。",
                11.5f,
            )
            container.addView(view)
        }

        // ── 买点跟踪（2026-11-30 两轮收敛后）：只展示「今日仍成立的买点」与「候选对账」。
        // 失效行与布防段不再展示（用户口径：太多看不过来）；失效的隔日影响由对账的
        // 「昨日掉榜」承接，布防中的票在持续观察池待确认段可见。
        val trackedPool = ObservationEligibility.deduplicateCandidates(
            observationPool + store.watchlistBuyCandidates,
        )
        val trackedToday = TimeUtils.todayText()
        val todayBuyItems = ObservationDisplayRankingPolicy.rank(
            candidates = trackedPool.filter { it.code in alertedCodes },
            tierOf = ObservationEligibility::displayTier,
        )
        val stillBuyItems = todayBuyItems.filter { ObservationFollowupAlert.isStillBuy(it, trackedToday) }
        val droppedYesterday = CandidateReconciliation.droppedFromYesterday(
            snapshots = Repo.observationSnapshots,
            currentByCode = trackedPool.associateBy { it.code },
            today = trackedToday,
            quotes = Repo.quotes,
        )
        val nextDayStats = CandidateReconciliation.nextDayStats(Repo.observationSnapshots, trackedToday)
        if (stillBuyItems.isNotEmpty() || droppedYesterday.isNotEmpty() || nextDayStats != null) {
            screenCard(context, "buy_defense", "🔭 买点跟踪").apply {
                if (stillBuyItems.isNotEmpty()) {
                    addText(
                        "🔔 今日买点仍成立（${stillBuyItems.size}只）｜不再单独推送，在此查看。",
                        11.5f,
                        UiKit.color(context, R.color.brand_primary),
                    )
                    stillBuyItems.forEach { candidate ->
                        addText(
                            ObservationFollowupAlert.stillValidTitle(candidate.name),
                            12.5f,
                            UiKit.color(context, R.color.risk_good),
                        )
                        addText(
                            ObservationFollowupAlert.stillValidBody(candidate),
                            11.5f,
                            UiKit.color(context, R.color.text_secondary),
                        )
                    }
                }
                // 近20日买点的次日表现先量化「被埋概率」，数据难看再谈收紧门槛。
                if (droppedYesterday.isNotEmpty()) {
                    addText(
                        "📋 昨日可参与、今日掉榜（${droppedYesterday.size}只）｜掉榜不等于必跌，" +
                            "但隔夜追入的风险就在这。",
                        11.5f,
                        UiKit.color(context, R.color.warn),
                    )
                    droppedYesterday.forEach { dropped ->
                        val change = dropped.todayChangePct?.let {
                            "｜今日 ${String.format(Locale.CHINA, "%+.1f%%", it)}"
                        }.orEmpty()
                        val reason = dropped.reason?.let {
                            "｜${if (it.length <= 24) it else it.take(23) + "…"}"
                        }.orEmpty()
                        addText(
                            "${dropped.name}：昨日可参与 → 今日${dropped.todayStageLabel}$change$reason",
                            11.5f,
                            UiKit.color(context, R.color.text_secondary),
                        )
                    }
                }
                if (nextDayStats != null) {
                    addText(
                        "📈 候选对账：${nextDayStats.sinceDate}~${nextDayStats.untilDate} 买点已确认 ${nextDayStats.samples} 个" +
                            "｜次日上涨 ${nextDayStats.upCount} 个（${String.format(Locale.CHINA, "%.0f%%", nextDayStats.upRatePct)}）" +
                            "｜次日平均 ${String.format(Locale.CHINA, "%+.1f%%", nextDayStats.avgChangePct)}",
                        11.5f,
                        UiKit.color(context, R.color.brand_primary),
                    )
                } else {
                    addText(
                        "📈 候选对账：已开始记录买点的次日表现，积累几个交易日后可看命中率。",
                        11.5f,
                        UiKit.color(context, R.color.text_secondary),
                    )
                }
                stockCards.add(
                    SelectionCardPriority.buyTrackingCardPriority(
                        confirmedCount = stillBuyItems.size,
                        trackingCount = droppedYesterday.size + if (nextDayStats != null) 1 else 0,
                    ) to view,
                )
            }
        }

        screenCard(context, "observation_pool", "👀 持续观察池").apply {
            val sections = ObservationEligibility.sections(observationPool, Repo.quotes)
            // 扫描结果按“当前涨停”筛选；持续观察池按股票所属涨跌停制度筛选。
            val active = filterObservationBandItems(
                items = sections.values.flatten(),
                option = limitFilter,
                rankingContext = rankingContext,
                codeOf = { it.code },
                nameOf = { it.name },
            )
            val preBreakout = active.filter { it.strategy == ObservationStrategy.PRE_BREAKOUT }
            val leaders = active.filter { it.strategy == ObservationStrategy.LEADER }
            val limitContinuations = active.filter { it.strategy == ObservationStrategy.LIMIT_UP_CONTINUATION }
            fun isLimitUpDeferred(item: com.example.stockmonitor.core.ObservationCandidate): Boolean =
                ObservationEligibility.isLimitUpDeferred(item, Repo.quotes[item.code])

            val prioritizedRaw = ObservationEligibility.prioritizedSections(
                candidates = observationPool,
                quotes = Repo.quotes,
            )
            val prioritized = prioritizedRaw.copy(
                buy = filterObservationBandItems(prioritizedRaw.buy, limitFilter, rankingContext, { it.code }, { it.name }),
                priorityReentry = filterObservationBandItems(prioritizedRaw.priorityReentry, limitFilter, rankingContext, { it.code }, { it.name }),
                near = filterObservationBandItems(prioritizedRaw.near, limitFilter, rankingContext, { it.code }, { it.name }),
                observing = filterObservationBandItems(prioritizedRaw.observing, limitFilter, rankingContext, { it.code }, { it.name }),
                temporarilyDeferred = filterObservationBandItems(prioritizedRaw.temporarilyDeferred, limitFilter, rankingContext, { it.code }, { it.name }),
                risk = filterObservationBandItems(prioritizedRaw.risk, limitFilter, rankingContext, { it.code }, { it.name }),
            )
            val buyItems = prioritized.buy
            val priorityReentryItems = prioritized.priorityReentry
            val nearItems = prioritized.near
            val observingItems = prioritized.observing
            val temporarilyDeferredItems = prioritized.temporarilyDeferred
            val riskItems = prioritized.risk
            val buyCandidates = buyItems.size
            val displayableCandidates = buyItems.size + priorityReentryItems.size + nearItems.size +
                observingItems.size + temporarilyDeferredItems.size + riskItems.size
            val highestBuy = active.count {
                (it.highestStage ?: it.stage) == ObservationStage.BUY_CANDIDATE
            }
            val highestNear = active.count {
                (it.highestStage ?: it.stage) == ObservationStage.NEAR_ENTRY
            }
            // ── 启动前潜力名单（2026-11-30 用户口径）：默认收起、点标题行展开，
            // 展开状态随偏好持久化（与卡片折叠同款），刷新重建不回弹。
            val launchPrefs = context.getSharedPreferences("screen_ui", Context.MODE_PRIVATE)
            var launchExpanded = launchPrefs.getBoolean("launch_list_expanded", false)
            if (preBreakout.isNotEmpty()) {
                val launchRows = android.widget.LinearLayout(context).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    visibility = if (launchExpanded) View.VISIBLE else View.GONE
                }
                val launchToggle = UiKit.body(
                    context,
                    if (launchExpanded) "收起 ▴" else "展开 ▾",
                    12f,
                    UiKit.color(context, R.color.brand_primary),
                )
                val launchHeader = android.widget.LinearLayout(context).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, UiKit.dp(context, 5), 0, UiKit.dp(context, 2))
                    addView(
                        UiKit.body(
                            context,
                            "🚀 启动前潜力（${preBreakout.size}只）",
                            13f,
                            UiKit.color(context, R.color.brand_primary),
                        ).apply {
                            layoutParams = android.widget.LinearLayout.LayoutParams(
                                0,
                                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                                1f,
                            )
                        },
                    )
                    addView(launchToggle)
                }
                launchHeader.setOnClickListener {
                    launchExpanded = !launchExpanded
                    launchPrefs.edit().putBoolean("launch_list_expanded", launchExpanded).apply()
                    launchRows.visibility = if (launchExpanded) View.VISIBLE else View.GONE
                    launchToggle.text = if (launchExpanded) "收起 ▴" else "展开 ▾"
                }
                add(launchHeader)
                launchRows.addView(
                    UiKit.body(
                        context,
                        "快扫/深扫命中进池的线索，按买点优劣排；逐股完整分析在下方状态分组。",
                        11.5f,
                        UiKit.color(context, R.color.text_secondary),
                    ),
                )
                ObservationDisplayRankingPolicy.rank(preBreakout, tierOf = ObservationEligibility::displayTier)
                    .forEach { candidate ->
                        val quote = Repo.quotes[candidate.code]
                        val priceText = quote?.price?.takeIf { it.isFinite() && it > 0 }
                            ?.let { String.format(Locale.CHINA, "%.2f", it) }
                            ?: String.format(Locale.CHINA, "%.2f", candidate.lastPrice)
                        val changeText = quote?.changePct?.takeIf { it.isFinite() }
                            ?.let { String.format(Locale.CHINA, "%+.1f%%", it) }
                            ?: "—"
                        launchRows.addView(
                            UiKit.body(
                                context,
                                "${candidate.name}｜$priceText｜$changeText｜${candidate.stage.label}",
                                11.5f,
                                UiKit.color(context, R.color.text_secondary),
                            ),
                        )
                    }
                add(launchRows)
            } else {
                addText(
                    "🚀 启动前潜力（0只）｜快扫/深扫命中的股票进这里，按买点优劣排。",
                    11.5f,
                    UiKit.color(context, R.color.text_secondary),
                )
            }
            addKeyValue(
                "状态总览",
                "可展示候选 ${displayableCandidates}只｜可参与 ${buyCandidates}只｜待确认 ${nearItems.size + priorityReentryItems.size}只（优先复参与 ${priorityReentryItems.size}只）｜观察中 ${observingItems.size}只｜暂缓 ${temporarilyDeferredItems.size}只｜风险 ${riskItems.size}只",
            )
            addText(
                "持续观察池按股票所属 10cm / 20cm / 30cm 涨跌停制度分类，不要求当前涨停；下方扫描结果仍按当前涨停筛选。",
                11.5f,
                UiKit.color(context, R.color.text_secondary),
            )
            addKeyValue("状态顺序", "由强到弱；待确认内先看优先复参与；暂缓参与高于风险观察")
            addKeyValue("候选排序", "状态档位优先，同档再看结构；板块只作同条件裁决")
            addText("1️⃣ ✅ 可参与候选（买点已确认）")
            addText("2️⃣ 🧭 待确认（尚不能直接参与）")
            addText("　⭐ 优先复参与：曾确认买点、结构仍有效，等待新的盘中确认")
            addText("　⏳ 其他待确认：回踩、量价或连续复评仍差最后确认")
            addText("3️⃣ 👀 观察中（继续跟踪结构演变）")
            addText("4️⃣ ⏸ 暂缓参与（封板或已明确标记暂缓）")
            addText("5️⃣ ⚠ 风险观察（只列有明确证据的个股风险）")
            val observationDetails = buildString {
                appendLine("历史最高")
                appendLine("买点已确认 ${highestBuy}只｜买点待确认 ${highestNear}只｜个股详情保留首次达到时间与状态变化")
                appendLine()
                appendLine("策略路线")
                appendLine("${active.size}只｜涨停持续观察 ${limitContinuations.size}只｜强势龙头 ${leaders.size}只｜启动前潜力 ${preBreakout.size}只")
                appendLine()
                appendLine("晋级规则")
                appendLine("启动前潜力：趋势启动确认可参与｜强势龙头：连续2轮复评｜涨停持续：封板只看、开板确认；普通2轮，三板以上仅在封板质量偏弱或明确风险时3轮｜从未确认者3日走弱/10日未确认淘汰；已确认且趋势未破则保留回踩复评")
                appendLine()
                appendLine("排序标记")
                appendLine("状态档位优先；同档按个股结构、相对强度、市场风险、真实技术快照和复评进度排序。板块仅作标签与同条件裁决。 ")
                appendLine()
                appendLine("验证数据")
                appendLine("${Repo.observationSnapshots.size}条快照｜纸上交易${Repo.paperTrades.size}笔（未平${Repo.paperTrades.count { it.isOpen }}笔）")
                appendLine()
                append(ScreenHelpCopy.observationDetailText())
            }
            add(
                android.widget.TextView(context).apply {
                    text = "补录当前结果到观察池 ›"
                    textSize = 12f
                    setTextColor(UiKit.color(context, R.color.text_secondary))
                    setPadding(0, UiKit.dp(context, 6), 0, UiKit.dp(context, 4))
                    setOnClickListener {
                        MonitorService.send(requireContext(), MonitorService.ACTION_OBSERVE_SCREEN)
                    }
                }
            )
            add(
                android.widget.TextView(context).apply {
                    text = "查看观察池详情 ›"
                    textSize = 12f
                    setTextColor(UiKit.color(context, R.color.brand_primary))
                    setPadding(0, UiKit.dp(context, 2), 0, UiKit.dp(context, 6))
                    setOnClickListener {
                        Dialogs.showDetails(
                            requireActivity() as androidx.appcompat.app.AppCompatActivity,
                            "观察池详情",
                            observationDetails,
                        )
                    }
                }
            )
            fun observationRow(item: com.example.stockmonitor.core.ObservationCandidate): SelectionRowData {
                val quote = Repo.quotes[item.code]
                val currentFlow = Repo.fundFlowHistory[item.code]?.lastOrNull()
                val flowHistory = Repo.fundFlowHistory[item.code].orEmpty().filter {
                    (it.tradingDate ?: "") >= item.addedDate
                }
                val limitUpDeferred = isLimitUpDeferred(item)
                val priorityReentry = ObservationEligibility.isPriorityReentry(item)
                val priorityReentryAwaitingFreshEvaluation =
                    ObservationEligibility.priorityReentryAwaitingFreshEvaluation(item, quote)
                val stockStrategies = observationPool
                    .filter { it.code == item.code }
                    .map { it.strategy }
                    .toSet()
                val stockSources = observationPool
                    .filter { it.code == item.code }
                    .flatMap { it.allSources }
                    .distinct()
                val riskSummary = ObservationEligibility.riskSummary(item, currentFlow, flowHistory)
                val sourceLabel = stockSources.joinToString("＋").ifBlank { item.allSources.joinToString("＋") }
                val routeLabel = ObservationStrategy.entries
                    .filter { it in stockStrategies }
                    .joinToString("＋") { it.label }
                val statusLabel = when {
                    item.limitUpShrinkAcceleration ->
                        "⚠ 缩量加速风险"
                    limitUpDeferred && item.continuousObservation ->
                        "⏸ 涨停封板持续观察"
                    limitUpDeferred -> "⏸ 封板后待重新确认"
                    priorityReentryAwaitingFreshEvaluation &&
                        (item.highestStage ?: item.stage) == ObservationStage.BUY_CANDIDATE ->
                        "⭐ 曾确认买点，待当日行情复评"
                    priorityReentryAwaitingFreshEvaluation -> "⭐ 优先复评，待当日行情刷新"
                    priorityReentry -> "⭐ 优先复参与"
                    riskSummary != null -> when (item.stage) {
                        ObservationStage.BUY_CANDIDATE -> "⚠ 买点已确认，存在风险"
                        ObservationStage.NEAR_ENTRY -> "⚠ 买点待确认，存在风险"
                        else -> "⚠ 风险观察"
                    }
                    else -> item.stage.label
                }
                val qualification = "资格${item.score.coerceIn(0, 3)}/3"
                val technical = item.technicalScore?.let { "技术$it/100" } ?: "技术快照暂缺"
                val postConfirmationWatch = item.postConfirmationWatchDays
                    .takeIf { it > 0 }?.let { "｜失效后复评${it}天" }.orEmpty()
                // 双时钟：淘汰用“观察第 N 日”，首板晋级观察用“首板后第 N 交易日”。两者都展示，
                // 避免复盘时把不同口径当成同一把尺子。
                val firstBoardClock = item.limitStreak
                    ?.takeIf { it == 1 }
                    ?.let {
                        com.example.stockmonitor.analysis.FirstBoardReclaimPolicy
                            .tradingDaysAfter(
                                com.example.stockmonitor.analysis.FirstBoardClockPolicy
                                    .effectiveBoardDate(item),
                                com.example.stockmonitor.analysis.TimeUtils.todayText(),
                                com.example.stockmonitor.monitor.Repo.marketTradingDates,
                            )
                    }
                    ?.let { "｜首板后第${it}交易日" }
                    .orEmpty()
                val alertedToday = item.code in alertedCodes
                val summaryLine =
                    (if (alertedToday) "🔔 今日已提醒｜" else "") +
                        "$statusLabel｜$routeLabel｜$qualification｜$technical｜已观察${item.observedDays}天" +
                        "$postConfirmationWatch$firstBoardClock"
                val flowWindow = com.example.stockmonitor.analysis.FundFlowWindowPolicy.assess(flowHistory)
                val flowSummary = FundFlowDisplayPolicy.candidateSummary(currentFlow, flowWindow)
                fun concise(text: String, maxLength: Int = 42): String {
                    val first = text.substringBefore("｜").substringBefore("；").trim()
                    return if (first.length <= maxLength) first else first.take(maxLength - 1) + "…"
                }
                val alertSummary = when (item.alertState) {
                    ObservationAlertState.BLOCKED ->
                        "｜买点通知未发送：${concise(item.alertDetail.ifBlank { "原因暂缺" }, 28)}"
                    ObservationAlertState.PENDING -> "｜买点通知待发送"
                    ObservationAlertState.SENT_CAUTION -> "｜已通知，执行条件待满足"
                    else -> ""
                }
                val focusPoint = riskSummary?.let { "风险：$it；处理：暂不参与，风险消失后再复评" }
                    ?: "下一步：${concise(ObservationEligibility.displayReason(item).ifBlank { "继续等待条件确认" }, 60)}$alertSummary"
                val tierBasis = riskSummary
                    ?: ObservationEligibility.displayReason(item).ifBlank { "当前没有明确风险，按状态与确认条件分档" }
                val summary = SpannableStringBuilder(summaryLine).apply {
                    val color = when {
                        item.limitUpShrinkAcceleration -> UiKit.color(context, R.color.warn)
                        limitUpDeferred -> UiKit.color(context, R.color.risk_watch)
                        riskSummary != null -> UiKit.color(context, R.color.risk_alert)
                        item.stage == ObservationStage.BUY_CANDIDATE ->
                            UiKit.color(context, R.color.risk_good)
                        else -> UiKit.color(context, R.color.text_secondary)
                    }
                    setSpan(
                        ForegroundColorSpan(color),
                        0,
                        length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    append("\n")
                    append(focusPoint)
                }
                val limitFlow = Repo.limits?.up
                    ?.find { it.code == item.code }
                    ?.let(com.example.stockmonitor.analysis.LimitReport::metricLine)
                val focusDetail = riskSummary?.let { "风险：$it\n处理：暂不参与，风险消失后再复评" }
                    ?: "下一步：${concise(ObservationEligibility.displayReason(item).ifBlank { "继续等待条件确认" }, 80)}"
                val stateChanges = item.statusChanges.takeLast(3).joinToString("\n") { change ->
                    val previous = change.previousStage?.label ?: "新入池"
                    "${change.date}：$previous → ${change.stage.label}"
                }.ifBlank { "暂无状态变化" }
                val alertRow = if (
                    (item.highestStage ?: item.stage) == ObservationStage.BUY_CANDIDATE ||
                    item.alertState != ObservationAlertState.UNKNOWN
                ) {
                    UiKit.DetailRow("买点通知", ObservationBuyAlert.deliveryText(item))
                } else {
                    null
                }
                return SelectionRowData(
                    key = "observation:${item.code}",
                    name = item.name,
                    code = item.code,
                    price = String.format(Locale.CHINA, "%.2f", quote?.price ?: item.lastPrice),
                    changePct = quote?.changePct ?: Double.NaN,
                    summary = summary,
                    technicalScore = item.technicalScore,
                    observationCandidate = item,
                    weeklyTrendLabel = item.weeklyTrendLabel ?: "数据不足",
                    monthlyTrendLabel = item.monthlyTrendLabel ?: "数据不足",
                    detailsProvider = {
                        listOf(
                        UiKit.DetailRow("状态", statusLabel),
                        if (alertedToday) {
                            UiKit.DetailRow("今日提醒", "今天已实际发送过提醒，已置顶到本组首行")
                        } else {
                            null
                        },
                        UiKit.DetailRow("来源池", sourceLabel.ifBlank { "来源暂缺" }),
                        UiKit.DetailRow("策略路线", routeLabel.ifBlank { item.strategy.label }),
                        UiKit.DetailRow("档位依据", concise(tierBasis, 100)),
                        UiKit.DetailRow("资格 / 技术", "$qualification（入场资格命中数）｜$technical（独立技术快照）"),
                        UiKit.DetailRow("入池日期", item.addedDate),
                        UiKit.DetailRow("关注要点", focusDetail),
                        UiKit.DetailRow(
                            "止损参考",
                            item.stopPrice?.let { String.format(Locale.CHINA, "%.2f", it) } ?: "暂缺",
                        ),
                        UiKit.DetailRow("资金流", flowSummary.ifBlank { "暂无" }),
                        limitFlow?.let { limitText: String ->
                            UiKit.DetailRow("涨停观察", limitText, dividerBefore = true)
                        },
                        alertRow,
                        UiKit.DetailRow("状态变化", stateChanges),
                    ).filterNotNull()
                    },
                )
            }
            fun addStatusGroup(
                title: String,
                description: String,
                items: List<com.example.stockmonitor.core.ObservationCandidate>,
                pageKey: String,
                titleColor: Int,
            ) {
                addDivider()
                val accentColor = UiKit.color(context, titleColor)
                val banner = android.widget.LinearLayout(context).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    setPadding(
                        UiKit.dp(context, 12),
                        UiKit.dp(context, 9),
                        UiKit.dp(context, 12),
                        UiKit.dp(context, 9),
                    )
                    val fillColor = android.graphics.Color.argb(
                        20,
                        android.graphics.Color.red(accentColor),
                        android.graphics.Color.green(accentColor),
                        android.graphics.Color.blue(accentColor),
                    )
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(fillColor)
                        setStroke(UiKit.dp(context, 1), accentColor)
                        cornerRadius = UiKit.dp(context, 10).toFloat()
                    }
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = UiKit.dp(context, 5) }
                }
                banner.addView(
                    UiKit.body(context, title, 14f, accentColor).apply {
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                    },
                )
                banner.addView(
                    UiKit.body(context, description, 11.5f, UiKit.color(context, R.color.text_secondary)).apply {
                        setPadding(0, UiKit.dp(context, 3), 0, 0)
                    },
                )
                add(banner)
                addExpandableSelectionSection(
                    context = context,
                    rankingContext = rankingContext,
                    title = "${title.substringBefore("（")}列表",
                    items = items.map(::observationRow),
                    pageKey = pageKey,
                    titleColor = accentColor,
                    alertedCodes = alertedCodes,
                )
            }
            lazyBody {
            addStatusGroup(
                title = "✅ 可参与候选（${buyItems.size}只）",
                description = "强度最高：已经确认买点；仍需核对仓位、止损和A股交易约束。",
                items = buyItems,
                pageKey = "observation:status:buy",
                titleColor = R.color.risk_good,
            )
            addStatusGroup(
                title = "⭐ 优先复参与（${priorityReentryItems.size}只）",
                description = "曾进入可参与候选、当前仍有明确结构且无暂停型重大风险；等待新的盘中确认。缺少当日行情时只作优先复评，不作为可执行参与依据。",
                items = priorityReentryItems,
                pageKey = "observation:status:priority-reentry",
                titleColor = R.color.brand_primary,
            )
            addStatusGroup(
                title = "⏳ 其他待确认（${nearItems.size}只）",
                description = "次高优先级：已有结构但仍差回踩、量价或连续复评确认；先看每只股票的“下一步”。",
                items = nearItems,
                pageKey = "observation:status:near",
                titleColor = R.color.risk_watch,
            )
            addStatusGroup(
                title = "👀 观察中（${observingItems.size}只）",
                description = "条件尚未齐备、但也未触发明确风险；继续按分钟复评，不会直接产生买入提醒。",
                items = observingItems,
                pageKey = "observation:status:observing",
                titleColor = R.color.text_secondary,
            )
            addStatusGroup(
                title = "⏸ 暂缓参与（${temporarilyDeferredItems.size}只）",
                description = "当前不具备执行条件，但未出现个股趋势或结构风险；例如封板、数据缺失或市场整体风险，等待条件恢复后重新复评。",
                items = temporarilyDeferredItems,
                pageKey = "observation:status:deferred",
                titleColor = R.color.risk_watch,
            )
            addStatusGroup(
                title = "⚠ 风险观察（${riskItems.size}只）",
                description = "只列有明确证据的个股风险，并在每只股票下方写明具体原因：趋势走弱、突破失效、缩量加速、高位派发、量价背离或资金流出（含今日/近3日主力净流出金额）。无明确证据的候选不会进入本组；市场整体风险导致的暂停在“暂缓参与”查看。",
                items = riskItems,
                pageKey = "observation:status:risk",
                titleColor = R.color.risk_alert,
            )
            }
            val priority = SelectionCardPriority.poolCardPriority(
                buyCount = buyItems.size,
                nearCount = nearItems.size,
                priorityReentryCount = priorityReentryItems.size,
                observingCount = observingItems.size,
            )
            if (priority.visible) stockCards.add(priority to view)
        }

        if (showAllCards) screenCard(context, "limit_promotion_observation", "🔥 涨停晋级观察").apply {
            // 盘中只记录、不推送；服务没跑时从本地落盘恢复，盘后和进程重启后仍能复核。
            val reclaimRecords = Repo.firstBoardReclaimObservations
                .ifEmpty { store.firstBoardReclaimObservations.toList() }
            val poolByCode = ObservationEligibility
                .deduplicateCandidates(observationPool)
                .associateBy { it.code }
            fun money(value: Double): String =
                if (value.isFinite() && value > 0.0) String.format(Locale.CHINA, "%.2f", value) else "暂缺"
            addText(
                "首板后 1–3 个交易日，盘中下探开盘价、低点稳定 5 分钟后收复开盘价，" +
                    "且 MA5 乖离 ≤10%、资金未在出货的股票会自动记入这里。",
                11.5f,
                UiKit.color(context, R.color.text_secondary),
            )
            addText(
                "只积累选股线索，不再单独推送盘中提醒；保留最近 " +
                    "${FirstBoardReclaimObservationBook.KEEP_DAYS} 天，盘后仍可据此选股复核。",
                11.5f,
                UiKit.color(context, R.color.brand_primary),
            )
            addText(
                "卡片只列当前有参与价值的（时效内、承接下探与守稳成立、资金未持续流出）；" +
                    "没价值参与买入的过滤掉只留计数，记录仍全量保留。",
                11.5f,
                UiKit.color(context, R.color.text_secondary),
            )
            // 展示层校验（2026-11-26）：只列当前有参与价值的，没价值参与买入的过滤掉；
            // 记录全量保留，过滤只影响展示并给原因计数（FirstBoardReclaimValidationPolicy）。
            val verdictByRecord = reclaimRecords.associateWith { record ->
                FirstBoardReclaimValidationPolicy.evaluate(
                    record = record,
                    currentPrice = Repo.quotes[record.code]?.price,
                    today = TimeUtils.todayText(),
                    tradingDates = Repo.marketTradingDates,
                    latestMainNetPct = Repo.fundFlowHistory[record.code].orEmpty().lastOrNull()?.mainNetPct,
                )
            }
            val visibleRecords = reclaimRecords.filter { verdictByRecord[it]?.participate == true }
            val filteredCounts = reclaimRecords
                .mapNotNull { verdictByRecord[it] }
                .filter { !it.participate }
                .groupingBy { it.category }
                .eachCount()
            val byDay = visibleRecords
                .groupBy { it.tradingDay }
                .toSortedMap(compareByDescending { it })
            if (reclaimRecords.isEmpty()) {
                addText("近期还没有满足首板承接转强的股票。", 12f)
            } else if (visibleRecords.isEmpty()) {
                addText("近期记录均未通过参与价值校验，仅作复核（原因见下方计数）。", 12f)
            } else {
                addKeyValue(
                    "记录",
                    "${byDay.size}个交易日 · ${visibleRecords.size}只可参与（最新 ${byDay.keys.first()}）",
                )
            }
            if (filteredCounts.isNotEmpty()) {
                val breakdown = FirstBoardReclaimValidationPolicy.Category.values()
                    .mapNotNull { category -> filteredCounts[category]?.let { "${category.label} $it" } }
                    .joinToString("｜")
                addText(
                    "已过滤 ${filteredCounts.values.sum()} 只：$breakdown；记录仍全量保留可复核。",
                    11.5f,
                    UiKit.color(context, R.color.text_secondary),
                )
            }
            lazyBody {
            byDay.forEach { (day, dayRecords) ->
                addDivider()
                addText("$day（${dayRecords.size}只）", 13f, UiKit.color(context, R.color.risk_watch))
                dayRecords.sortedByDescending { it.detectedAt }.forEach { record ->
                    val quote = Repo.quotes[record.code]
                    val currentPrice = quote?.price?.takeIf { it.isFinite() && it > 0.0 } ?: record.price
                    val clock = record.detectedAt.substringAfter(' ').ifBlank { record.detectedAt }
                    val dayCount = record.tradingDaysAfterBoard?.let { "首板后第${it}交易日" }
                        ?: "首板后交易日未知"
                    val dipText = if (record.open > 0.0 && record.low > 0.0) {
                        String.format(
                            Locale.CHINA,
                            "低点较开盘 %+.1f%%",
                            (record.low / record.open - 1.0) * 100.0,
                        )
                    } else {
                        "低点数据暂缺"
                    }
                    val biasText = record.biasFromMa5Pct
                        ?.takeIf { it.isFinite() }
                        ?.let { String.format(Locale.CHINA, "%+.1f%%", it) }
                        ?: "数据暂缺"
                    val fundText = listOf(record.fundFlowEvidence, record.fundFlowReason)
                        .filter { it.isNotBlank() }
                        .joinToString("；")
                        .ifBlank { "资金数据暂缺" }
                    val boardText = record.boards.joinToString("＋").ifBlank { "板块暂缺" }
                    val candidate = poolByCode[record.code]
                    val poolText = when {
                        candidate == null -> "已不在观察池，仅保留当日记录"
                        candidate.stage == ObservationStage.ELIMINATED ->
                            "已从观察池淘汰，仅保留当日记录"
                        else -> "仍在观察池：${candidate.stage.label}"
                    }
                    val summary = SpannableStringBuilder()
                        .append("🔥 首板承接转强｜$dayCount｜$clock 触发")
                        .append("\n")
                        .append("回收开盘价 ${money(record.open)}，日内低点 ${money(record.low)}（$dipText）")
                        .apply {
                            setSpan(
                                ForegroundColorSpan(UiKit.color(context, R.color.risk_watch)),
                                0,
                                length,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                        }
                    val details = listOfNotNull(
                        UiKit.DetailRow("触发", "${record.detectedAt}（$dayCount）"),
                        UiKit.DetailRow("首板日", record.firstBoardDate.ifBlank { "暂缺" }),
                        UiKit.DetailRow(
                            "盘口快照",
                            "开 ${money(record.open)}｜低 ${money(record.low)}｜触发价 ${money(record.price)}｜$dipText",
                        ),
                        UiKit.DetailRow("MA5乖离", biasText),
                        UiKit.DetailRow("资金承接", fundText),
                        UiKit.DetailRow("板块", boardText),
                        UiKit.DetailRow("观察池现状", poolText),
                        candidate?.stopPrice?.let {
                            UiKit.DetailRow("止损参考", String.format(Locale.CHINA, "%.2f", it))
                        },
                        UiKit.DetailRow(
                            "操作提示",
                            "观察量价承接与失效位，不等同买入确认，勿追涨停。",
                            dividerBefore = true,
                        ),
                    )
                    add(
                        UiKit.expandableQuoteRow(
                            context = context,
                            stateKey = "reclaim:${record.tradingDay}:${record.code}",
                            name = record.name.ifBlank { record.code },
                            code = record.code,
                            price = money(currentPrice),
                            changePct = quote?.changePct ?: Double.NaN,
                            summary = summary,
                            details = details,
                        ).view,
                    )
                }
            }
            }
            val priority = SelectionCardPriority.reclaimCardPriority(visibleRecords.size)
            if (priority.visible) stockCards.add(priority to view)
        }

        if (showAllCards) screenCard(context, "indicator_scan", "📊 指标两档 · 快扫").apply {
            addKeyValue("池子", "快扫成交量前200只；深扫覆盖全市场 / 最多420根前复权日线")
            addKeyValue("耗时", "秒级")
            addKeyValue("上次刷新", Repo.screenIndicatorAt ?: "尚未扫描")
            addText(ScreenHelpCopy.INDICATOR_SCAN_SUMMARY, 12f)
            addText(
                "入池去向：持续观察池 → 启动前潜力",
                11.5f,
                UiKit.color(context, R.color.brand_primary),
            )
            add(
                android.widget.TextView(context).apply {
                    text = "查看快扫策略口径 ›"
                    textSize = 12f
                    setTextColor(UiKit.color(context, R.color.brand_primary))
                    setPadding(0, UiKit.dp(context, 3), 0, UiKit.dp(context, 5))
                    setOnClickListener {
                        Dialogs.showDetails(
                            requireActivity() as androidx.appcompat.app.AppCompatActivity,
                            "指标快扫口径",
                            ScreenHelpCopy.indicatorScanDetailText(),
                        )
                    }
                }
            )
            add(
                MaterialButton(context).apply {
                    text = "重扫指标"
                    setOnClickListener {
                        MonitorService.send(requireContext(), MonitorService.ACTION_SCREEN)
                    }
                }
            )
            val strictRows = filterLimitUpRows(
                rows = result.strict.map { hit ->
                    SelectionRowData(
                        key = "indicator-strict:${hit.code}",
                        name = hit.name,
                        code = hit.code,
                        price = String.format(Locale.CHINA, "%.2f", hit.price),
                        changePct = hit.changePct,
                        summary = screenNote(
                            context,
                            hit,
                            String.format(
                                Locale.CHINA,
                                "%s｜RSI %.0f｜K %.0f > D %.0f｜DIF %.3f",
                                hit.code, hit.rsi, hit.k, hit.d, hit.dif,
                            ),
                        ),
                        detailsProvider = { screenDetails(hit) },
                        technicalScore = hit.technicalScore,
                        weeklyTrendLabel = hit.weeklyTrendLabel,
                        monthlyTrendLabel = hit.monthlyTrendLabel,
                    )
                },
                option = limitFilter,
                rankingContext = rankingContext,
            )
            addExpandableSelectionSection(
                context = context,
                rankingContext = rankingContext,
                title = "✅ 严格策略（${strictRows.size}只）",
                items = strictRows,
                pageKey = "indicator:strict",
                emptyText = "暂无符合严格条件的股票。",
            )
            addDivider()
            val relaxedRows = filterLimitUpRows(
                rows = result.relaxed.map { hit ->
                    val tags = mutableListOf<String>()
                    if (hit.macdDetail.isNotBlank()) tags.add("MACD:${hit.macdDetail}")
                    if (hit.rsiOk) tags.add("RSI")
                    if (hit.kdjOk) tags.add("KDJ低位K>D")
                    SelectionRowData(
                        key = "indicator-relaxed:${hit.code}",
                        name = hit.name,
                        code = hit.code,
                        price = String.format(Locale.CHINA, "%.2f", hit.price),
                        changePct = hit.changePct,
                        summary = screenNote(
                            context,
                            hit,
                            String.format(
                                Locale.CHINA,
                                "%s｜%d/3分｜%s",
                                hit.code, hit.relaxedScore, tags.joinToString(" | "),
                            ),
                        ),
                        detailsProvider = { screenDetails(hit) },
                        technicalScore = hit.technicalScore,
                        weeklyTrendLabel = hit.weeklyTrendLabel,
                        monthlyTrendLabel = hit.monthlyTrendLabel,
                    )
                },
                option = limitFilter,
                rankingContext = rankingContext,
            )
            addExpandableSelectionSection(
                context = context,
                rankingContext = rankingContext,
                title = "⚠️ 宽松预警（${relaxedRows.size}只）",
                items = relaxedRows,
                pageKey = "indicator:relaxed",
                emptyText = "暂无符合宽松预警的股票。",
            )
            val priority = SelectionCardPriority.scanCardPriority(strictRows.size + relaxedRows.size)
            if (priority.visible) stockCards.add(priority to view)
        }

        if (showAllCards) screenCard(context, "trend_scan", "🔭 513 与趋势 · 深扫").apply {
            addKeyValue("池子", "全部沪深A股 / 最多420根前复权日线")
            addKeyValue("耗时", "数分钟（数千根日K）")
            addKeyValue("上次刷新", Repo.screenPatternAt ?: "尚未扫描")
            addText(ScreenHelpCopy.DEEP_SCAN_SUMMARY, 12f)
            addText(
                "入池去向：持续观察池 → 启动前潜力",
                11.5f,
                UiKit.color(context, R.color.brand_primary),
            )
            add(
                android.widget.TextView(context).apply {
                    text = "查看深扫策略口径 ›"
                    textSize = 12f
                    setTextColor(UiKit.color(context, R.color.brand_primary))
                    setPadding(0, UiKit.dp(context, 3), 0, UiKit.dp(context, 5))
                    setOnClickListener {
                        Dialogs.showDetails(
                            requireActivity() as androidx.appcompat.app.AppCompatActivity,
                            "513与趋势深扫口径",
                            ScreenHelpCopy.deepScanDetailText(),
                        )
                    }
                }
            )
            add(
                MaterialButton(context).apply {
                    text = "深扫全市场"
                    setOnClickListener {
                        MonitorService.send(requireContext(), MonitorService.ACTION_SCREEN_FULL)
                    }
                }
            )
            addText(
                "样本 ${result.fiveOneThreeStats.totalStocks}只｜有效日线 ${result.fiveOneThreeStats.historyAvailable}只\n" +
                    "5连阳 历史${result.fiveOneThreeStats.historicalFiveBullish} / 当前${result.fiveOneThreeStats.recentFiveBullish}｜" +
                    "倍量确认 ${result.fiveOneThreeStats.waitingConfirmation}｜完整确认 ${result.fiveOneThreeStats.confirmed}",
                11.5f,
            )
            val deep513Rows = filterLimitUpRows(
                rows = result.fiveOneThree.map { hit ->
                    SelectionRowData(
                        key = "deep-513:${hit.code}",
                        name = hit.name,
                        code = hit.code,
                        price = String.format(Locale.CHINA, "%.2f", hit.price),
                        changePct = Double.NaN,
                        summary = fiveOneThreeNote(context, hit),
                        detailsProvider = { fiveOneThreeDetails(hit) },
                        technicalScore = hit.technicalScore,
                        weeklyTrendLabel = hit.weeklyTrendLabel,
                        monthlyTrendLabel = hit.monthlyTrendLabel,
                    )
                },
                option = limitFilter,
                rankingContext = rankingContext,
            )
            addExpandableSelectionSection(
                context = context,
                rankingContext = rankingContext,
                title = "🧭 513低位形态（${deep513Rows.size}只）",
                items = deep513Rows,
                pageKey = "deep:513",
                emptyText = "暂无符合 513 形态阶段的股票。",
            )
            addDivider()
            val trendRows = filterLimitUpRows(
                rows = result.trend.map { hit ->
                    SelectionRowData(
                        key = "deep-trend:${hit.code}",
                        name = trendIcon(hit),
                        code = hit.code,
                        price = String.format(Locale.CHINA, "%.2f", hit.price),
                        changePct = hit.changePct,
                        summary = trendNote(context, hit),
                        detailsProvider = { trendDetails(hit) },
                        technicalScore = hit.technicalScore,
                        weeklyTrendLabel = hit.weeklyTrendLabel,
                        monthlyTrendLabel = hit.monthlyTrendLabel,
                    )
                },
                option = limitFilter,
                rankingContext = rankingContext,
            )
            addExpandableSelectionSection(
                context = context,
                rankingContext = rankingContext,
                title = "📐 趋势精选（${trendRows.size}只）",
                items = trendRows,
                pageKey = "deep:trend",
                emptyText = "暂无通过趋势精选条件的股票。",
            )
            val priority = SelectionCardPriority.scanCardPriority(deep513Rows.size + trendRows.size)
            if (priority.visible) stockCards.add(priority to view)
        }

        // 股票卡片按买点优先级统一挂载（买点最好的在最上面；无买点的卡已跳过）。
        SelectionCardPriority.sortByBuyPoint(stockCards) { it.first }.forEach { (_, cardView) ->
            container.addView(cardView)
        }

        screenCard(context, "help", "ℹ️ 说明").apply {
            addText(ScreenHelpCopy.PRIMARY_SUMMARY, 11.5f)
            add(
                cardActionButton(context, "查看口径与标签说明") {
                    Dialogs.showDetails(
                        requireActivity() as androidx.appcompat.app.AppCompatActivity,
                        "口径与标签说明",
                        ScreenHelpCopy.detailText(),
                    )
                },
            )
            // 买点成功率（2026-12-15）：最高两档按入档日收盘买入、T+1~T+3 结算，
            // 数据每天收盘后落盘；这里只读本地记录，复盘时不再临时拉接口。
            add(
                cardActionButton(context, "买点成功率（最高两档）") {
                    Dialogs.showBuyPointPerformance(
                        requireActivity() as androidx.appcompat.app.AppCompatActivity,
                        Repo.buyPointOutcomes.ifEmpty { store.buyPointOutcomes },
                    )
                },
            )
            add(
                cardActionButton(
                    context,
                    if (showAllCards) {
                        "只留确定性卡片（隐藏低优先级卡）"
                    } else {
                        "显示全部卡片（快扫/深扫/晋级/搜索）"
                    },
                ) {
                    context.getSharedPreferences("screen_ui", Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean("show_all_cards", !showAllCards)
                        .apply()
                    render()
                },
            )
            container.addView(view)
        }
    }

    /**
     * 选股一行的副标题。命中时在指标后面补一段量价标签。
     *
     * 量比单独看是二义的，所以按「量比 × 当日涨跌 × 价格位置」给结论：
     * 位置不高时放量上涨记资金进场，位置高时记高位放量（防冲高回落）；
     * 缩量只作中性文字提示，不加褒贬色。
     */
    override fun render() {
        if (selectionScrolling) return markRenderDirty()
        if (renderPending) return
        val target = view
        if (target == null) {
            renderNow()
            return
        }
        // 首帧占位：内容为空时先铺骨架屏（仿卡片+行结构、轻脉冲），
        // 别让用户对着纯白屏等整页构建跑完。
        if (content?.childCount == 0) {
            content?.addView(UiKit.skeleton(target.context))
        }
        // 突发通知（15 秒 tick 多次、扫描每 20 只股一次）按最小间隔合并成一拍，
        // 免得整页重建一帧接一帧；滚动停顿 160ms 触发的重建也并进下一拍。
        renderPending = true
        val wait = RENDER_MIN_INTERVAL_MS - (System.currentTimeMillis() - lastRenderAtMs)
        if (wait > 0) {
            view?.postDelayed({
                renderPending = false
                if (isAdded) render()
            }, wait)
            return
        }
        view?.post {
            renderPending = false
            if (!selectionScrolling && isAdded && view?.isShown == true) renderNow() else markRenderDirty()
        }
    }

    private fun screenNote(context: Context, hit: ScreenHit, detail: String): CharSequence {
        val builder = SpannableStringBuilder(detail)
        val ratio = hit.volumeRatio ?: return builder
        val signal = VolumePrice.of(ratio, hit.changePct, hit.priceContext)
        if (signal == VolumePriceSignal.NEUTRAL) return builder
        val start = builder.length
        builder.append(
            String.format(
                Locale.CHINA, "｜%s %.2f倍",
                VolumePrice.tag(signal), ratio,
            )
        )
        builder.setSpan(
            ForegroundColorSpan(UiKit.signalColor(context, signal)),
            start,
            builder.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return builder
    }

    private fun screenDetails(hit: ScreenHit): List<UiKit.DetailRow> = listOf(
        UiKit.DetailRow("股票代码", hit.code),
        UiKit.DetailRow("观察池去向", "启动前潜力"),
        UiKit.DetailRow("支持证据", "MACD ${hit.macdDetail.ifBlank { "—" }}｜RSI ${String.format(Locale.CHINA, "%.1f", hit.rsi)}｜KDJ K%.1f/D%.1f",),
        UiKit.DetailRow("失效条件", "RSI重新走高、DIF/DEA转弱或有效跌破M20后取消观察"),
        UiKit.DetailRow("RSI", String.format(Locale.CHINA, "%.1f", hit.rsi)),
        UiKit.DetailRow("KDJ", String.format(Locale.CHINA, "K %.1f / D %.1f", hit.k, hit.d)),
        UiKit.DetailRow("DIF", String.format(Locale.CHINA, "%.3f", hit.dif)),
        UiKit.DetailRow("MACD", hit.macdDetail.ifBlank { "—" }),
        UiKit.DetailRow("条件评分", "${hit.relaxedScore}/3"),
        UiKit.DetailRow("技术质量分", "${hit.technicalScore}/100"),
        UiKit.DetailRow("周/月趋势", "周K${hit.weeklyTrendLabel}｜月K${hit.monthlyTrendLabel}"),
        UiKit.DetailRow("量比", hit.volumeRatio?.let { String.format(Locale.CHINA, "%.2f倍", it) } ?: "—"),
        UiKit.DetailRow(
            "量价信号",
            hit.volumeRatio?.let {
                VolumePrice.tag(VolumePrice.of(it, hit.changePct, hit.priceContext)).ifBlank { "中性" }
            } ?: "—",
        ),
        UiKit.DetailRow("价格位置", hit.priceContext?.location?.label ?: "—"),
        UiKit.DetailRow(
            "低点反弹",
            hit.priceContext?.let { String.format(Locale.CHINA, "%.1f%%", it.reboundFromLow * 100) } ?: "—",
        ),
        UiKit.DetailRow("趋势资格", if (hit.relaxedTrendEligible) "符合" else "不符合"),
    )

    private fun fiveOneThreeNote(context: Context, hit: FiveOneThreeHit): CharSequence {
        val stage = when (hit.stage) {
            FiveOneThreeStage.OBSERVING -> "513观察中：5连阳形成，等待倍量阳线"
            FiveOneThreeStage.WAITING_CONFIRMATION -> "513等待确认：倍量阳出现，等待3天缩量"
            FiveOneThreeStage.CONFIRMED -> "513形态确认：5连阳 → 倍量阳 → 3天缩量"
        }
        val builder = SpannableStringBuilder(stage)
        val stageColor = when (hit.stage) {
            FiveOneThreeStage.OBSERVING -> UiKit.color(context, R.color.brand_primary)
            FiveOneThreeStage.WAITING_CONFIRMATION -> UiKit.color(context, R.color.risk_watch)
            FiveOneThreeStage.CONFIRMED -> UiKit.color(context, R.color.risk_good)
        }
        builder.setSpan(
            ForegroundColorSpan(stageColor),
            0,
            builder.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        builder.append("\n${hit.detail}｜近60日涨幅 ${hit.gain60Pct.formatPct()}")
        return builder
    }

    private fun fiveOneThreeDetails(hit: FiveOneThreeHit): List<UiKit.DetailRow> {
        val stage = when (hit.stage) {
            FiveOneThreeStage.OBSERVING -> "观察中"
            FiveOneThreeStage.WAITING_CONFIRMATION -> "等待确认"
            FiveOneThreeStage.CONFIRMED -> "形态确认"
        }
        return listOf(
            UiKit.DetailRow("股票代码", hit.code),
            UiKit.DetailRow("观察池去向", "启动前潜力"),
            UiKit.DetailRow("阶段", stage),
            UiKit.DetailRow("支持证据", "5连阳后倍量阳，并以3日缩量完成确认"),
            UiKit.DetailRow("失效条件", "跌破倍量阳开盘价或确认期出现放量破位"),
            UiKit.DetailRow("进度", hit.progress),
            UiKit.DetailRow("形态明细", hit.detail),
            UiKit.DetailRow("近60日涨幅", hit.gain60Pct.formatPct()),
            UiKit.DetailRow(
                "60日区间位置",
                hit.rangePositionPct.takeIf { it.isFinite() }
                    ?.let { String.format(Locale.CHINA, "%.1f%%", it) }
                    ?: "—",
            ),
            UiKit.DetailRow("技术质量分", "${hit.technicalScore}/100"),
            UiKit.DetailRow("周/月趋势", "周K${hit.weeklyTrendLabel}｜月K${hit.monthlyTrendLabel}"),
        )
    }

    private fun trendIcon(hit: TrendScreenHit): String =
        if (hit.entrySetup.canBuy) "🟢 ${hit.name}" else "🟡 ${hit.name}"

    private fun trendNote(context: Context, hit: TrendScreenHit): CharSequence {
        val text = buildString {
            append(hit.entrySetup.conciseText())
            hit.volumeRatio?.let { append(String.format(Locale.CHINA, "｜量比 %.2f", it)) }
            hit.entrySetup.stopPrice?.let { append(String.format(Locale.CHINA, "｜止损 %.2f", it)) }
        }
        val builder = SpannableStringBuilder(text)
        val color = if (hit.entrySetup.canBuy) {
            UiKit.color(context, R.color.risk_good)
        } else {
            UiKit.color(context, R.color.risk_watch)
        }
        builder.setSpan(ForegroundColorSpan(color), 0, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return builder
    }

    private fun trendDetails(hit: TrendScreenHit): List<UiKit.DetailRow> = listOf(
        UiKit.DetailRow("股票代码", hit.code),
        UiKit.DetailRow("观察池去向", "启动前潜力"),
        UiKit.DetailRow("入场结构", hit.entrySetup.label),
        UiKit.DetailRow("确认状态", if (hit.entrySetup.confirmed) "已确认" else "待确认"),
        UiKit.DetailRow("交易属性", if (hit.entrySetup.canBuy) "可执行" else "仅作观察"),
        UiKit.DetailRow("结构原因", hit.entrySetup.reason),
        UiKit.DetailRow("支持证据", "量比${hit.volumeRatio?.let { String.format(Locale.CHINA, "%.2f", it) } ?: "—"}｜M20斜率${hit.entrySetup.ma20SlopePct?.let { String.format(Locale.CHINA, "%+.2f%%", it) } ?: "—"}"),
        UiKit.DetailRow("失效条件", hit.entrySetup.stopPrice?.let { String.format(Locale.CHINA, "跌破%.2f视为结构失效", it) } ?: "跌破M20或趋势转弱"),
        UiKit.DetailRow("止损价", hit.entrySetup.stopPrice?.let { String.format(Locale.CHINA, "%.2f", it) } ?: "—"),
        UiKit.DetailRow("量比", hit.volumeRatio?.let { String.format(Locale.CHINA, "%.2f倍", it) } ?: "—"),
        UiKit.DetailRow("前高", hit.entrySetup.priorHigh?.let { String.format(Locale.CHINA, "%.2f", it) } ?: "—"),
        UiKit.DetailRow(
            "M20斜率",
            hit.entrySetup.ma20SlopePct?.let { String.format(Locale.CHINA, "%+.2f%%", it) } ?: "—",
        ),
        UiKit.DetailRow("放量确认", if (hit.entrySetup.volumeConfirmed) "已确认" else "未确认"),
        UiKit.DetailRow("大盘过滤", hit.entrySetup.marketFilter.label),
        UiKit.DetailRow("趋势风险", if (hit.entrySetup.trendWeak) "结构走弱" else "未见明显破位"),
        UiKit.DetailRow("技术质量分", "${hit.technicalScore}/100"),
        UiKit.DetailRow("周/月趋势", "周K${hit.weeklyTrendLabel}｜月K${hit.monthlyTrendLabel}"),
    )

    private fun Double.formatPct(): String = String.format(Locale.CHINA, "%+.1f%%", this)
}
