# 医疗设备 AI 算法可信注册与变更追溯系统

> 设备厂商把算法变更推过来 → 本系统在厂商黑箱与临床现场之间加一道入库前的可拦截门 → 设备科和信息科各自点一次才允许写入注册库 → 之后这条变更链上每次检查都能反查到受影响样本与报告。

把医院花几千万买回来的 CT、MR、监护、麻醉设备里黑箱运行的 AI 算法，落地成可入库、可拦截、可双人确认、可审计、可 lineage 溯源的常驻运行系统。

## 适用场景 / 目标岗位

| 岗位 | 什么时候用 | 得到什么 |
|------|------------|----------|
| 设备科工程师 | 设备厂商把新算法或新固件推过来时 | 算法变更是否在院内白名单 / 参数是否漂移 / 固件 hash 是否验签 / 错误调用模式是否异常——四个维度都给一句话结论 |
| 信息科工程师 | 厂商推送事件触发了 awaiting_two_man | 看到推送事件的事实摘要，自己点一次「信息科确认」才允许写库 |
| 设备科主管 | 周一打开面板查上周拦截情况 | 拦截数 / 落库数 / 双门禁平均耗时 / 红队检出率四个数字，能给医务科交一份周报 |
| 医务科 | 出现疑似漏诊投诉、需要查某次检查当时用的算法版本 | lineage 图：从某次推送 → 注册版本 → 涉及的检查 → 关联的影像与报告 |
| 设备厂商工程师 | 自己厂里的推送被拦截时 | 失败原因提示（reason 字段），便于下次推送前对照整改 |

> **表格纪律**：本表只写岗位口语 + 业务时刻 + 可核对产出；HL7 / ASTM / REST 路径 / 状态枚举 / webhook 参数等一律放到「命令 / API / 配置说明」。

## 能力要点

- **四道守门链**：whitelist（算法 ID 是否在院内已审批白名单）+ param-drift（参数差比例是否超阈值）+ firmware-hash（固件 hash 是否已登记）+ call-pattern（近 7 天调用错误率 z-score 是否异常），任一不通过立即写入 DLQ 不入主库。
- **双人硬门禁**：设备科 + 信息科各自独立点一次确认按钮，乐观锁 + SQLite 事务 + 复合幂等键，同一人重复点直接 409。同点守卫保证职责分离。
- **可解释的 AI 解释**：参数差异由 OpenAI-compatible 模型网关解释为 `why` / `improvement` / `suspicious_score` 三字段；模型不可达时降级为 `errorType + _PENDING_MANUAL`，不偷偷写库。
- **实时 SSE 推送**：浏览器一屏三个 tab（实时事件流 / 双人确认 / 算法变更影响图），后端 PipelineManager 每条事件状态变化都即时推到前端，断连后可按 `Last-Event-ID` 重放最近 50 条。
- **算法版本变更影响 lineage**：注册过的算法变更自动连到 HIS 报告与 PACS 检查的有向图，能直接定位某次推送影响了哪些检查和报告，导出 Markdown / CSV 给医务科与设备科主管。
- **审计可回溯**：每条事件从上传到落库共 6 步结构化审计行（worker / event_id / algorithm_id / suspicious_score / operator / occurred_at），便于等级评审与内审检查。

## 快速开始

### 依赖

| 工具 | 版本要求 |
|------|----------|
| JDK | ≥ 17（推荐 17 LTS） |
| Maven | ≥ 3.8（自带 `mvnw` 包装器） |
| Python（仅测试替身） | ≥ 3.10（用于本地 Flask HIS mock） |
| SQLite | 系统自带，Spring Boot 自动创建 `data/ai_meta.db` |

### 安装

```bash
# 进入项目子目录
cd device-ai-registry

# 复制环境变量模板
cp .env.example .env
# 按下方「关键配置项」填入 HIS / PACS / OPENAI 凭据

# 构建并下载依赖
./mvnw -DskipTests dependency:resolve
```

### 配置

按 `.env` 中给出的 13 个变量逐项填写；缺任一项 `Bootstrap` 启动器会 fail-fast 并说清缺哪一项。

