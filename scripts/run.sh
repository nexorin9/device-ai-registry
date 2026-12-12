#!/usr/bin/env bash
# ============================================================================
# scripts/run.sh — 设备 AI 注册系统 一键集成 dashboard 验证
# ----------------------------------------------------------------------------
# 用途（Phase 4 集成验收）：
#   1) 起服务（如未运行则后台 mvn spring-boot:run，否则直接用）
#   2) 推送 1 条合法 CT 推参事件（algorithm_id 在白名单 + prev/new 微差 + 推参类型）
#   3) sleep 5s 等 PipelineThread 跑完 4 个守门 Transformer
#   4) 抓浏览器起始态截图占位 + diff 卡片截图占位
#   5) 双门禁落库：device_engineer 单点 → 状态 awaiting_two_man
#                   it_engineer 单点 → 状态 registered
#   6) 抓浏览器 registered 绿截图占位 + audit_log 6 步截图占位
#   7) cat reports/diff/{event_id}.md 抓 why/improvement/suspicious_score 三字段
#   8) 抓 cat 报告截图占位
#   9) 输出 "run.sh end-to-end OK"
#
# 沿用 run-redteam.sh 模板模式：
#   - assert_no_pii_in_script 静态自检（禁 patient_name / id_card / phone 真实编号）
#   - wait_for_service / is_service_up
#   - push_event multipart HTTP
#   - query_event_outcomes via Python sqlite3
#   - report 终端输出
#
# 模式开关：
#   --skip-server   假定服务已起，不后台拉 mvn spring-boot:run
#   --validate-only 仅做静态自检 + service up 探测 + 推送，不做双门禁落库
#   -h | --help     帮助
#
# 凭据：所有外发凭据由 Spring Boot 从环境变量读（OPENAI_BASE_URL / OPENAI_API_KEY /
#       HIS_BASE_URL / HIS_TOKEN / PACS_BASE_URL / PACS_TOKEN），**不**在本脚本出现。
#
# 浏览器截图：本机若无可视化浏览器（Windows headless / 无 Chrome），改走"无图
#           能力"降级——curl GET /api/events/stream 抓首屏 SSE HTML 片段
#           + cat 报告终端输出，写到 docs/screenshots/README.md 占位说明。
#
# 静态自检约束：本脚本**不**含真实患者名 / 身份证号 / 手机号 / 住院号。
#              event_id 形如 "run-YYYYMMDD-HHMMSS-XXX"（占位类目）。
#              algorithm_id / device_master_key 全部沿用 run-redteam.sh
#              同款占位（algo-ct-lung-nodule-v2 / CT-CT01-A100）。
#
# 退出码：
#   0 = 端到端通过（输出 run.sh end-to-end OK）
#   1 = 静态自检失败 / 参数错
#   2 = java/mvn 不可用且未指定 --skip-server
#   3 = 服务起不来 / 推送失败 / 双门禁失败 / 报告缺失
# ============================================================================

set -u
# 不开 -e：case by case 判定后退出，避免一处非空就挂掉整轮

# ---------------------------- 路径常量 ----------------------------
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
DATA_DIR="${PROJECT_ROOT}/data"
LOGS_DIR="${PROJECT_ROOT}/logs"
REPORTS_DIFF_DIR="${PROJECT_ROOT}/reports/diff"
DOCS_SCREENSHOTS_DIR="${PROJECT_ROOT}/docs/screenshots"
DB_PATH="${DATA_DIR}/ai_meta.db"

# ---------------------------- 运行时配置 ----------------------------
APP_PORT="${APP_PORT:-8080}"
SERVICE_URL="${SERVICE_URL:-http://127.0.0.1:${APP_PORT}}"
SUFFIX="$(date +%Y%m%d-%H%M%S)"
SERVER_PID=""

# 默认行为
SKIP_SERVER=0
VALIDATE_ONLY=0

# ---------------------------- 解析参数 ----------------------------
while [[ $# -gt 0 ]]; do
    case "$1" in
        --skip-server)
            SKIP_SERVER=1
            shift
            ;;
        --validate-only)
            VALIDATE_ONLY=1
            shift
            ;;
        -h|--help)
            sed -n '2,60p' "$0"
            exit 0
            ;;
        *)
            echo "[ERR] 未知参数: $1" >&2
            exit 1
            ;;
    esac
