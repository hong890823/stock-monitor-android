package com.example.stockmonitor.ui

import android.app.DatePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.example.stockmonitor.R
import com.example.stockmonitor.analysis.AddLevel
import com.example.stockmonitor.analysis.AddPositionStrategy
import com.example.stockmonitor.analysis.BuyPointPerformanceReport
import com.example.stockmonitor.analysis.CostReductionMarket
import com.example.stockmonitor.analysis.CostReductionTrend
import com.example.stockmonitor.analysis.PositionAllocationRecommendation
import com.example.stockmonitor.analysis.PositionAllocationRecommendationInput
import com.example.stockmonitor.analysis.PositionAllocationRecommendationPolicy
import com.example.stockmonitor.analysis.StockAnalysis
import com.example.stockmonitor.analysis.TradeCalculator
import com.example.stockmonitor.analysis.TimeUtils
import com.example.stockmonitor.core.Position
import com.example.stockmonitor.core.PositionAllocationConfig
import com.example.stockmonitor.core.PositionAllocationMode
import com.example.stockmonitor.core.BuyPointOutcome
import com.example.stockmonitor.core.SinaClient
import com.example.stockmonitor.core.Store
import com.example.stockmonitor.core.TradeLotLedger
import com.example.stockmonitor.core.TradeRecord
import com.example.stockmonitor.core.TradeSide
import com.example.stockmonitor.core.TradeSource
import com.example.stockmonitor.core.WatchItem
import com.example.stockmonitor.core.availableCapitalIsManual
import com.example.stockmonitor.core.withCapitalCorrection
import com.example.stockmonitor.core.HoldingSyncStatus
import com.example.stockmonitor.core.HoldingStyle
import com.example.stockmonitor.core.holdingAutoFillInput
import com.example.stockmonitor.core.resolvedAvailableCapital
import com.example.stockmonitor.core.syncHoldingInput
import com.example.stockmonitor.core.updatePosition
import com.example.stockmonitor.core.updateStopConfig
import com.example.stockmonitor.monitor.Notifier
import com.example.stockmonitor.monitor.Repo
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale

/** 输入框 / 设置 / 交易计算等对话框。 */
object Dialogs {

    data class FieldAction(
        val label: String,
        val onClick: (List<String>) -> String?,
    )

    data class Field(
        val hint: String,
        val value: String = "",
        val numeric: Boolean = false,
        val decimal: Boolean = true,
        /** 数字键盘允许负号（如「最大亏损%」填 -5）；不开启时负数只能靠语义换算。 */
        val signed: Boolean = false,
        /**
         * 判断题的选项。非空时这一项渲染成一组单选框，点一下就行，不用手打；
         * [value] 是要预选的选项，不在列表里（或留空）就选第一项。
         */
        val choices: List<String> = emptyList(),
        /** 选项较多时纵向排列，由表单整体滚动，避免横向截断。 */
        val verticalChoices: Boolean = false,
        /** 日期字段使用系统日历，避免手输 yyyy-MM-dd。 */
        val datePicker: Boolean = false,
        val action: FieldAction? = null,
    )

