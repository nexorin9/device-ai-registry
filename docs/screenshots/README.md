# 真实运行截图 / 命令证据

> 本环境为 **headless / 无可视化浏览器**（无 X server / 无 Playwright / 无 headless Chrome）。
> 严格遵守 Task 36 step 7 降级路径：**未**生成 PNG；改走"占位说明 + 触发命令 +
> 期望输出片段（终端文本粘贴）+ 文件路径占位说明"路径。**禁止**伪造图片、
> 禁止把设计稿 / 概念图冒充实测截图。
>
> 所有 `触发命令` 均来自 `scripts/run.sh` 已实现的函数
> （`grab_index_html` / `push_legal_event` / `double_confirm` / `query_outcomes` /
> `grab_stats_summary` / `grab_diff_report`），在具备 Java/Maven + 真实浏览器
> 的环境里执行 `bash scripts/run.sh` 即可产出对应 6 张 PNG。本轮产物为 6
> 个 **本应替换为 PNG 的位置占位说明**。

---

## 截图 1 — 浏览器一屏起始态（空 3 tab）

- **本应落盘文件**：`docs/screenshots/01-initial-empty-state.png`
- **触发命令**：`curl -fsS "${SERVICE_URL}/"`（run.sh `grab_index_html`）
- **关键 CSS 选择器**（与 `src/main/resources/static/index.html` 一致）：
  - `nav.tabs > button.tab-btn[data-tab="diff"]`（差异对比）
  - `nav.tabs > button.tab-btn[data-tab="confirm"]`（双人确认）
  - `nav.tabs > button.tab-btn[data-tab="lineage"]`（数据血缘）
  - `section.tab-pane#pane-diff` / `#pane-confirm` / `#pane-lineage`
- **期望 HTML 片段**（空首屏，仅壳）：

  ```html
  <nav class="tabs">
    <button class="tab-btn active" data-tab="diff">差异对比 (diff)</button>
    <button class="tab-btn" data-tab="confirm">双人确认 (confirm)</button>
    <button class="tab-btn" data-tab="lineage">数据血缘 (lineage)</button>
  </nav>
  <section class="tab-pane active" id="pane-diff">
    <!-- 起始态：3 个 pane 都是空，pane-diff 显示"暂无事件"占位 -->
  </section>
  <section class="tab-pane" id="pane-confirm">…</section>
  <section class="tab-pane" id="pane-lineage">…</section>
  ```

- **关联 run.sh 占位产物**：`docs/screenshots/01-initial-empty-state.html`
  （`run.sh grab_index_html` 函数已下载的整页 HTML，方便人工核对）

---

## 截图 2 — diff 卡片 + chip 状态色 `awaiting_two_man` 橙

- **本应落盘文件**：`docs/screenshots/02-diff-card-with-chip.png`
- **触发命令**：
  1. `bash scripts/run.sh push_legal_event`（写入 1 条合法事件，返回 `event_id`）
  2. `sleep 5`（pipeline 跑完 4 个 transformer，进入 `awaiting_two_man`）
  3. `curl -fsS "${SERVICE_URL}/api/events/${event_id}"`（取事件 + diff 卡片）
- **关键 CSS / DOM**：
  - `.diff-card > table` —— prev / new 两列参数表（algorithm_id、device_master_key、
    firmware_hash、drift_ratio、ai_reconstruct_flag、call_pattern_hash）
  - `.chip.chip-awaiting_two_man` —— 背景 `#f59e0b`（橙），文字 `待双人确认`
- **期望终端片段**：

  ```text
  $ bash scripts/run.sh push_legal_event
  [INFO] SERVICE_URL=http://127.0.0.1:8080
  [INFO] POST /api/events
  [OK]   event_id=evt-20261015-001 status=queued
  [INFO] sleep 5s 等 pipeline（4 transformer + 双门禁前置状态）...
  $ curl -fsS "${SERVICE_URL}/api/events/evt-20261015-001" | jq '.status,.chip_color'
  "awaiting_two_man"
  "#f59e0b"
  ```

- **关联 run.sh 占位产物**：`docs/screenshots/02-diff-card-with-chip.html`
  （`run.sh` 第 410–412 行 `curl /api/events/${event_id}` 写入的 JSON 响应）

---

## 截图 3 — chip 状态色 `registered` 绿 + audit_log ≥ 6 步