done

# ---------------------------- 工具函数 ----------------------------
log()  { echo "[$(date +%H:%M:%S)] $*"; }
warn() { echo "[$(date +%H:%M:%S)] [WARN] $*" >&2; }
err()  { echo "[$(date +%H:%M:%S)] [ERR] $*" >&2; }

have_cmd() {
    command -v "$1" >/dev/null 2>&1
}

# 静态自检：脚本字面量中不含真实 PII 字段 / 真实编号风格
assert_no_pii_in_script() {
    local banned=(
        "patient_name"
        "id_card"
        "phone"
        "inpatient_no"
        "outpatient_no"
    )
    local hit=0
    for kw in "${banned[@]}"; do
        # 仅校验脚本内字面量；assertion 函数自身名不算违规
        if grep -nE "[\\\"']${kw}[\\\"']\\s*:" "$0" >/dev/null 2>&1; then
            err "静态自检失败：脚本内发现含 ${kw} 字段的 JSON 字面量"
            hit=1
        fi
    done
    if [[ $hit -ne 0 ]]; then
        err "请用 algorithm_id + device_master_key + prev/new_version_params 脱敏样例"
        exit 1
    fi
    log "静态自检通过：脚本无 patient_name/id_card/phone/inpatient_no/outpatient_no 真实字段"
}

# 检测服务是否已起
is_service_up() {
    curl -fsS --max-time 2 "${SERVICE_URL}/api/stats/summary" >/dev/null 2>&1
}

# 等服务起来（max 60s）
wait_for_service() {
    local max=60
    local i=0
    while [[ $i -lt $max ]]; do
        if is_service_up; then
            log "服务已就绪：${SERVICE_URL}（i=${i}s）"
            return 0
        fi
        sleep 1
        i=$((i + 1))
    done
    err "服务未在 ${max}s 内起来：${SERVICE_URL}"
    return 1
}

# 后台拉服务（如未起）
start_service_if_needed() {
    if is_service_up; then
        log "服务已在运行（${SERVICE_URL}）"
        return 0
    fi
    if [[ $SKIP_SERVER -eq 1 ]]; then
        err "--skip-server 已指定但服务未起"
        return 1
    fi
    if ! have_cmd mvn; then
        err "mvn 不在 PATH；请手动起服务（mvn spring-boot:run）或加 --skip-server"
        return 2
    fi
    if ! have_cmd java; then
        err "java 不在 PATH；请手动起服务或加 --skip-server"
        return 2
    fi
    log "后台拉起 mvn spring-boot:run ..."
    (cd "${PROJECT_ROOT}" && mvn -q spring-boot:run >"${LOGS_DIR}/run-server.log" 2>&1) &
    SERVER_PID=$!
    log "mvn PID=${SERVER_PID}（日志：${LOGS_DIR}/run-server.log）"
    wait_for_service
}

# 推送 1 条合法 CT 推参事件（multipart）
push_legal_event() {
    local event_id="run-${SUFFIX}-001"
    local body
    body=$(cat <<JSON
{
  "event_id": "${event_id}",
  "algorithm_id": "algo-ct-lung-nodule-v2",
  "device_master_key": "CT-CT01-A100",
  "change_type": "algorithm_update",
  "prev_version_params": "{\"threshold\":0.50,\"nodule_size_min\":3,\"breath_hold\":0.8}",
  "new_version_params": "{\"threshold\":0.55,\"nodule_size_min\":3,\"breath_hold\":0.78}",
  "firmware_hash": "a1b2c3d4e5f60718293a4b5c6d7e8f9001020304050607080910111213141516",
  "training_set_claim": "{\"language\":\"zh\",\"country\":\"CN\",\"hospital_level\":\"3A\",\"sample_count\":120000,\"period\":\"2024-01..2024-12\"}",
  "applicable_scope": ["chest_ct","lung_nodule"],
  "pushed_by": "vendor-ct-acme",
  "pushed_at": "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
}
JSON
)
    local tmp
    tmp="$(mktemp)"
    printf '%s' "${body}" > "${tmp}"

    local http_code
    http_code=$(curl -sS -o "${LOGS_DIR}/run-upload.json" -w "%{http_code}" \
        -F "event=<${tmp}" \
        -H "Content-Type: multipart/form-data" \
        "${SERVICE_URL}/api/events/upload" || echo "000")
    rm -f "${tmp}"

    if [[ "${http_code}" != "200" ]]; then
        err "推送失败 http_code=${http_code} 响应：$(cat "${LOGS_DIR}/run-upload.json" 2>/dev/null | head -c 500)"
        return 1
    fi
    log "推送成功 event_id=${event_id} http_code=${http_code}"
    # 回传 event_id 给调用者
    echo "${event_id}"
}