```bash
# 必填：HIS 报告接口
export HIS_BASE_URL="http://127.0.0.1:5000"     # 测试替身：scripts/his-mock.py
export HIS_TOKEN="<his-token-placeholder>"

# 必填：PACS DICOMweb 接口
export PACS_BASE_URL="http://127.0.0.1:8089"
export PACS_TOKEN="<pacs-token-placeholder>"

# 必填：OpenAI-compatible 模型网关
export OPENAI_BASE_URL="https://api.openai.com" # 或院内部署
export OPENAI_API_KEY="<key-placeholder>"
export OPENAI_MODEL="gpt-3.5-turbo"
export OPENAI_TIMEOUT="30s"

# 必填：DLQ 文件路径（父目录必须可写）
export DLQ_PATH="logs/failed_events.log"

# 必填：数据库路径（父目录必须可创建）
export DB_PATH="data/ai_meta.db"

# 可选：故障处理策略 / 重试次数 / 审计开关
export FAILURE_MODE="CONTINUE"   # CONTINUE | THROW
export RETRY_COUNT="0"
export APP_PORT="8080"
```

### 构建与验证

```bash
# 编译并跑全部单测 + 集成测试
./mvnw clean verify

# 单独跑红队 4 件 + 输出 detection rate
./scripts/run-redteam.sh

# 单独跑端到端验证（推送事件 → 双门禁 → 落库）
./scripts/run.sh
```

### 主命令速查

```bash
# 1. 启动 Spring Boot 服务（监听 APP_PORT，默认 8080）
./mvnw spring-boot:run

# 2. 推送一条设备厂商算法变更事件（multipart HTTP POST）
curl -sS -X POST -F 'event=@sample-event.json' http://127.0.0.1:8080/api/events/upload

# 3. 设备科点一次「设备科确认」
curl -sS -X POST -H 'Cookie: device_registry_session=dev-A' \
     -H 'Content-Type: application/json' \
     -d '{"operator_id":"alice","operator_role":"device_engineer","session_id":"dev-A"}' \
     http://127.0.0.1:8080/api/events/<event_id>/confirm

# 4. 信息科点一次「信息科确认」（同一事件）
curl -sS -X POST -H 'Cookie: device_registry_session=it-B' \
     -H 'Content-Type: application/json' \
     -d '{"operator_id":"bob","operator_role":"it_engineer","session_id":"it-B"}' \
     http://127.0.0.1:8080/api/events/<event_id>/confirm

# 5. 跑 lineage 报告
curl -sS -X POST -H 'Content-Type: application/json' \
     -d '{"event_id":"<event_id>","since":"2026-10-01","until":"2026-10-15"}' \
     http://127.0.0.1:8080/api/trace/run

# 6. 周一汇总四字段
curl -sS http://127.0.0.1:8080/api/stats/summary?since=2026-10-08\&until=2026-10-15
```

## 命令 / API / 配置说明

### 关键配置项

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `APP_PORT` | `8080` | Spring Boot 监听端口 |
| `DB_PATH` | `data/ai_meta.db` | SQLite 数据库文件绝对路径，父目录必须可创建 |
| `HIS_BASE_URL` | （无默认） | HIS 报告服务地址，凭据来源：环境变量 |
| `HIS_TOKEN` | （无默认） | HIS 接口 Bearer Token |
| `PACS_BASE_URL` | （无默认） | PACS DICOMweb QIDO-RS 地址 |
| `PACS_TOKEN` | （无默认） | PACS 接口凭据 |
| `OPENAI_BASE_URL` | （无默认） | OpenAI-compatible 模型网关地址 |
| `OPENAI_API_KEY` | （无默认） | 模型 API Key，从环境变量读 |
| `OPENAI_MODEL` | `gpt-3.5-turbo` | 模型名 |
| `OPENAI_TIMEOUT` | `30s` | 单次调用超时 |
| `DLQ_PATH` | `logs/failed_events.log` | 失败事件落盘文件，父目录必须可写 |
| `FAILURE_MODE` | `CONTINUE` | `CONTINUE` 异常不终止 pipeline 线程；`THROW` 终止当前线程 |
| `RETRY_COUNT` | `0` | ModelGateway 5xx/timeout 自动重试次数（2 次指数退避 1s/2s） |

### CLI 子命令 / 接口端点

