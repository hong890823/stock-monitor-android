# 选股最高两档买点盈亏结算

日期：2026-12-15

状态：已实现。本文记录本次改动的口径、数据流和边界；当前行为以源码与测试为准。

## 目标

对选股 Tab 里确定性最高的两档股票，按「入档当天收盘价买入」测算其后最长 3 个交易日的盈亏，
每天收盘后把结算结果落设备本地，供之后不定时复盘选股买点的成功率。

## 口径（用户确认）

- **范围**：收盘时状态仍为 `买点已确认`（`BUY_CANDIDATE`，第一档）或 `买点待确认`
  （`NEAR_ENTRY`，第二档）的观察池候选。其他状态（观察中/暂缓/风险/淘汰）不计。
- **买入价**：入档当天的**收盘价**（前复权日线，和 T+n 同源，避免复权口径混用）。
- **盈亏**：T+1 / T+2 / T+3 三个交易日各自收盘相对买入价的涨跌（%）；另记这 3 个交易日内
  最高价/最低价换算的**最大浮盈 / 最大回撤**。
- **计数**：同一档内连续停留只记一笔（买入价取首次入档日收盘）；离开该档后再次入档算新的一笔。
  升/降档属于进入新档，因此「待确认 → 买点已确认」会另记一笔第一档样本，两档各自统计。
- **成功判定**：复盘文本/CSV 列出每个 horizon 的「收盘涨跌 > 0」比例与平均涨跌，另列
  「3 日内最高涨幅 ≥ +3%」的比例；不预先锁死单一成功阈值，避免后续换口径要重跑。

## 入档判定

- 只认当天复评过的候选（`lastEvaluatedDate == today`）。
- 用「今天开盘前的档位」和今天收盘档位做收盘对收盘比较：
  - 状态变更史（`ObservationCandidate.statusChanges`）优先：取今天第一次变更的 `previousStage`；
    今天无变更则当前状态即昨天收盘状态。
  - 盘中来回抖（买点 → 观察 → 买点）只要收盘仍在同档，不算新入档。
  - 旧缓存没有变更史时退回上一个快照日的档位；完全没有历史的票按首次入档处理。
- 历史回填：从 `Store.observationSnapshots`（每只票保留最近 30 个交易日）找档位变化；
  每只票最早一天的快照无法判断入档前状态，跳过不用。
- 服务刚启动/收盘首轮若观察池尚未按当日行情复评完（`Repo.observationPool` 无人
  `lastEvaluatedDate == today`），本轮跳过，等下一轮再结算，避免把昨天的档位误判成今天入档。

## 结算与落盘

- 调度：`MonitorService.autoSettleBuyPointOutcomes`，与持仓自动复盘共用交易日 16:00 后触发；
  先落日期戳再跑，失败不每 15 秒重试。
- 主流程 `settleBuyPointOutcomes`：
  1. 首次运行回填最近 30 个交易日快照里的入档事件；
  2. 记录今日新入档；
  3. 给所有未结算记录补齐 T+1~T+3 收盘与区间极值。
- 行情源：`SinaClient.kline(code, 60)`（腾讯前复权日线）；收盘后日线偶尔没补上今天那根时，
  用当日行情收盘价兜底。日线接口临时失败不清空已补齐的 T+n。
- 结算完成：收满 3 个交易日收盘，或入档后超过 10 个自然日仍拿不到更多数据（按停牌/退市处理）。
- 落盘：`Store.buyPointOutcomes`（key `buy_point_outcomes`，JSON 编码
  `BuyPointOutcomeJson`），最多保留 2000 笔；另有 `buy_point_settlement_date`（每日调度
  日期戳）与 `buy_point_backfill_done`（历史回填只做一次）。
- 内存态：`Repo.buyPointOutcomes`，服务启动时从 `Store` 恢复。

## 展示

- 入口：选股 Tab → 底部 **ℹ️ 说明** 卡 →「买点成功率（最高两档）」。
- 弹窗内容（`BuyPointPerformanceReport.text`）：
  - 口径说明；
  - 第一档 / 第二档 / 合计：样本数、已结算数、T+1/T+2/T+3 上涨率与平均涨跌、
    3 日平均最高/最低、最高涨幅 ≥ +3% 比例；
  - 最近 30 条明细（入档日倒序）；
  - 数据范围与结算进度。
- 「复制CSV」：输出 `entry_date,code,name,tier,entry_price,t1_date,t1_pct,...,max_gain_pct,max_drawdown_pct,settled`，
  数值不带 `%`，便于复盘脚本直接解析。

## 文件清单

- `core/BuyPointOutcome.kt`：结算记录模型（`closes`、最高/最低价、`settled`、派生涨跌幅）。
- `core/BuyPointOutcomeJson.kt`：JSON 编解码；损坏条目整条丢弃。
- `analysis/BuyPointOutcomeTracker.kt`：入档事件识别、历史回填、T+1~T+3 结算、合并裁剪。
- `analysis/BuyPointPerformanceReport.kt`：分档统计文本与 CSV。
- `core/Store.kt`：`buyPointOutcomes`、`lastBuyPointSettlementDate`、`buyPointBackfillDone`。
- `monitor/Repo.kt`：`buyPointOutcomes` 内存发布。
- `monitor/MonitorService.kt`：16:00 调度与结算主流程。
- `ui/Dialogs.kt`：`showBuyPointPerformance` 弹窗与复制 CSV。
- `ui/ScreenFragment.kt`：说明卡入口。
- `app/src/test/java/com/example/stockmonitor/BuyPointOutcomeTrackerTest.kt`：16 个单测。

## 明确不做与边界

- 不新增通知、不改提醒门控、不改观察池状态机或持仓建议，只做统计记录。
- 结果不含手续费，不构成收益承诺。
- 停牌/退市/长时间无行情时按超时结算已有部分样本；统计按实际拿到的收盘记录计算。
- 历史回填基于 30 天快照（同日同票只留最后一条），精度低于按状态变更史的当日入档判定；
  仅用于首次运行时的初始样本，之后每日累积的记录以状态变更为准。
- 设备/服务长时间离线时可能错过中间交易日的入档与 T+n，属于离线期间固有缺口。

## 验证

- `./gradlew :app:testDebugUnitTest --tests "com.example.stockmonitor.BuyPointOutcomeTrackerTest"`：
  16 个用例通过（含入档判定、盘中抖动、回填跳过首日、结算/兜底、合并、统计、JSON 往返）。
- `./gradlew :app:testDebugUnitTest`：1575 个用例全部通过。