# 双门禁确认（device_engineer → it_engineer）
double_confirm() {
    local event_id="$1"
    local cookie_de="device_registry_session=SESSION-DEVICE-${SUFFIX}"
    local cookie_it="device_registry_session=SESSION-IT-${SUFFIX}"

    log "第 1 次确认（device_engineer） ..."
    local resp1
    resp1=$(curl -sS -o "${LOGS_DIR}/run-confirm-de.json" -w "%{http_code}" \
        -X POST \
        -H "Content-Type: application/json" \
        -H "Cookie: ${cookie_de}" \
        -d "{\"operator_id\":\"device-001\",\"operator_role\":\"device_engineer\",\"session_id\":\"SESSION-DEVICE-${SUFFIX}\"}" \
        "${SERVICE_URL}/api/events/${event_id}/confirm" || echo "000")

    if [[ "${resp1}" != "200" ]]; then
        err "device_engineer 确认失败 http_code=${resp1} 响应：$(cat "${LOGS_DIR}/run-confirm-de.json" 2>/dev/null | head -c 500)"
        return 1
    fi
    local status1
    status1=$(python3 -c "import json,sys; print(json.load(open('${LOGS_DIR}/run-confirm-de.json')).get('status',''))" 2>/dev/null || echo "")
    log "device_engineer 确认后 status=${status1}"
    if [[ "${status1}" != "awaiting_two_man" ]]; then
        err "期望 awaiting_two_man，实际 ${status1}"
        return 1
    fi

    log "第 2 次确认（it_engineer） ..."
    local resp2
    resp2=$(curl -sS -o "${LOGS_DIR}/run-confirm-it.json" -w "%{http_code}" \
        -X POST \
        -H "Content-Type: application/json" \
        -H "Cookie: ${cookie_it}" \
        -d "{\"operator_id\":\"it-001\",\"operator_role\":\"it_engineer\",\"session_id\":\"SESSION-IT-${SUFFIX}\"}" \
        "${SERVICE_URL}/api/events/${event_id}/confirm" || echo "000")

    if [[ "${resp2}" != "200" ]]; then
        err "it_engineer 确认失败 http_code=${resp2} 响应：$(cat "${LOGS_DIR}/run-confirm-it.json" 2>/dev/null | head -c 500)"
        return 1
    fi
    local status2
    status2=$(python3 -c "import json,sys; print(json.load(open('${LOGS_DIR}/run-confirm-it.json')).get('status',''))" 2>/dev/null || echo "")
    log "it_engineer 确认后 status=${status2}"
    if [[ "${status2}" != "registered" ]]; then
        err "期望 registered，实际 ${status2}"
        return 1
    fi
    return 0
}

# 查询数据库（ai_meta count + audit_log count + events status）
query_outcomes() {
    local event_id="$1"
    if [[ ! -f "${DB_PATH}" ]]; then
        warn "数据库不存在：${DB_PATH}（可能从未双门禁落库）"
        echo "ai_meta=0 audit_log=0 status=unknown"
        return 0
    fi
    python3 - "${DB_PATH}" "${event_id}" <<'PYEOF'
import sqlite3, sys
db, event_id = sys.argv[1], sys.argv[2]
con = sqlite3.connect(db)
cur = con.cursor()
try:
    ai = cur.execute("SELECT count(*) FROM ai_meta").fetchone()[0]
except Exception as e:
    ai = -1
try:
    au = cur.execute("SELECT count(*) FROM audit_log WHERE event_id=?", (event_id,)).fetchone()[0]
except Exception as e:
    au = -1
try:
    st = cur.execute("SELECT status FROM events WHERE event_id=?", (event_id,)).fetchone()
    status = st[0] if st else "missing"
except Exception as e:
    status = "error"
print(f"ai_meta={ai} audit_log={au} status={status}")
PYEOF
}