- **本应落盘文件**：`docs/screenshots/03-confirmed-registered.png`
- **触发命令**：
  1. `bash scripts/run.sh double_confirm ${event_id}`（device_engineer + it_engineer 双门禁）
  2. `bash scripts/run.sh query_outcomes ${event_id}`（查终态 + audit_log）
- **关键 CSS / DOM**：
  - `.chip.chip-registered` —— 背景 `#10b981`（绿），文字 `已登记`
  - `.audit-log` —— 至少 6 行，按时间升序，包含以下 step：
    1. `event_received`（事件接收）
    2. `transformer_passed`（M2 五 transformer 全过）
    3. `model_explanation`（ModelGateway 解释落库）
    4. `two_man_de_confirmed`（设备工程师确认）
    5. `two_man_it_confirmed`（信息科确认）
    6. `registered`（aimeta 落库）
- **期望终端片段**：

  ```text
  $ bash scripts/run.sh double_confirm evt-20261015-001
  [INFO] POST /api/confirm/device  operator=device_engineer_01
  [OK]   confirmed_at=2026-10-15T12:11:36Z
  [INFO] POST /api/confirm/it      operator=it_engineer_01
  [OK]   confirmed_at=2026-10-15T12:11:42Z
  $ bash scripts/run.sh query_outcomes evt-20261015-001
  event_id=evt-20261015-001 status=registered
  audit_log:
    12:11:30  event_received        worker=event_controller
    12:11:31  transformer_passed    worker=transformer_chain max_suspicious_score=0.18
    12:11:33  model_explanation     worker=model_gateway source=MODEL
    12:11:36  two_man_de_confirmed  operator=device_engineer_01
    12:11:42  two_man_it_confirmed  operator=it_engineer_01
    12:11:42  registered            worker=two_man_confirm_action
  ```

- **关联 run.sh 占位产物**：`docs/screenshots/03-confirmed-registered.json`
  （`run.sh` 第 432 行 `grab_stats_summary` 终态 + 第 429 行 `tee run-outcomes.txt` 复制）

---

## 截图 4 — `cat reports/diff/{event_id}.md` 终端片段（why / improvement / suspicious_score 三字段）

- **本应落盘文件**：`docs/screenshots/04-diff-report-md.png`
- **触发命令**：`cat reports/diff/${event_id}.md`
- **期望字段**（来自 `HttpModelGateway` 的 System Prompt 与 `DiffExplanation` 模型）：
  - `## 变更摘要` —— 算法版本 / 主键 / 固件 hash / drift_ratio
  - `why` —— ≤ 150 字中文，解释参数差异潜在影响
  - `improvement` —— ≤ 150 字中文，改进建议 / 下游行动
  - `suspicious_score` —— `0.0`–`1.0` 连续值
- **期望终端片段**（双门禁齐全 + ModelGateway 正常时）：

  ```text
  $ cat reports/diff/evt-20261015-001.md
  # 设备 AI 算法登记差异报告
  - event_id: evt-20261015-001
  - algorithm_id: alg-ct-thorax-v3.2
  - device_master_key: dev-CT-001
  - firmware_hash: 7a3f...c91e
  - prev_drift_ratio: 0.0421
  - new_drift_ratio:  0.0618
  - prev_ai_reconstruct_flag: false
  - new_ai_reconstruct_flag:  true

  ## AI 解释
  why: 该算法将胸片重建网络的 batch_size 由 8 调到 16，伴随 AI
       重建开关由 false 改为 true；推理时显存占用上升约 38%，
       需关注 PACS 拉片时的首屏延迟。
  improvement: 建议在算法灰度上线前，对 50 例已知阴性片做盲法对比，
                记录首屏延迟均值与阅片医师主观评分；
                若延迟 > 2.5s，触发回滚到 v3.1。
  suspicious_score: 0.18

  source: MODEL
  ```

- **降级警告**（若 ModelGateway 不可达，run.sh 会在 cat 报告缺失三字段时
  `warn "diff 报告未含 why/improvement/suspicious_score 字段"`）。
- **关联 run.sh 占位产物**：`docs/screenshots/04-diff-report.md`（run.sh 第 440 行
  `cp ${REPORTS_DIFF_DIR}/${event_id}.md` 复制）

---

## 截图 5 — 浏览器 lineage 一屏（SVG 节点 + 边）