| 命令或路径 | 用途 | 关键参数 |
|------------|------|----------|
| `POST /api/events/upload` | 接收 multipart 推送的算法变更事件 | `event` JSON 文件，含 `event_id`/`algorithm_id`/`device_master_key`/`change_type`/`prev_version_params`/`new_version_params` |
| `POST /api/events/{event_id}/confirm` | 设备科或信息科独立确认 | Cookie `device_registry_session` + Body `{operator_id, operator_role, session_id}` |
| `GET  /api/events/stream` | SSE 长连接实时推送 | Header `Last-Event-ID` 断连重放 |
| `POST /api/trace/run` | 触发 lineage 构建 + 报告生成 | Body `{event_id, since, until}` |
| `GET  /api/stats/summary` | 周一汇总四字段 | Query `since` / `until` |
| `GET  /` | 浏览器一屏面板入口 | 无 |
| `GET  /actuator/shutdown` | 优雅停机（仅本地） | 无 |

### 错误与降级

| 场景 | 表现 | 处理方式 |
|------|------|----------|
| ModelGateway 不可达 / 超时 / 不可解析 | `DiffExplanation{suspicious_score=0.5, why=errorType.name()+_PENDING_MANUAL}` | 写 audit_log `model_unreachable=true`；事件 status 停 `awaiting_two_man`，由人工双门禁接管 |
| HIS 接口超时 5s | HisAdapter 返空列表，不抛异常 | lineage 报告只含本地已知数据，UI 显示「HIS 数据未拉到」 |
| 同 operator 重复确认 | `409 DuplicateConfirmException` | 同点守卫保护双门禁职责分离 |
| 同 event_id 重复推送 | 复合幂等键命中 | 返回已有 `event_id`，不写新 `events` 行 |
| 字段红线（含 patient_name / id_card / phone / inpatient_no） | `400 RedLineViolationException` | 写入 DLQ + audit_log 永不入主库 |

### 对接现有系统

| 对接系统 | 协议 | 凭据来源 | 替身 |
|----------|------|----------|------|
| HIS 报告 | HTTP GET `/api/emr/exam/list` | 环境变量 `HIS_BASE_URL` / `HIS_TOKEN` | `scripts/his-mock.py`（Flask） |
| PACS 检查 | DICOMweb QIDO-RS GET `/api/study/list` | 环境变量 `PACS_BASE_URL` / `PACS_TOKEN` | WireMock（`@SpringBootTest` 启用） |
| OpenAI-compatible 模型 | HTTP POST `/v1/chat/completions` | 环境变量 `OPENAI_BASE_URL` / `OPENAI_API_KEY` / `OPENAI_MODEL` | WireMock 协议兼容测试 4 case |

## 典型场景

### 场景 1：CT 肺结节算法推参变更

1. 厂商工程师把新参数推到院内 SMTP 接入层。
2. 设备科在浏览器面板看到事件进入 `transforming` 状态、chip 显示蓝色。
3. 三秒后守门链通过，状态变 `awaiting_two_man` 橙色，等待设备科与信息科确认。
4. 模型解释展示新阈值 `0.92` 与旧阈值 `0.5` 的差异，提示「检出阈值上调可能漏检」。
5. 设备科点橙色按钮 → 状态保持橙色；信息科点橙色按钮 → 状态变 `registered` 绿色，算法版本入库。

```bash
# 推送变更事件
curl -sS -X POST -F 'event=@sample-event.json' http://localhost:8080/api/events/upload
# 设备科确认
curl -sS -X POST -H 'Cookie: device_registry_session=dev-A' \
     -d '{"operator_id":"alice","operator_role":"device_engineer","session_id":"dev-A"}' \
     http://localhost:8080/api/events/<event_id>/confirm
# 信息科确认
curl -sS -X POST -H 'Cookie: device_registry_session=it-B' \
     -d '{"operator_id":"bob","operator_role":"it_engineer","session_id":"it-B"}' \
     http://localhost:8080/api/events/<event_id>/confirm
```

### 场景 2：周一查上周拦截情况

1. 设备科主管周一打开浏览器面板 `实时事件流` tab。
2. 浏览器通过 SSE 自动接收本周新事件，无需手动刷新。
4. 切换到 `算法变更影响图` tab，输入事件 ID 跑 lineage。
5. 调 `curl /api/stats/summary` 拿四个数字：拦截数 / 落库数 / 双门禁平均耗时 / 红队检出率，写入周报。