    fun input(
        context: Context,
        title: String,
        message: String? = null,
        fields: List<Field>,
        confirmText: String = "确定",
        /**
         * 跨字段自动填入：任一输入框内容变化时按当前表单值算出要补的 {字段序号 -> 值} 并写入。
         * 用于「输入股票名称自动带出持仓股数/成本」这类联动；返回空 Map 表示不动表单。
         */
        autoFill: ((changedIndex: Int, values: List<String>) -> Map<Int, String>)? = null,
        onConfirm: (List<String>) -> Unit,
    ) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(context, 20), UiKit.dp(context, 8), UiKit.dp(context, 20), 0)
        }
        message?.let {
            container.addView(
                UiKit.label(context, it, 13f).apply {
                    setPadding(0, UiKit.dp(context, 6), 0, UiKit.dp(context, 10))
                }
            )
        }
        // 每一项交回一个取值函数：输入框读 EditText，判断题读当前选中的单选框。
        // 不用把两者都塞进 EditText，是为了让「是/否」这类选择题走点击而不是键盘。
        val readers = mutableListOf<() -> String>()
        val valueSetters = mutableListOf<((String) -> Unit)?>()
        val actionButtons = mutableListOf<MaterialButton?>()
        var applyingAutoFill = false
        fields.forEachIndexed { fieldIndex, field ->
            // 字段名做成固定标签放在输入框上方：hint 在预填了默认值时不会显示，
            // 光看几个 0 分不清哪个是数量、哪个是成本。
            container.addView(
                UiKit.label(context, field.hint, 12f).apply {
                    setPadding(UiKit.dp(context, 4), UiKit.dp(context, 10), 0, 0)
                }
            )
            val read: () -> String
            if (field.choices.isEmpty()) {
                val edit = EditText(context).apply {
                    setText(field.value)
                    setSingleLine(true)
                    UiKit.styleInput(this)
                    if (field.numeric) {
                        inputType = InputType.TYPE_CLASS_NUMBER or
                            (if (field.decimal) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0) or
                            (if (field.signed) InputType.TYPE_NUMBER_FLAG_SIGNED else 0)
                    }
                }
                val openDatePicker: (() -> Unit)? = if (field.datePicker) {
                    {
                        val initial = runCatching { LocalDate.parse(edit.text.toString().trim()) }
                            .getOrElse { LocalDate.now() }
                        DatePickerDialog(
                            context,
                            { _, year, month, day ->
                                val selected = LocalDate.of(year, month + 1, day).toString()
                                edit.setText(selected)
                                edit.setSelection(selected.length)
                            },
                            initial.year,
                            initial.monthValue - 1,
                            initial.dayOfMonth,
                        ).show()
                    }
                } else {
                    null
                }
                if (openDatePicker != null) {
                    edit.isFocusable = false
                    edit.isClickable = true
                    edit.setOnClickListener { openDatePicker.invoke() }
                }
                val actionButton = when {
                    openDatePicker != null -> MaterialButton(context).apply {
                        text = "选择日期"
                        textSize = 11f
                        minWidth = 0
                        minimumWidth = 0
                        setOnClickListener { openDatePicker.invoke() }
                    }
                    field.action != null -> MaterialButton(context).apply {
                        text = field.action.label
                        textSize = 11f
                        minWidth = 0
                        minimumWidth = 0
                    }
                    else -> null
                }
                if (actionButton == null) {
                    container.addView(edit)
                } else {
                    val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                    row.addView(
                        edit,
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                    )
                    row.addView(
                        actionButton,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginStart = UiKit.dp(context, 8) },
                    )
                    container.addView(row)
                }
                read = { edit.text.toString().trim() }
                valueSetters.add {
                    edit.setText(it)
                    edit.setSelection(it.length)
                }
                actionButtons.add(actionButton)
                if (autoFill != null) {
                    edit.addTextChangedListener(
                        object : TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                            override fun afterTextChanged(s: Editable?) {
                                if (applyingAutoFill) return
                                val fills = autoFill(fieldIndex, readers.map { it() })
                                if (fills.isEmpty()) return
                                applyingAutoFill = true
                                try {
                                    fills.forEach { (target, value) ->
                                        val setter = valueSetters.getOrNull(target) ?: return@forEach
                                        if (readers.getOrNull(target)?.invoke() != value) setter(value)
                                    }
                                } finally {
                                    applyingAutoFill = false
                                }
                            }
                        },
                    )
                }
            } else {
                val checked = field.choices.indexOf(field.value).takeIf { it >= 0 } ?: 0
                val group = RadioGroup(context).apply {
                    orientation = if (field.verticalChoices) RadioGroup.VERTICAL else RadioGroup.HORIZONTAL
                }
                field.choices.forEachIndexed { index, choice ->
                    val button = RadioButton(context).apply {
                        id = View.generateViewId()
                        text = choice
                        textSize = 14f
                        isSingleLine = !field.verticalChoices
                        isChecked = index == checked
                        minimumHeight = UiKit.dp(context, 44)
                        if (field.verticalChoices) {
                            setPadding(
                                UiKit.dp(context, 8), UiKit.dp(context, 8),
                                UiKit.dp(context, 8), UiKit.dp(context, 8),
                            )
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            )
                        } else {
                            setPadding(
                                UiKit.dp(context, 8), UiKit.dp(context, 8),
                                UiKit.dp(context, 16), UiKit.dp(context, 8),
                            )
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply { marginEnd = UiKit.dp(context, 8) }
                        }
                    }
                    group.addView(button)
                }
                container.addView(group)
                read = { group.findViewById<RadioButton>(group.checkedRadioButtonId)?.text?.toString().orEmpty() }
                valueSetters.add(null)
                actionButtons.add(null)
            }
            readers.add(read)
        }
        fields.forEachIndexed { index, field ->
            val action = field.action ?: return@forEachIndexed
            actionButtons[index]?.setOnClickListener {
                val updated = action.onClick(readers.map { it() })
                val setter = valueSetters[index]
                if (updated != null && setter != null) setter(updated)
            }
        }
        // AlertDialog 的自定义内容不会可靠地自行限高；内容比屏幕高时会把系统按钮区一起挤出窗口。
        // 这里明确限制表单高度，让说明和字段在内部滚动，取消/确定按钮始终留在弹窗底部。
        val maxHeight = (context.resources.displayMetrics.heightPixels * 0.66f).toInt()
        val scrollView = BoundedScrollView(context, maxHeight).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            addView(
                container,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            )
        }
        val builder = MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(scrollView)
            .setNegativeButton("取消", null)
            .setPositiveButton(confirmText) { _, _ ->
                onConfirm(readers.map { it() })
            }
        builder.show()
    }

    fun showSettings(activity: AppCompatActivity, onChanged: () -> Unit) {
        val store = Store(activity)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(activity, 20), UiKit.dp(activity, 8), UiKit.dp(activity, 20), 0)
        }
        fun addSwitch(title: String, note: String, checked: Boolean, onChange: (Boolean) -> Unit) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, UiKit.dp(activity, 8), 0, UiKit.dp(activity, 8))
            }
            val switch = MaterialSwitch(activity).apply {
                text = title
                textSize = 15f
                isChecked = checked
                setOnCheckedChangeListener { _, value -> onChange(value) }
            }
            row.addView(switch)
            row.addView(UiKit.body(activity, note, 11.5f))
            container.addView(row)
        }

        addSwitch(
            "后台持续监控",
            "关闭后停止前台服务，仅在打开应用时刷新",
            store.monitorEnabled,
        ) { value ->
            store.monitorEnabled = value
            if (value) com.example.stockmonitor.monitor.MonitorService.start(activity)
            else com.example.stockmonitor.monitor.MonitorService.stop(activity)
            onChanged()
        }
        addSwitch("开机自动启动", "默认关闭；开启后开机或应用升级时自动恢复监控", store.bootAutoStart) {
            store.bootAutoStart = it
        }
        addSwitch("行情提醒", "跌幅预警与持仓信号变化时推送通知", store.alertsEnabled) {
            store.alertsEnabled = it
        }
        addSwitch(
            "买卖点 / 做T提醒",
            "持仓破位分为待确认、分批减仓和退出，高位转弱优先减仓；自选股和观察池默认只提醒买点确认，" +
                "封板/炸板/异动可通过下面的自选股开关单独开启。" +
                "同股同类信号冷却10分钟；机会提醒每天最多8条，风险升级不受此上限限制。",
            store.intradaySignalEnabled,
        ) { store.intradaySignalEnabled = it }
        addSwitch(
            "自选股 / 观察池盘中提醒",
            "开启后，非持仓股的封板、炸板、强量价异动与反弹跟踪会用普通通知推送（不震动），" +
                "与买卖点共用每日预算和同事件去重；默认关闭。",
            store.watchlistIntradayAlerts,
        ) { store.watchlistIntradayAlerts = it }
        addSwitch("全市场涨跌停扫描", "数据量较大，移动网络下可关闭", store.limitScanEnabled) {
            store.limitScanEnabled = it
        }
        addSwitch(
            "加监控股票时同步到自选股",
            "「持仓」里新增监控股票时，顺手加进「市场」页的自选股（顶栏不显示）",
            store.syncPositionToWatchlist,
        ) { store.syncPositionToWatchlist = it }

        val dropAlertNote =
            "个股较上一次刷新急跌超过该比例时提醒；日内累计跌幅 -3% / -5% 另有固定预警"
        container.addView(
            UiKit.body(
                activity,
                String.format(Locale.CHINA, "急跌预警阈值：%.1f%%（可点击修改）", store.dropAlertPct),
                13f,
            ).apply {
                setPadding(0, UiKit.dp(activity, 10), 0, 0)
                setOnClickListener {
                    input(
                        activity,
                        "急跌预警阈值",
                        dropAlertNote,
                        listOf(Field("阈值（%）", String.format(Locale.CHINA, "%.1f", store.dropAlertPct), numeric = true)),
                    ) { values ->
                        values.firstOrNull()?.toDoubleOrNull()?.let { store.dropAlertPct = it }
                    }
                }
            }
        )
        container.addView(
            UiKit.body(activity, dropAlertNote, 11.5f).apply {
                setPadding(0, UiKit.dp(activity, 4), 0, 0)
            }
        )
        container.addView(
            MaterialButton(activity).apply {
                text = "打开应用通知设置"
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = UiKit.dp(activity, 12) }
                setOnClickListener { Notifier.openAppNotificationSettings(activity) }
            }
        )

        MaterialAlertDialogBuilder(activity)
            .setTitle("设置")
            .setView(ScrollView(activity).apply { addView(container) })
            .setPositiveButton("关闭", null)
            .show()
    }

    fun showDetails(activity: AppCompatActivity, title: String, text: String) {
        val content =
            BoundedScrollView(
                activity,
                (activity.resources.displayMetrics.heightPixels * 0.72f).toInt(),
            ).apply {
                setPadding(
                    UiKit.dp(activity, 20),
                    UiKit.dp(activity, 8),
                    UiKit.dp(activity, 20),
                    0,
                )
                addView(UiKit.body(activity, text, 12f))
            }
        MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setView(content)
            .setPositiveButton("知道了", null)
            .show()
    }

    /**
     * 买点成功率复盘（2026-12-15）：分档统计 + 明细，并支持复制 CSV。
     *
     * 数据来自设备本地每日收盘结算，不临时拉接口；口径写在正文开头，避免复盘时误读。
     */
    fun showBuyPointPerformance(activity: AppCompatActivity, outcomes: List<BuyPointOutcome>) {
        val content =
            BoundedScrollView(
                activity,
                (activity.resources.displayMetrics.heightPixels * 0.72f).toInt(),
            ).apply {
                setPadding(
                    UiKit.dp(activity, 20),
                    UiKit.dp(activity, 8),
                    UiKit.dp(activity, 20),
                    0,
                )
                addView(UiKit.body(activity, BuyPointPerformanceReport.text(outcomes, TimeUtils.todayText()), 12f))
            }
        MaterialAlertDialogBuilder(activity)
            .setTitle("买点成功率")
            .setView(content)
            .setPositiveButton("复制CSV") { _, _ ->
                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(
                    ClipData.newPlainText("买点盈亏结算", BuyPointPerformanceReport.csv(outcomes)),
                )
                Toast.makeText(activity, "已复制 CSV", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 用名称/代码搜索并选择一只股票。 */
    fun searchStock(
        scope: CoroutineScope,
        context: Context,
        onPicked: (code: String, name: String) -> Unit,
    ) {
        input(context, "搜索股票", "支持名称、拼音首字母或代码，例如：特变电工 / sh600089", listOf(Field("关键词"))) { values ->
            val keyword = values.firstOrNull().orEmpty()
            if (keyword.isBlank()) return@input
            scope.launch {
                // 搜索接口是阻塞式 HttpURLConnection，必须切到 IO 线程。
                val results = withContext(Dispatchers.IO) {
                    runCatching { SinaClient().search(keyword) }.getOrDefault(emptyList())
                }
                withContext(Dispatchers.Main) {
                    if (results.isEmpty()) {
                        Toast.makeText(context, "没有找到匹配的股票", Toast.LENGTH_SHORT).show()
                        return@withContext
                    }
                    val labels = results.take(15).map { "${it.second}（${it.first}）" }.toTypedArray()
                    MaterialAlertDialogBuilder(context)
                        .setTitle("选择股票")
                        .setItems(labels) { _, index ->
                            val picked = results[index]
                            onPicked(picked.first, picked.second)
                        }
                        .show()
                }
            }
        }
    }

    /**
     * 「输入股票名称自动带出持仓股数/成本」联动：名称栏（序号 0）唯一匹配到持仓时
     * 立即写入持仓栏（序号 [holdingIndex]），以持仓配置为准（手动输入也会被覆盖）；
     * 匹配不到或有多只时不打扰，留给用户手填或「同步持仓」按钮。
     */
    private fun holdingAutoFill(
        positions: List<Position>,
        holdingIndex: Int = 1,
    ): (Int, List<String>) -> Map<Int, String> = { changedIndex, values ->
        if (changedIndex != 0) {
            emptyMap()
        } else {
            holdingAutoFillInput(positions, values.getOrElse(0) { "" })
                ?.let { mapOf(holdingIndex to it) }
                .orEmpty()
        }
    }

    /** 买卖成本计算，等价于 show_trade_calculator。 */
    fun tradeCalculator(scope: CoroutineScope, context: Context) {
        val store = Store(context)
        input(
            context,
            "💰 买卖成本计算",
            "股票可留空（只算成本，不取实时价）。操作前持仓填「股数,成本」，本次操作先选买入或卖出，再填「股数,价格」。" +
                "输入股票名称会自动带出持仓的股数、成本。",
            listOf(
                Field("股票名称或代码（可留空）"),
                Field("操作前持仓：股数,平均成本"),
                Field("本次操作", choices = listOf("买入", "卖出")),
                Field("本次股数,价格（例如 500,12.34）"),
                Field("本次交易总费用（可留空）", numeric = true),
            ),
            autoFill = holdingAutoFill(store.portfolio.positions),
        ) { values ->
            val keyword = values.getOrElse(0) { "" }
            val holding = splitNumbers(values.getOrElse(1) { "" })
            val side = values.getOrElse(2) { "" }
            val trade = splitNumbers(values.getOrElse(3) { "" })
            val fees = values.getOrElse(4) { "" }.toDoubleOrNull() ?: 0.0
            if (holding.size < 2 || trade.size < 2) {
                Toast.makeText(context, "请按提示填写：操作前持仓填「股数,成本」，本次填「股数,价格」", Toast.LENGTH_LONG).show()
                return@input
            }
            if (side.isBlank()) {
                Toast.makeText(context, "请选择本次是买入还是卖出", Toast.LENGTH_LONG).show()
                return@input
            }
            val tradeShares = trade[0]
            val tradePrice = trade[1]
            scope.launch {
                var stockLabel: String? = null
                var currentPrice: Double? = null
                if (keyword.isNotBlank()) {
                    // 搜索与实时价查询都是阻塞 IO，放到 IO 线程执行。
                    val looked = withContext(Dispatchers.IO) {
                        val sina = SinaClient()
                        val hit = runCatching { sina.search(keyword).firstOrNull() }.getOrNull() ?: return@withContext null
                        val price = runCatching { sina.quote(hit.first)?.price }.getOrNull()
                        (hit.first to hit.second) to price
                    }
                    if (looked != null) {
                        stockLabel = "${looked.first.second}（${looked.first.first}）"
                        currentPrice = looked.second
                    } else {
                        stockLabel = keyword
                    }
                }
                val result = runCatching {
                    TradeCalculator.calculate(
                        holdingShares = holding[0],
                        averageCost = holding[1],
                        side = side,
                        tradeShares = tradeShares,
                        tradePrice = tradePrice,
                        fees = fees,
                        currentPrice = currentPrice,
                    )
                }.getOrElse { error ->
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, error.message ?: "计算失败", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                val report = TradeCalculator.formatReport(
                    result,
                    stockLabel,
                    if (fees > 0) "本次按填写费用计入" else "本次按0元费用计算，实际佣金/印花税会影响结果",
                )
                withContext(Dispatchers.Main) {
                    ReportActivity.open(context, "💰 买卖成本计算", report)
                }
            }
        }
    }

    /**
     * 补仓策略：反向测算。输入目标平均成本，取盘中分析的波段回踩区间 / 支撑 / MA20 / 现价
     * 作为候选买入价，回答「在什么价位补多少股能摊到目标成本」，并按深套、仓位、现金口径给约束。
     */
    fun costReductionStrategy(scope: CoroutineScope, context: Context) {
        val store = Store(context)
        val portfolio = store.portfolio
        input(
            context,
            "🎯 降低持仓成本买卖策略",
            "直接填想降到的目标成本。系统会结合趋势、支撑/阻力、MA20、波段区间与现有买卖信号，" +
                "给出回落补仓、冲高卖出后低位接回或风险减仓策略。只算不写回持仓配置。" +
                "输入股票名称会自动带出持仓的股数、成本。",
            listOf(
                Field("股票名称或代码（可留空）"),
                Field(
                    "操作前持仓：股数,平均成本",
                    action = FieldAction("同步持仓") { values ->
                        val keyword = values.getOrElse(0) { "" }
                        if (keyword.isBlank()) {
                            Toast.makeText(context, "请先输入股票名称或代码", Toast.LENGTH_SHORT).show()
                            return@FieldAction null
                        }
                        val result = syncHoldingInput(portfolio.positions, keyword)
                        when (result.status) {
                            HoldingSyncStatus.MATCHED -> {
                                Toast.makeText(context, "已同步${result.candidates.first().name}持仓", Toast.LENGTH_SHORT).show()
                                result.input
                            }
                            HoldingSyncStatus.AMBIGUOUS -> {
                                val names = result.candidates.joinToString("、") { it.name }
                                Toast.makeText(context, "匹配到多只持仓：$names，请输入完整名称或代码", Toast.LENGTH_SHORT).show()
                                null
                            }
                            HoldingSyncStatus.NOT_FOUND -> {
                                Toast.makeText(context, "持仓列表中未找到“$keyword”", Toast.LENGTH_SHORT).show()
                                null
                            }
                        }
                    },
                ),
                Field("目标持仓成本（元）", numeric = true),
                Field("参考买入价位（可留空，逗号分隔）"),
                Field(
                    "可用补仓资金（元，留空取可用现金）",
                    if (portfolio.resolvedAvailableCapital() > 0) formatNumber(portfolio.resolvedAvailableCapital()) else "",
                    numeric = true,
                ),
            ),
            autoFill = holdingAutoFill(portfolio.positions),
        ) { values ->
            val keyword = values.getOrElse(0) { "" }
            val holding = splitNumbers(values.getOrElse(1) { "" })
            val targetCost = values.getOrElse(2) { "" }.toDoubleOrNull()
            val customPrices = splitNumbers(values.getOrElse(3) { "" })
            val cash = values.getOrElse(4) { "" }.toDoubleOrNull() ?: portfolio.resolvedAvailableCapital()
            if (holding.size < 2 || targetCost == null || targetCost <= 0) {
                Toast.makeText(context, "请按提示填写：持仓填「股数,平均成本」，目标成本填大于0且低于当前成本的数字", Toast.LENGTH_LONG).show()
                return@input
            }
            scope.launch {
                var stockLabel: String? = null
                var code = ""
                var currentPrice: Double? = null
                if (keyword.isNotBlank()) {
                    // 搜索与实时价查询都是阻塞 IO，放到 IO 线程执行。
                    val looked = withContext(Dispatchers.IO) {
                        val sina = SinaClient()
                        val hit = runCatching { sina.search(keyword).firstOrNull() }.getOrNull() ?: return@withContext null
                        val price = runCatching { sina.quote(hit.first)?.price }.getOrNull()
                        (hit.first to hit.second) to price
                    }
                    if (looked != null) {
                        code = looked.first.first
                        stockLabel = "${looked.first.second}（${looked.first.first}）"
                        currentPrice = looked.second
                    } else {
                        stockLabel = keyword
                    }
                }
                val result = Repo.portfolioResults.firstOrNull { it.code == code }
                val swing = Repo.portfolioSwing?.validatedFor(portfolio)?.rows?.firstOrNull { it.code == code }
                val stopPrice = swing?.riskPrice ?: result?.entrySetup?.stopPrice
                val riskSignal = result?.signal?.contains("减仓") == true ||
                    result?.signal?.contains("退出") == true ||
                    result?.signal?.contains("风险") == true
                val adx = result?.trendStrength?.adx
                val plusDi = result?.trendStrength?.plusDi
                val minusDi = result?.trendStrength?.minusDi
                val trend = when {
                    riskSignal -> CostReductionTrend.DOWNTREND
                    adx != null && plusDi != null && minusDi != null && adx >= 20 && plusDi > minusDi ->
                        CostReductionTrend.UPTREND
                    adx != null && plusDi != null && minusDi != null && adx >= 20 && minusDi > plusDi ->
                        CostReductionTrend.DOWNTREND
                    swing?.status == com.example.stockmonitor.analysis.SwingStatus.READY -> CostReductionTrend.UPTREND
                    result != null -> CostReductionTrend.RANGE
                    else -> CostReductionTrend.UNKNOWN
                }
                val analysisNote = listOfNotNull(
                    result?.action,
                    swing?.reason,
                    Repo.marketRiskContext?.portfolioNote(),
                ).joinToString("；").ifBlank { "暂无完整盘中分析，仅按填写价格和趋势规则测算" }
                val market = CostReductionMarket(
                    currentPrice = currentPrice ?: result?.price,
                    support = result?.support,
                    resistance = result?.resistance,
                    ma20 = result?.ma20,
                    entryLow = swing?.entryLow,
                    entryHigh = swing?.entryHigh,
                    stopPrice = stopPrice,
                    trend = trend,
                    buyConfirmed = swing?.status == com.example.stockmonitor.analysis.SwingStatus.READY ||
                        result?.signal?.contains("买入确认") == true,
                    signal = result?.signal,
                    marketNote = analysisNote,
                    atrPct = result?.volatility?.atrPct,
                    anchorLabel = swing?.anchorLabel,
                )

                val plan = runCatching {
                    AddPositionStrategy.costReductionPlan(
                        code = code,
                        holdingShares = holding[0],
                        averageCost = holding[1],
                        targetCost = targetCost,
                        market = market,
                        extraBuyLevels = customPrices.mapIndexed { index, price ->
                            AddLevel("自定义价位${index + 1}", price)
                        },
                        totalCapital = portfolio.totalCapital,
                        maxPositionPct = portfolio.maxPositionPct,
                        availableCapital = cash,
                    )
                }.getOrElse { error ->
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, error.message ?: "计算失败", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                val report = AddPositionStrategy.formatCostReductionReport(plan, stockLabel)
                withContext(Dispatchers.Main) {
                    ReportActivity.open(context, "🎯 降低持仓成本买卖策略", report)
                }
            }
        }
    }

    /** 持仓设置：总资金与仓位比例，等价于 设置总资金。 */
    fun portfolioCapital(activity: AppCompatActivity, onSaved: () -> Unit) {
        val store = Store(activity)
        val portfolio = store.portfolio
        input(
            activity,
            "💰 持仓资金设置",
            "总资金是本金，改了才变；可用现金默认按「总资金 − 持仓成本」算，改股数/成本会跟着动。" +
                "填「可用现金校正」表示按这个数重新校准一次，之后仍会随持仓自动增减，留空则清掉校正。",
            listOf(
                Field("总资金（元）", formatNumber(portfolio.totalCapital), numeric = true),
                Field("单股初始仓位比例（%）", formatNumber(portfolio.initialEntryPct), numeric = true),
                Field("单股最大仓位比例（%）", formatNumber(portfolio.maxPositionPct), numeric = true),
                Field(
                    "可用现金校正（元，留空清除校正）",
                    if (portfolio.availableCapitalIsManual()) formatNumber(portfolio.resolvedAvailableCapital()) else "",
                    numeric = true,
                ),
            ),
        ) { values ->
            val total = values.getOrElse(0) { "" }.toDoubleOrNull() ?: portfolio.totalCapital
            val initial = values.getOrElse(1) { "" }.toDoubleOrNull() ?: portfolio.initialEntryPct
            val max = values.getOrElse(2) { "" }.toDoubleOrNull() ?: portfolio.maxPositionPct
            val cashText = values.getOrElse(3) { "" }.trim()
            val manual = cashText.toDoubleOrNull()
            if (cashText.isNotBlank() && (manual == null || manual < 0)) {
                Toast.makeText(activity, "可用现金校正必须是大于等于 0 的数字，留空则清掉校正", Toast.LENGTH_LONG).show()
                return@input
            }
            store.portfolio =
                portfolio
                    .copy(
                        totalCapital = total,
                        initialEntryPct = initial,
                        maxPositionPct = max,
                    ).withCapitalCorrection(if (cashText.isBlank()) null else manual)
            onSaved()
        }
    }

    /** 记录一笔真实买卖；同时维护交易批次和持仓总量。 */
    fun recordTrade(context: Context, onSaved: () -> Unit) {
        val store = Store(context)
        val portfolio = store.portfolio
        if (portfolio.positions.isEmpty()) {
            Toast.makeText(context, "请先添加监控股票", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = portfolio.positions.map { "${it.name}（${it.code}）" }
        input(
            context,
            "📒 记录交易",
            "用于计算 A 股 T+1 可卖数量。当天买入的股份当天不可卖出；卖出数量不得超过当天可卖仓位。" +
                "补记历史交易把日期改成实际买卖日；数量早已计入持仓、只想补上买入日期时，" +
                "用「仅登记买入批次」，不会重复加持仓数量。",
            listOf(
                Field("股票", labels.first(), choices = labels, verticalChoices = true),
                Field("交易日期", TimeUtils.todayText(), datePicker = true),
                Field("操作", "买入", choices = listOf("买入", "卖出")),
                Field("数量（股）", "100", numeric = true, decimal = false),
                Field("成交价格（元）", numeric = true),
                Field("交易费用（元，可留空）", "0", numeric = true),
                Field("仅登记买入批次（数量已计入持仓）", "否", choices = listOf("否", "是")),
            ),
        ) { values ->
            val selectedIndex = labels.indexOf(values.getOrElse(0) { labels.first() })
            val position = portfolio.positions.getOrNull(selectedIndex)
            if (position == null) {
                Toast.makeText(context, "请选择股票", Toast.LENGTH_SHORT).show()
                return@input
            }
            val date = values.getOrElse(1) { "" }.trim()
            val sideText = values.getOrElse(2) { "买入" }
            val quantity = values.getOrElse(3) { "" }.toDoubleOrNull()
            val price = values.getOrElse(4) { "" }.toDoubleOrNull()
            val feeText = values.getOrElse(5) { "0" }.trim()
            val fee = feeText.toDoubleOrNull()
            val lotOnly = values.getOrElse(6) { "否" } == "是"
            val today = TimeUtils.todayText()
            if (!date.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) || date > today) {
                Toast.makeText(context, "交易日期必须是不晚于今天的 yyyy-MM-dd", Toast.LENGTH_LONG).show()
                return@input
            }
            if (quantity == null || quantity <= 0 || !quantity.isFinite() ||
                price == null || price <= 0 || !price.isFinite() ||
                fee == null || fee < 0 || !fee.isFinite()
            ) {
                Toast.makeText(context, "数量、成交价格和费用必须是有效数字（数量和价格大于 0，费用不小于 0）", Toast.LENGTH_LONG).show()
                return@input
            }
            val side = if (sideText == "卖出") TradeSide.SELL else TradeSide.BUY
            if (lotOnly && side == TradeSide.SELL) {
                Toast.makeText(context, "「仅登记买入批次」只支持买入", Toast.LENGTH_LONG).show()
                return@input
            }
            val book = store.tradeBook.takeIf { it.lots.isNotEmpty() || it.entries.isNotEmpty() }
                ?: TradeLotLedger.migrate(portfolio.positions)
            val record = TradeRecord(
                id = "${position.code}-$date-${System.currentTimeMillis()}",
                code = position.code,
                name = position.name,
                side = side,
                date = date,
                quantity = quantity,
                price = price,
                source = TradeSource.MANUAL,
                fee = fee,
                bookkeepingOnly = lotOnly,
            )
            if (lotOnly) {
                // 补记批次：数量已经在持仓里（手工加仓时没记买入日期），这里只登记批次，
                // 让 T+1 按实际买入日期计算，不动持仓数量。
                store.tradeBook = TradeLotLedger.buy(book, record)
                Toast.makeText(context, "批次已登记（持仓数量未变）", Toast.LENGTH_SHORT).show()
                onSaved()
                return@input
            }
            val applied = try {
                if (side == TradeSide.BUY) {
                    TradeLotLedger.buyToPortfolio(book, portfolio, record)
                } else {
                    TradeLotLedger.sellToPortfolio(book, portfolio, record)
                }
            } catch (error: IllegalStateException) {
                Toast.makeText(context, error.message ?: "交易记录失败", Toast.LENGTH_LONG).show()
                return@input
            }
            store.tradeBook = applied.book
            store.portfolio = applied.portfolio
            store.applyDailyAdviceQuantityFeedback(
                date = TimeUtils.todayText(),
                code = position.code,
                previousQuantity = position.quantity,
                currentQuantity = applied.portfolio.positions
                    .firstOrNull { it.code == position.code }
                    ?.quantity
                    ?: position.quantity,
            )
            Toast.makeText(context, "交易已记录", Toast.LENGTH_SHORT).show()
            onSaved()
        }
    }

    /** 追加监控股票，已在列表中的会跳过。 */
    /**
     * 纪律止损三字段解析（表单里紧跟在数量/成本/日期之后）：
     * 留空 = 未设置；止损价须 > 0；最大亏损%须 < 0（正数按未设处理，见边界口径）；风格二选一。
     */
    private fun parseStopConfig(values: List<String>, startIndex: Int): Triple<Double?, Double?, HoldingStyle> {
        val price = values.getOrElse(startIndex) { "" }.trim().toDoubleOrNull()
            ?.takeIf { it.isFinite() && it > 0 }
        val pct = values.getOrElse(startIndex + 1) { "" }.trim().toDoubleOrNull()
            ?.takeIf { it.isFinite() && it < 0 }
        val style = if (values.getOrElse(startIndex + 2) { "中线" }.trim() == "短线") {
            HoldingStyle.SHORT
        } else {
            HoldingStyle.MID
        }
        return Triple(price, pct, style)
    }

    fun addPosition(scope: CoroutineScope, context: Context, onSaved: () -> Unit) {
        searchStock(scope, context) { code, name ->
            val store = Store(context)
            val portfolio = store.portfolio
            if (portfolio.positions.any { it.code == code }) {
                Toast.makeText(context, "$name 已在监控列表中", Toast.LENGTH_SHORT).show()
                return@searchStock
            }
            input(
                context,
                "添加 $name",
                "数量填 0 表示只观察、不计算持仓成本。数量大于 0 时按「买入日期」记 T+1 批次；" +
                    "补记之前买的股票请把日期改成实际买入日，否则会被当成今天买入、当天受 T+1 锁定。" +
                    "止损价 / 最大亏损% 是买入纪律线，跌破会提醒（留空=不设）。",
                listOf(
                    Field("持仓数量（股）", "0", numeric = true),
                    Field("持仓成本（元）", "0", numeric = true),
                    Field("买入日期", TimeUtils.todayText(), datePicker = true),
                    Field("纪律止损价（元，留空=不设）", numeric = true),
                    Field("最大亏损%（负数如 -5，留空=不设）", numeric = true, signed = true),
                    Field("持有风格", HoldingStyle.MID.label, choices = listOf("短线", "中线")),
                ),
            ) { values ->
                val quantity = values.getOrElse(0) { "0" }.toDoubleOrNull() ?: 0.0
                val cost = values.getOrElse(1) { "0" }.toDoubleOrNull() ?: 0.0
                val date = values.getOrElse(2) { "" }.trim()
                val (stopLossPrice, stopLossPct, holdingStyle) = parseStopConfig(values, 3)
                if (quantity < 0 || cost < 0 || !quantity.isFinite() || !cost.isFinite()) {
                    Toast.makeText(context, "数量和成本必须是大于等于 0 的数字", Toast.LENGTH_SHORT).show()
                    return@input
                }
                // 数量 > 0 但没有成本，账户盈亏/可用现金都算不出来；不能让这种记录进持仓。
                if (quantity > 0 && cost <= 0) {
                    Toast.makeText(
                        context,
                        "数量大于 0 时必须填写持仓成本；只想观察请把数量填 0",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@input
                }
                if (quantity > 0 && !isTradeDate(date)) {
                    Toast.makeText(context, "买入日期必须是不晚于今天的 yyyy-MM-dd", Toast.LENGTH_LONG).show()
                    return@input
                }
                store.portfolio = portfolio.copy(
                    positions = (portfolio.positions + Position(
                        code, name, quantity, cost,
                        stopLossPrice = stopLossPrice,
                        stopLossPct = stopLossPct,
                        holdingStyle = holdingStyle,
                    )).toMutableList()
                )
                // 重新加入一只曾经删除过监控的股票：先清掉该代码的旧批次。
                // 否则 lots.sum > 新数量会让账本永久不一致，减仓/高位减仓/做T 通知被静默停掉。
                // entries 保留作历史；adjustments 按日期参与当日盈亏，也不删。
                val cleanBook = TradeLotLedger.clearLots(store.tradeBook, code)
                store.tradeBook = if (quantity > 0) {
                    TradeLotLedger.syncPositionEdit(cleanBook, code, name, 0.0, quantity, cost, date)
                } else {
                    cleanBook
                }
                store.applyDailyAdviceQuantityFeedback(
                    date = TimeUtils.todayText(),
                    code = code,
                    previousQuantity = 0.0,
                    currentQuantity = quantity,
                )
                if (syncToWatchlist(context, code, name)) {
                    Toast.makeText(context, "已同时加入自选股（顶栏不显示）", Toast.LENGTH_SHORT).show()
                }
                onSaved()
            }
        }
    }

    /**
     * 「加入监控股票时同步到自选股」：默认开启。
     * 补进去的条目顶栏显示为关，避免常驻通知被慢慢塞满；已在自选股里则跳过。
     * 返回是否真的新增了。
     */
    private fun syncToWatchlist(context: Context, code: String, name: String): Boolean {
        val store = Store(context)
        if (!store.syncPositionToWatchlist) return false
        if (store.watchlist.any { it.code == code }) return false
        store.watchlist = (store.watchlist + WatchItem(code, name, showInBar = false)).toMutableList()
        return true
    }

    /** 删除监控股票，删除前确认。 */
    fun deletePosition(context: Context, onSaved: () -> Unit) {
        val store = Store(context)
        val portfolio = store.portfolio
        if (portfolio.positions.isEmpty()) {
            Toast.makeText(context, "当前没有监控中的股票", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = portfolio.positions.map { "${it.name}（${it.code}）" }.toTypedArray()
        MaterialAlertDialogBuilder(context)
            .setTitle("删除监控股票")
            .setItems(labels) { _, index ->
                val target = portfolio.positions[index]
                MaterialAlertDialogBuilder(context)
                    .setTitle("确认删除")
                    .setMessage("确定要从监控列表删除 ${target.name}（${target.code}）吗？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ ->
                        store.portfolio = portfolio.copy(
                            positions = portfolio.positions.filterNot { it.code == target.code }.toMutableList()
                        )
                        onSaved()
                    }
                    .show()
            }
            .show()
    }

    /** 编辑已有持仓的数量和成本；数量、成本为 0 时保留为观察标的。 */
    fun editPosition(context: Context, onSaved: () -> Unit) {
        val store = Store(context)
        val portfolio = store.portfolio
        if (portfolio.positions.isEmpty()) {
            Toast.makeText(context, "当前没有可编辑的持仓股票", Toast.LENGTH_SHORT).show()
            return
        }
        // 与持仓页一致：按持仓占比（持仓市值 / 总资金）从大到小；没设总资金或没行情时按成本价/市值比较。
        val sortedPositions = portfolio.positions.sortedByDescending { position ->
            val price = Repo.quotes[position.code]?.price ?: position.cost
            val value = position.quantity * price
            val ratio = if (portfolio.totalCapital > 0) value / portfolio.totalCapital else value
            ratio.takeIf { it.isFinite() } ?: 0.0
        }
        val labels = sortedPositions.map { position ->
            "${position.name}（${position.code}）｜${formatNumber(position.quantity)} 股｜成本 ${formatNumber(position.cost)}"
        }.toTypedArray()
        MaterialAlertDialogBuilder(context)
            .setTitle("编辑持仓")
            .setItems(labels) { _, index ->
                val target = sortedPositions[index]
                // 手工加过数量但没记批次的残股：T+1 一直按锁定算，提示补记入口。
                val residual = target.quantity - store.tradeBook.lots
                    .filter { it.code == target.code }.sumOf { it.quantity }
                val residualNote = if (residual > 0.000001) {
                    "当前有 ${formatNumber(residual)} 股没有买入批次记录，T+1 按锁定算、不会自动解锁；" +
                        "在「记录交易」里用「仅登记买入批次」补记买入日期即可恢复。"
                } else {
                    ""
                }
                input(
                    context,
                    "编辑 ${target.name}",
                    "数量和成本都可以填 0；数量为 0 时仍会继续提醒买入信号。" +
                        "数量增加时，新增部分按「加仓日期」记 T+1 批次。" +
                        "止损价 / 最大亏损% 是买入纪律线，跌破会提醒（留空=不设）。$residualNote",
                    listOf(
                        Field("持仓数量（股）", formatNumber(target.quantity), numeric = true),
                        Field("持仓成本（元）", formatNumber(target.cost), numeric = true),
                        Field("加仓日期（数量增加时记批次）", TimeUtils.todayText(), datePicker = true),
                        Field(
                            "纪律止损价（元，留空=不设）",
                            target.stopLossPrice?.let { formatNumber(it) } ?: "",
                            numeric = true,
                        ),
                        Field(
                            "最大亏损%（负数如 -5，留空=不设）",
                            target.stopLossPct?.let { formatNumber(it) } ?: "",
                            numeric = true,
                            signed = true,
                        ),
                        Field("持有风格", target.holdingStyle.label, choices = listOf("短线", "中线")),
                    ),
                ) { values ->
                    val quantity = values.getOrElse(0) { "0" }.toDoubleOrNull()
                    val cost = values.getOrElse(1) { "0" }.toDoubleOrNull()
                    val date = values.getOrElse(2) { "" }.trim()
                    val (stopLossPrice, stopLossPct, holdingStyle) = parseStopConfig(values, 3)
                    if (quantity == null || cost == null || quantity < 0 || cost < 0) {
                        Toast.makeText(context, "数量和成本必须是大于等于 0 的数字", Toast.LENGTH_SHORT).show()
                        return@input
                    }
                    // 数量 > 0 但没有成本，账户盈亏/可用现金都算不出来；要求补全成本。
                    if (quantity > 0 && cost <= 0) {
                        Toast.makeText(
                            context,
                            "数量大于 0 时必须填写持仓成本；只想观察请把数量填 0",
                            Toast.LENGTH_LONG,
                        ).show()
                        return@input
                    }
                    if (quantity > target.quantity && !isTradeDate(date)) {
                        Toast.makeText(context, "加仓日期必须是不晚于今天的 yyyy-MM-dd", Toast.LENGTH_LONG).show()
                        return@input
                    }
                    // 数量/成本与纪律止损分属两条改写路径：记录交易只动前者，这里两个都更新。
                    store.portfolio = portfolio
                        .updatePosition(target.code, quantity, cost)
                        .updateStopConfig(target.code, stopLossPrice, stopLossPct, holdingStyle)
                    store.tradeBook = TradeLotLedger.syncPositionEdit(
                        store.tradeBook, target.code, target.name, target.quantity, quantity, cost, date,
                    )
                    store.applyDailyAdviceQuantityFeedback(
                        date = TimeUtils.todayText(),
                        code = target.code,
                        previousQuantity = target.quantity,
                        currentQuantity = quantity,
                    )
                    onSaved()
                }
            }
            .show()
    }

    /** 配置固定底仓或风险观察模式；实时分仓数量始终从当前持仓派生。 */
    fun positionAllocation(context: Context, onSaved: () -> Unit) {
        val store = Store(context)
        val positions = store.portfolio.positions
        if (positions.isEmpty()) {
            Toast.makeText(context, "当前没有可配置分仓的股票", Toast.LENGTH_SHORT).show()
            return
        }
        val suggestions = store.positionAllocationSuggestions
        val labels = positions.map { position ->
            val config = store.positionAllocations[position.code]
            val suggestion = suggestions[position.code]
            val mode = when (config?.mode) {
                PositionAllocationMode.RISK_OBSERVATION -> "风险观察"
                PositionAllocationMode.NORMAL -> "普通"
                null -> if (suggestion != null) {
                    "系统建议（自动生效）｜${suggestion.summary}"
                } else {
                    "系统建议待生成"
                }
            }
            "${position.name}（${position.code}）｜$mode"
        }.toTypedArray()
        MaterialAlertDialogBuilder(context)
            .setTitle("设置分仓")
            .setItems(labels) { _, index ->
                val position = positions[index]
                val current = store.positionAllocations[position.code]
                val suggestion = suggestions[position.code]
                val recommendation = positionAllocationRecommendation(store, position)
                val recommendationText = buildString {
                    if (suggestion != null) {
                        append("系统建议：${suggestion.summary}（置信度 ${suggestion.confidence}%）。")
                        suggestion.reasons.takeIf { it.isNotEmpty() }?.let {
                            append("依据：${it.joinToString("；")}")
                        }
                        suggestion.dataGaps.takeIf { it.isNotEmpty() }?.let {
                            append("数据缺口：${it.joinToString("、")}。")
                        }
                        current?.baseQuantityTarget?.let { manual ->
                            if (kotlin.math.abs(manual - suggestion.baseQuantityTarget) >= 100.0) {
                                append("当前手动底仓 $manual 股，已偏离建议。")
                            }
                        }
                    } else {
                        append("系统建议：${recommendation.summary}（置信度 ${recommendation.confidence}%）。")
                        recommendation.reasons.takeIf { it.isNotEmpty() }?.let {
                            append("依据：${it.joinToString("；")}")
                        }
                        recommendation.dataGaps.takeIf { it.isNotEmpty() }?.let {
                            append("数据缺口：${it.joinToString("、")}。")
                        }
                        append("尚未生成每日建议，收盘复盘后会自动补上。")
                    }
                    append("系统建议每天收盘后更新一次、次一交易日沿用；未手动设置时自动生效。")
                    append("手动保存后以手动值为准，不会覆盖已保存的配置。")
                }
                input(
                    context,
                    "设置 ${position.name} 的分仓",
                    "普通模式按当前数量派生底仓和滚动仓；风险观察模式把当前数量列入风险观察仓，" +
                        "不预设后续买回数量。未手动设置时，系统建议每日收盘后更新一次并自动生效；" +
                        "手动保存后以手动值为准。风险观察与持有价值判断分开复核，T+1 可卖数量仍以交易账本为准。\n\n$recommendationText",
                    listOf(
                        Field(
                            "分仓模式",
                            when (current?.mode) {
                                PositionAllocationMode.RISK_OBSERVATION -> "风险观察模式"
                                PositionAllocationMode.NORMAL -> "普通模式"
                                null -> if (recommendation.mode == PositionAllocationMode.RISK_OBSERVATION) {
                                    "风险观察模式"
                                } else {
                                    "普通模式"
                                }
                            },
                            choices = listOf("普通模式", "风险观察模式"),
                            verticalChoices = true,
                        ),
                        Field(
                            "固定底仓目标（股）",
                            current?.baseQuantityTarget?.let(::formatNumber)
                                ?: suggestion?.baseQuantityTarget?.let(::formatNumber)
                                ?: recommendation.recommendedBaseQuantity?.let(::formatNumber).orEmpty(),
                            numeric = true,
                            action = (suggestion?.baseQuantityTarget ?: recommendation.recommendedBaseQuantity)
                                ?.let { suggestedQuantity ->
                                    FieldAction("填入建议") { formatNumber(suggestedQuantity) }
                                },
                        ),
                    ),
                ) { values ->
                    val modeText = values.getOrElse(0) { "普通模式" }
                    val config = if (modeText == "风险观察模式") {
                        PositionAllocationConfig.riskObservation()
                    } else {
                        val target = values.getOrElse(1) { "" }.toDoubleOrNull()
                        if (target == null || !target.isFinite() || target < 0.0) {
                            Toast.makeText(context, "底仓目标必须是大于等于 0 的数字", Toast.LENGTH_SHORT).show()
                            return@input
                        }
                        PositionAllocationConfig.normal(target)
                    }
                    store.positionAllocations = store.positionAllocations + (position.code to config)
                    Toast.makeText(context, "分仓设置已保存", Toast.LENGTH_SHORT).show()
                    onSaved()
                }
            }
            .show()
    }

    private fun positionAllocationRecommendation(
        store: Store,
        position: Position,
    ): PositionAllocationRecommendation {
        val result = Repo.portfolioResults.firstOrNull { it.code == position.code }
        val technical = Repo.technicalTrendSnapshots[position.code]
        val fundamental = result?.fundamentalHealth ?: Repo.fundamentalHealth[position.code]?.health
        val price = result?.price ?: technical?.price ?: Repo.quotes[position.code]?.price
        val positionPct = result?.positionPct ?: if (
            price != null && price.isFinite() && price > 0.0 && store.portfolio.totalCapital > 0.0
        ) {
            position.quantity * price / store.portfolio.totalCapital * 100.0
        } else {
            null
        }
        return PositionAllocationRecommendationPolicy.recommend(
            PositionAllocationRecommendationInput(
                quantity = position.quantity,
                technicalScore = technical?.technicalScore,
                technicalAllowsAdd = result?.trendAssessment?.allowsAddPosition ?: technical?.allowsAddPosition,
                trendWeak = result?.entrySetup?.trendWeak == true ||
                    result?.trendAssessment?.riskOnly == true ||
                    technical?.trendWeak == true,
                majorTrend = result?.trendAssessment?.major,
                fundamentalLevel = fundamental?.level,
                positionPct = positionPct,
                maxPositionPct = store.portfolio.maxPositionPct,
                marketRegime = Repo.marketState?.regime,
                sectorRegime = Repo.sectorContexts[position.code]?.state?.regime,
            ),
        )
    }

    /** 交易日期校验：yyyy-MM-dd 且不晚于今天。 */
    private fun isTradeDate(date: String): Boolean {
        val today = TimeUtils.todayText()
        return date.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) && date <= today
    }

    /** 自选股（菜单栏显示项）管理。 */
    fun addWatchItem(scope: CoroutineScope, context: Context, onSaved: () -> Unit) {
        searchStock(scope, context) { code, name ->
            val store = Store(context)
            if (store.watchlist.any { it.code == code }) {
                Toast.makeText(context, "$name 已在自选股中", Toast.LENGTH_SHORT).show()
                return@searchStock
            }
            input(
                context,
                "添加 $name",
                "顶栏显示表示在常驻通知中展示。",
                listOf(Field("顶栏显示", value = "是", choices = listOf("是", "否"))),
            ) { values ->
                val showInBar = values.firstOrNull() != "否"
                store.watchlist = (store.watchlist + WatchItem(code, name, showInBar)).toMutableList()
                onSaved()
            }
        }
    }

    fun splitNumbers(text: String): List<Double> =
        text.split(",", "，").mapNotNull { it.trim().toDoubleOrNull() }

    fun formatNumber(value: Double): String =
        if (value == value.toLong().toDouble()) value.toLong().toString()
        else String.format(Locale.CHINA, "%.2f", value)

    private class BoundedScrollView(
        context: Context,
        private val maxHeightPx: Int,
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val availableHeight = when (MeasureSpec.getMode(heightMeasureSpec)) {
                MeasureSpec.UNSPECIFIED -> maxHeightPx
                else -> minOf(MeasureSpec.getSize(heightMeasureSpec), maxHeightPx)
            }
            super.onMeasure(
                widthMeasureSpec,
                MeasureSpec.makeMeasureSpec(maxOf(availableHeight, 0), MeasureSpec.AT_MOST),
            )
        }
    }
}