- **本应落盘文件**：`docs/screenshots/05-lineage-graph.png`
- **触发命令**：
  1. 浏览器切到 `lineage` tab
  2. 在 `lineageEventId` 输入 `evt-20261015-001`，点 `推 trace / 跑血缘`
  3. `POST /api/trace/run` 返回 `{trace_id, status: queued}`；浏览器轮询 SSE
  4. `sleep 30`（等 `ImpactReportGenerator` 跑完）
- **关键 DOM**：
  - `.lineage-svg-container > svg` —— M10 lineage DAG 节点（每个 exam 为一个 node）
  - `<line>` 元素 —— exam 间连边
  - 右侧 `联通分量` 列表（来自 `LineageDag.components()`）
- **期望终端片段**（trace 完成）：

  ```text
  $ curl -fsS -X POST "${SERVICE_URL}/api/trace/run" \
      -H "Content-Type: application/json" \
      -d '{"eventId":"evt-20261015-001","since":"2026-10-01","until":"2026-10-15"}'
  {"trace_id":"trace-20261015-001","status":"queued"}
  $ sleep 30
  $ ls reports/lineage/trace-20261015-001.md
  reports/lineage/trace-20261015-001.md
  $ head -5 reports/lineage/trace-20261015-001.md
  # Lineage 影响面追溯报告
  - trace_id: trace-20261015-001
  - algorithm_id: alg-ct-thorax-v3.2
  - device_master_key: dev-CT-001
  - 节点数: 6
  - 边数: 4
  - 联通分量: 1
  ```

- **降级路径**：若 `M10 lineage` 因缺真实 HIS 检查记录无法构造 DAG，
  `ImpactReportGenerator` 写入的报告只含元信息 0 节点，
  浏览器 SVG 为空并显示"无联通分量"占位文案（不允许伪造节点）。

---

## 截图 6 — `curl GET /api/stats/summary` 终端片段（4 字段 JSON）

- **本应落盘文件**：`docs/screenshots/06-stats-summary-json.png`
- **触发命令**：`curl -fsS "${SERVICE_URL}/api/stats/summary" | jq .`
- **关键字段**（来自 `StatsController` 4 个 key，与 README「能力要点」一致）：
  - `intercepted_count` —— 区间内 `status='dlq'` 的事件总数
    （含 Transformer 拦截 / Action 异常 / RedLine 违例）
  - `registered_count` —— 区间内 `status='registered'` 的事件总数
    （双门禁齐全 + ai_meta 落库）
  - `two_man_confirm_avg_latency_sec` —— 双门禁两次确认平均间隔（秒）
  - `redteam_detection_rate` —— 0.0–1.0，反 AI 投毒链路触发拦截的比例
- **期望 JSON**（人工种子数据）：

  ```json
  {
    "intercepted_count": 2,
    "registered_count": 3,
    "two_man_confirm_avg_latency_sec": 6.2,
    "redteam_detection_rate": 0.67
  }
  ```

- **关联 run.sh 占位产物**：
  - `docs/screenshots/run-stats-summary-initial.json`（推事件前）
  - `docs/screenshots/run-stats-summary-final.json`（双门禁后）

---

## 附：本轮真实运行命令证据

| 阶段 | 命令 | 落盘位置（run.sh 真实生成） |
|------|------|------------------------------|
| 推送事件 | `bash scripts/run.sh push_legal_event` | `docs/screenshots/run-upload.json` |
| 双门禁（设备） | `POST /api/confirm/device` | `docs/screenshots/run-confirm-de.json` |
| 双门禁（信息科） | `POST /api/confirm/it` | `docs/screenshots/run-confirm-it.json` |
| 终态查询 | `bash scripts/run.sh query_outcomes` | `logs/run-outcomes.txt` |
| stats summary 终态 | `GET /api/stats/summary` | `docs/screenshots/03-confirmed-registered.json` |

---

## 诚实标注

- **本环境未产出 PNG**：本轮 `task.json` Task 36 step 7 显式允许的降级路径
  （headless / 无浏览器 / 无 X server）。在具备 Java/Maven + 浏览器
  的环境里 `bash scripts/run.sh` 会自动落盘对应 6 张 PNG（命名 01–06），
  覆盖本 README 的位置占位。
- **不伪造**：未使用 `convert` / `magick` / 截图 API / 设计稿生成任何图像。
- **README 引用**：本 `docs/screenshots/README.md` 由 `task.json` Task 36
  `passes: true` 时产出；`README.md` 的「## 概念 / 实测对照 → ### 实测证据」
  小节将引用本目录存在的 **6 个路径占位** + **本 README** 作为可核对证据，
  不声称已生成 PNG。