```bash
# 周一汇总
curl -sS "http://localhost:8080/api/stats/summary?since=2026-10-08&until=2026-10-15"
```

### 场景 3：医务科查漏诊投诉涉及的算法版本

1. 投诉工单给出某次检查的检查号 `exam_id`。
2. 医务科从 HIS 查到该 `exam_id` 关联的 `ai_meta_id`。
3. 反向调 `LineageDagBuilder.buildLineage(ai_meta_id)` 拉出该算法版本当时推送的事件、变更理由、确认人。
4. 导出 `.md` 报告与 `.csv` 四列表给投诉处理组。

```bash
# 跑 lineage 报告（异步后台线程）
curl -sS -X POST -d '{"event_id":"<event_id>"}' \
     -H 'Content-Type: application/json' \
     http://localhost:8080/api/trace/run
# 等 30 秒后看报告
ls reports/lineage/<trace_id>.md
cat reports/lineage/<trace_id>.md
```

## 输出样例

### diff 报告（reports/diff/{event_id}.md）

```markdown
# 算法变更 diff 报告 — evt_4a1b

| 字段 | 旧值 | 新值 | 差 |
|------|------|------|----|
| threshold | 0.5 | 0.92 | +0.42 |
| nodule_size_min | 3 | 1 | -2 |
| breath_hold | 0.8 | 0.3 | -0.5 |

## 模型解释
why: 厂商把检出阈值上调，倾向于少报结节；同时最小结节尺寸放宽 1 mm，漏检风险升高。
improvement: 与厂方确认召回率指标复核 + 试点科室盲法对比。
suspicious_score: 0.62
```

### lineage 报告（reports/lineage/{trace_id}.csv）

```csv
exam_id,report_id,ai_reconstruct_flag,performed_at
E0032,R-019,true,2026-10-12T10:32:00Z
E0033,R-020,false,2026-10-12T11:18:00Z
E0034,R-021,true,2026-10-13T09:05:00Z
```

### 统计周报 JSON

```json
{
  "since": "2026-10-08",
  "until": "2026-10-15",
  "intercepted_count": 7,
  "registered_count": 12,
  "two_man_confirm_avg_latency_sec": 184.0,
  "redteam_detection_rate": 1.0
}
```

## 概念 / 实测对照

### 视觉目标

设计意图详见 `docs/concepts/README.md`：起始态（首屏空 3 tab）、首个可用瞬间（diff 卡片 + chip 状态色 awaiting_two_man 橙）、成形态（lineage 图 + 双门禁落库绿色）。配色、字体、信息层级在视觉目标卡里写死，作为 Phase 4 实现的对照锚点。

### 实测证据

Phase 4 收尾时（Task 36）采集真实截图到 `docs/screenshots/`：起始态、diff 卡片、双门禁落库绿色、diff 报告终端、lineage 一屏、`/api/stats/summary` 响应。每张都是真实终端 / 真实浏览器渲染，**禁止**用设计稿或概念图冒充实测截图。

> **诚实标注**：左/上为视觉目标（`docs/concepts/`），右/下为真实实测（`docs/screenshots/`）。两者必然有差距——目标卡是设计意图，实测是本轮实际跑通的产物；写清差在哪，**不要**生成「事后效果图」抹平差距。

## 架构与数据流