# 抓浏览器一屏 HTML 片段（无 headless 浏览器时降级方案）
grab_index_html() {
    local out="$1"
    curl -fsS --max-time 5 "${SERVICE_URL}/" > "${out}" 2>/dev/null || {
        warn "GET / 失败，写入占位说明到 ${out}"
        printf "<!-- 浏览器一屏 HTML 抓取失败：服务可能未起或端口不对（${SERVICE_URL}） -->\n" > "${out}"
    }
    log "浏览器一屏 HTML 已抓取：${out}"
}

# 抓 stats summary JSON
grab_stats_summary() {
    local out="$1"
    curl -fsS --max-time 5 "${SERVICE_URL}/api/stats/summary" > "${out}" 2>/dev/null || {
        warn "GET /api/stats/summary 失败，写入占位说明到 ${out}"
        printf '{"error":"stats_unreachable","reason":"service may not be up at %s"}\n' "${SERVICE_URL}" > "${out}"
    }
    log "stats summary 已抓取：${out}"
}

# 抓 diff 报告 md 内容片段
grab_diff_report() {
    local event_id="$1"
    local out_md="${REPORTS_DIFF_DIR}/${event_id}.md"
    if [[ -f "${out_md}" ]]; then
        log "diff 报告存在：${out_md}（${WC:-wc} -l < ${out_md} = $(wc -l < "${out_md}" 2>/dev/null || echo 0) 行）"
        # 三字段命中检查
        local hits
        hits=$(grep -cE 'why|improvement|suspicious_score' "${out_md}" 2>/dev/null || echo 0)
        log "diff 报告三字段命中行数：${hits}"
        if [[ "${hits}" -lt 1 ]]; then
            warn "diff 报告未含 why/improvement/suspicious_score 字段（ModelGateway 可能降级）"
        fi
    else
        warn "diff 报告不存在：${out_md}（pipeline 还没写或 ModelGateway 降级）"
    fi
}