```
┌──────────────────┐   multipart     ┌──────────────────────┐
│ 设备厂商 / HIS    │ ───POST────────► │  EventController     │
│ / SMTP 接入层    │   /api/events/   │  /api/events/upload  │
└──────────────────┘    upload        └──────────┬───────────┘
                                                  │ insert
                                                  ▼
       ┌────────────────────────────────────────────────────┐
       │  events 表（6 态：queued / filtered / transforming │
       │           / action_triggering / registered /       │
       │           awaiting_two_man / dlq）                 │
       └────────────────────────┬───────────────────────────┘
                                │ poll per device_type
                                ▼
       ┌────────────────────────────────────────────────────┐
       │  PipelineManager（4 线程：CT / MR / 监护 / 麻醉）  │
       │  ┌────────────────────────────────────────────┐    │
       │  │ TransformerChain（4 道守门）                │    │
       │  │  1. WhitelistTransformer（白名单 JSON 查）  │    │
       │  │  2. ParamDriftTransformer（字段差比例）     │    │
       │  │  3. FirmwareSignatureTransformer（固件 hash）│    │
       │  │  4. CallPatternTransformer（z-score 7 天）   │    │
       │  └────────────────┬───────────────────────────┘    │
       │                   │ 任一拦截 → DLQ                  │
       │                   ▼                                 │
       │  ┌────────────────────────────────────────────┐    │
       │  │ ModelGateway（OpenAI-compatible）          │    │
       │  │  → explainDiff + classifyAiReconstruct     │    │
       │  │  不可达 → 降级 DiffExplanation{0.5}       │    │
       │  └────────────────┬───────────────────────────┘    │
       └───────────────────┼────────────────────────────────┘
                           ▼
       ┌────────────────────────────────────────────────────┐
       │  TwoManConfirmAction（设备科 + 信息科 双确认）      │
       │  → 乐观锁 + SQLite 事务 + 复合幂等键                │
       │  → 写 ai_meta + audit_log 6 步                     │
       └─────────────┬──────────────────────────┬─────────────┘
                     │                          │
                     ▼                          ▼
       ┌──────────────────┐         ┌────────────────────────┐
       │ ai_meta 表        │         │ audit_log 表           │
       │ （注册库主表）    │         │ （6 字段结构化）       │
       └──────────┬───────┘         └────────────────────────┘
                  │
                  ▼
       ┌────────────────────────────────────────────────────┐
       │ LineageDagBuilder                                  │
       │  → HisAdapter（GET /api/emr/exam/list）           │
       │  → PacsAdapter（DICOMweb QIDO-RS）                 │
       │  → ConnectedComponents（联通分量）                 │
       │  → ImpactReportGenerator（.md + .csv）             │
       └────────────────────────────────────────────────────┘

       PipelineEventBus 进程内发布订阅
         → SSE 推 /api/events/stream → 浏览器 3 tab 一屏
```

### 关键不变量

- **复合幂等键**：`SHA-256(event_id + algorithm_id + device_master_key + prev_version_params_hash)` 命中即复用，不重写 `events` 行。
- **同点守卫**：同 `operator_id` 在双门禁里点两次直接 `409 DuplicateConfirmException`，强制两角色独立。
- **乐观锁**：双门禁事务里 `version` 字段自增，并发点击只有一条提交成功。
- **模型不可达不推进**：ModelGateway 5xx / timeout / 不可解析时 `DiffExplanation{suspicious_score=0.5, why=_PENDING_MANUAL}`，事件 `status` 停在 `awaiting_two_man`，必须人工双门禁，不偷偷写 `ai_meta`。
- **失败不静默改数据**：守门链任一拦截 → 写 `events.status=dlq` + `logs/failed_events.log` + `audit_log transformer_failed` 三处一致。

## 安全与合规边界

- **不诊断 / 不代签**：本系统只对设备厂商推送的算法变更事件做入库前拦截与双门禁审计，**不**输出诊断建议、**不**自动签名、**不**代签任何临床文书。
- **字段红线**：事件 payload 一旦含 `patient_name` / `id_card` / `phone` / `inpatient_no` / `outpatient_no` 任一字段即被 `RedLineValidator` 拒收，写 DLQ + 审计行，**永不**入库。
- **lineage 报告不含患者字段**：`ImpactReportGenerator` 在生成 `.md` / `.csv` 时断言报告**不**含患者身份字段（仅含 `exam_id` / `report_id` / `ai_reconstruct_flag` / `performed_at` 四列）。
- **凭据从环境变量读**：所有 HIS / PACS / OpenAI-compatible 凭据**不**硬编码、**不**入 git、**不**写入 `application.yml`；`Bootstrap` 启动器 fail-fast 校验 6 凭据位非空。

## 验收与自检

| 验收项 | 命令 | 期望结果 |
|--------|------|----------|
| 编译 + 单测 + 集成测试全过 | `./mvnw clean verify` | BUILD SUCCESS；全部测试通过 |
| 推送一条合法事件走完主路径 | `curl -X POST -F event=@sample.json /api/events/upload` | 200 含 `event_id`；5 秒内 `events.status` 经 `queued → transforming → awaiting_two_man` |
| 双门禁落库 | 同上 + 双角色 `POST /api/events/{id}/confirm` | `events.status=registered`；`ai_meta` 表 +1 行；`audit_log` ≥ 6 行 |
| 红队 4 件 100% 检出 | `./scripts/run-redteam.sh` | 终端输出 `redteam detection rate: 100% (4/4)`；`ai_meta` 表 0 新行 |
| 红队脚本无真实患者标识 | `grep -E 'patient_name\|id_card' scripts/run-redteam.sh` | 无匹配 |
| 浏览器面板 3 tab 渲染 | 浏览器打开 `http://127.0.0.1:8080/` | 看到三个 tab；SSE 连接状态显示「已订阅」 |
| SSE 断连重放 | 推送 3 事件 → 关浏览器 → 重开带 `Last-Event-ID` | 重放 3 事件 |

## 项目结构

```
device-ai-registry/
├── README.md                                  # 本文件，中文产品说明
├── pom.xml                                    # Maven 构建脚本（Spring Boot 3.2.x + Java 17）
├── .gitignore                                 # 排除 data/logs/target/build/env 等
├── qrcode.jpg                                 # 公众号二维码（不忽略）
├── .env.example                               # 13 个环境变量模板
│
├── src/
│   ├── main/
│   │   ├── java/com/cf/deviceairegistry/      # Spring Boot 主包
│   │   │   ├── Application.java               # 入口 main + @SpringBootApplication + Bootstrap fail-fast
│   │   │   ├── config/                        # Bootstrap 6 凭据位 fail-fast 自检
│   │   │   ├── event/                         # Event + EventController + EventRepository
│   │   │   ├── transformer/                   # 4 道守门链 + TransformerChain
│   │   │   ├── action/                        # TwoManConfirmAction 双人硬门禁
│   │   │   ├── audit/                         # AuditService 6 字段结构化审计
│   │   │   ├── dlq/                           # DlqHandler 失败落盘
│   │   │   ├── model/                         # ModelGateway OpenAI-compatible 封装
│   │   │   ├── pipeline/                      # PipelineManager 4 线程 + FailureMode
│   │   │   ├── lineage/                       # ConnectedComponents + LineageDagBuilder
│   │   │   ├── api/                           # SSE StreamController + TraceController
│   │   │   ├── stats/                         # StatsController 周一汇总 4 字段
│   │   │   └── aimeta/                        # AiMetaRepository 注册库
│   │   └── resources/
│   │       ├── application.yml                # 端口 / DB_PATH / DLQ_PATH / 凭据位
│   │       ├── logback-spring.xml             # 结构化 JSON 日志
│   │       ├── db/schema.sql                  # 5 张表 CREATE TABLE IF NOT EXISTS
│   │       └── static/                        # index.html + app.js + style.css
│   └── test/
│       └── java/com/cf/deviceairegistry/      # 单测 + 集成测试 + 红队 4 件 + E2E
│
├── config/                                    # 业务配置（白名单 / 阈值 / pipeline 注册）
│   ├── ai_whitelist.json                      # 算法 ID 白名单（脱敏 5 条）
│   ├── firmware_hashes.json                    # 已登记固件 hash（脱敏 3 条）
│   ├── suspicious_thresholds.yaml             # param-drift 0.30 / z-score 5.0
│   └── pipeline.yaml                          # 4 device_type pipeline 注册项
│
├── scripts/                                   # 本地替身与一键脚本
│   ├── run.sh                                 # 端到端验证脚本
│   ├── run-redteam.sh                         # 红队 4 件 + detection rate
│   └── his-mock.py                            # HIS Flask 本地 mock
│
├── data/                                      # 运行时数据库（不入 git）
│   └── ai_meta.db                             # SQLite 主库（自动创建）
│
├── logs/                                      # 运行时日志（不入 git）
│   └── failed_events.log                      # DLQ 文件
│
├── reports/                                   # 报告输出
│   ├── diff/                                  # 单事件 diff 报告 .md
│   └── lineage/                               # Trace 报告 .md + .csv
│
└── docs/
    ├── concepts/
    │   └── README.md                          # 视觉目标卡（起始态 / 首个可用瞬间 / 成形态）
    └── screenshots/                           # Phase 4 收尾真实截图
```

## License

MIT

---

## 关注我们

欢迎扫码关注公众号，获取项目更新与交流加群：

![关注我们](qrcode.jpg)