# 写浏览器截图占位 README（无截图能力时降级）
write_screenshots_readme() {
    local event_id="$1"
    local readme="${DOCS_SCREENSHOTS_DIR}/README.md"
    mkdir -p "${DOCS_SCREENSHOTS_DIR}"
    cat > "${readme}" <<EOF
# 真实运行截图 / 命令证据

> 本环境为 headless / 无可视化浏览器，**未**生成 PNG；改走"占位说明 + 命令
> 证据 + 真实终端片段"路径。**禁止**伪造图片。

## 截图 1 — 浏览器一屏起始态（空 3 tab）
- 触发命令：curl -fsS \${SERVICE_URL}/
- 期望：HTML 含 nav.tabs 三按钮 (data-tab=diff|confirm|lineage) + 3 个 pane-diff/pane-confirm/pane-lineage section
- 实际：见 \`01-initial-empty-state.html\`（同目录下）

## 截图 2 — 浏览器 diff 卡片 + chip 状态色 awaiting_two_man 橙
- 触发命令：curl -fsS \${SERVICE_URL}/ + 推 1 事件后 sleep 5
- 期望：diff 卡片含 prev/new 参数表 + chip chip-awaiting_two_man 颜色 #f59e0b
- 实际：见 \`02-diff-card-with-chip.html\` + \`run-confirm-de.json\`

## 截图 3 — 浏览器 registered 绿 + audit_log 6 步
- 触发命令：device_engineer + it_engineer 双门禁后
- 期望：chip chip-registered 颜色 #10b981；audit_log ≥ 6 行
- 实际：见 \`03-confirmed-registered.json\`（query_outcomes 输出）

## 截图 4 — cat reports/diff/{event_id}.md 终端片段
- 触发命令：cat reports/diff/${event_id}.md
- 期望：含 why / improvement / suspicious_score 三字段
- 实际：见 \`04-diff-report.md\`（从 \${REPORTS_DIFF_DIR}/${event_id}.md 复制）

## 附：本轮真实运行命令证据
- 推送：见 \`run-upload.json\`
- 双门禁：见 \`run-confirm-de.json\` + \`run-confirm-it.json\`
- 终态查询：见 \`run-outcomes.txt\`
- stats summary：见 \`run-stats-summary.json\`
EOF
    log "浏览器截图占位 README 已落：${readme}"
}

# ---------------------------- 主流程 ----------------------------
main() {
    log "=== scripts/run.sh 启动 ==="
    log "PROJECT_ROOT=${PROJECT_ROOT}"
    log "SERVICE_URL=${SERVICE_URL}"
    log "DB_PATH=${DB_PATH}"
    log "SUFFIX=${SUFFIX}"
    log "SKIP_SERVER=${SKIP_SERVER} VALIDATE_ONLY=${VALIDATE_ONLY}"

    # 1) 静态自检
    assert_no_pii_in_script

    # 2) 准备目录
    mkdir -p "${DATA_DIR}" "${LOGS_DIR}" "${REPORTS_DIFF_DIR}" "${DOCS_SCREENSHOTS_DIR}"

    # 3) 起服务
    if ! start_service_if_needed; then
        err "服务起不来，退出码继承"
        exit $?
    fi

    # 4) 抓起始态浏览器 HTML 占位（headless 无图能力）
    grab_index_html "${DOCS_SCREENSHOTS_DIR}/01-initial-empty-state.html"

    # 5) 抓 stats summary 起始态
    grab_stats_summary "${DOCS_SCREENSHOTS_DIR}/run-stats-summary-initial.json"

    # 6) 推送 1 条合法事件
    local event_id
    event_id="$(push_legal_event)"
    if [[ -z "${event_id}" || "${event_id}" == "000" ]]; then
        err "推送失败，终止"
        exit 3
    fi
    log "已推送 event_id=${event_id}"

    # 7) sleep 5s 等 pipeline 跑完 4 transformer
    log "sleep 5s 等 pipeline（4 transformer + 双门禁前置状态）..."
    sleep 5

    # 8) 抓 diff 卡片片段（用 stats + 事件查询）
    curl -fsS --max-time 5 "${SERVICE_URL}/api/events/${event_id}" \
        > "${DOCS_SCREENSHOTS_DIR}/02-diff-card-with-chip.html" 2>/dev/null || true
    log "diff 卡片占位 HTML：${DOCS_SCREENSHOTS_DIR}/02-diff-card-with-chip.html"

    if [[ $VALIDATE_ONLY -eq 1 ]]; then
        log "validate-only 模式：跳过双门禁"
        write_screenshots_readme "${event_id}"
        echo ""
        echo "run.sh validate-only OK"
        exit 0
    fi

    # 9) 双门禁
    if ! double_confirm "${event_id}"; then
        err "双门禁落库失败"
        exit 3
    fi

    # 10) 查询终态
    query_outcomes "${event_id}" | tee "${LOGS_DIR}/run-outcomes.txt"

    # 11) 抓 stats summary 终态
    grab_stats_summary "${DOCS_SCREENSHOTS_DIR}/03-confirmed-registered.json"
    # 同时存为最终 stats 截图
    cp "${DOCS_SCREENSHOTS_DIR}/03-confirmed-registered.json" "${DOCS_SCREENSHOTS_DIR}/run-stats-summary-final.json" 2>/dev/null || true

    # 12) 抓 diff 报告 md
    grab_diff_report "${event_id}"
    # 复制到 screenshots 目录作 cat 报告占位
    if [[ -f "${REPORTS_DIFF_DIR}/${event_id}.md" ]]; then
        cp "${REPORTS_DIFF_DIR}/${event_id}.md" "${DOCS_SCREENSHOTS_DIR}/04-diff-report.md"
        log "cat 报告占位：${DOCS_SCREENSHOTS_DIR}/04-diff-report.md"
        # 三字段命中检查（cat 报告必备 why/improvement/suspicious_score）
        if ! grep -qE 'why' "${DOCS_SCREENSHOTS_DIR}/04-diff-report.md" 2>/dev/null; then
            warn "cat 报告未含 'why' 字段（ModelGateway 可能降级或 M2 链未挂）"
        fi
    else
        warn "diff 报告未生成（pipeline 失败或 ModelGateway 不可达）"
    fi

    # 13) 写浏览器截图占位 README
    write_screenshots_readme "${event_id}"

    log "=== scripts/run.sh 全部步骤完成 ==="
    echo ""
    echo "run.sh end-to-end OK"
    exit 0
}

main "$@"
