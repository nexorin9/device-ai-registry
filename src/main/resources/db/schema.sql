-- 医疗设备 AI 算法可信注册与变更追溯系统 —— SQLite 数据库 schema
--
-- 5 张表：events（事件主表，6 态生命周期） / ai_meta（已注册的 AI 算法快照）
--       / audit_log（6 步结构化审计） / call_log（调用模式异常检测滑动窗口）
--       / trace_requests（lineage DAG 构建任务）
--
-- 字段红线：5 张表都禁止出现 patient_name / id_card / phone / inpatient_no / outpatient_no；
--          events 表对入站 JSON 做 RedLineValidator 扫描；lineage 报告生成后断言无患者字段。
--
-- 状态机：events.status ∈ {queued, filtered, transforming, action_triggering, registered, awaiting_two_man, dlq}
--   queued             入队后初始态
--   filtered           经 RedLineValidator 命中红线（落 DLQ，**不**写 events，仅记 failed_events.log）
--   transforming       任一 Transformer 处理中
--   action_triggering  Transformer 链全过，进入 Action 链处理中
--   registered         双人门禁齐全 + ai_meta 落库完成
--   awaiting_two_man   Transformer 链全过 + 任一 Action 还在等人点确认
--   dlq                任意 Transformer 拦截 / Action 异常 / DLQ 写入完成

-- 1. events：事件主表（入队 + 状态机）
CREATE TABLE IF NOT EXISTS events (
    event_id              TEXT PRIMARY KEY,             -- 厂商推送端给的客户端事件 ID（缺省 UUID 生成）
    algorithm_id          TEXT NOT NULL,                -- 设备厂商算法 ID
    device_master_key     TEXT NOT NULL,                -- 设备主键（厂商约定：CT-/MR-/MONITOR-/ANES- 前缀）
    change_type           TEXT NOT NULL,                -- 推送类型：algorithm_update / firmware_push / rollback
    prev_version_params   TEXT,                          -- 上版本参数 JSON 快照；rollback 可为空
    new_version_params    TEXT NOT NULL,                -- 新版本参数 JSON 快照
    prev_hash             TEXT,                          -- prev_version_params SHA-256；幂等键 4 元组之一
    firmware_hash         TEXT,                          -- 固件 SHA-256（仅 firmware_push 必填，其余允许为空）
    training_set_claim    TEXT,                          -- 厂商声明的训练集（描述文本，可空）
    applicable_scope      TEXT,                          -- 适用场景 JSON 数组（可空）
    pushed_by             TEXT NOT NULL,                -- 推送人 / 厂商系统 ID
    pushed_at             TEXT NOT NULL,                -- 厂商侧推送时间（ISO-8601）
    enqueued_at           TEXT NOT NULL,                -- 本服务入队时间（ISO-8601，UTC）
    two_man_confirmed_at  TEXT,                          -- 双人齐点时间（仅 registered 状态有值）
    status                TEXT NOT NULL,                 -- 6 态生命周期
    suspicious_score      REAL DEFAULT 0.0,             -- 累计可疑分（取 transformer 链 max）
    dlq_reason             TEXT                          -- 落 DLQ 的具体原因（枚举）
);

CREATE INDEX IF NOT EXISTS idx_events_algorithm_device ON events (algorithm_id, device_master_key);
CREATE INDEX IF NOT EXISTS idx_events_status ON events (status);
CREATE INDEX IF NOT EXISTS idx_events_enqueued_at ON events (enqueued_at);

-- 复合幂等键：同 (event_id, algorithm_id, device_master_key, prev_hash) 不重复落库
CREATE UNIQUE INDEX IF NOT EXISTS idx_events_idempotency
    ON events (event_id, algorithm_id, device_master_key, prev_hash);

-- 2. ai_meta：双人门禁齐全后写库的算法快照
CREATE TABLE IF NOT EXISTS ai_meta (
    id                    INTEGER PRIMARY KEY AUTOINCREMENT,
    algorithm_id          TEXT NOT NULL,
    device_master_key     TEXT NOT NULL,
    change_type           TEXT NOT NULL,
    prev_version_params   TEXT,
    new_version_params    TEXT NOT NULL,
    prev_hash             TEXT,
    firmware_hash         TEXT,
    applicable_scope      TEXT,
    registered_at         TEXT NOT NULL,
    confirmed_by_device   TEXT,                          -- 设备科确认人 operator_id
    confirmed_by_it       TEXT,                          -- 信息科确认人 operator_id
    event_id              TEXT NOT NULL,
    UNIQUE (algorithm_id, device_master_key, registered_at)
);

CREATE INDEX IF NOT EXISTS idx_ai_meta_algorithm ON ai_meta (algorithm_id);
CREATE INDEX IF NOT EXISTS idx_ai_meta_device ON ai_meta (device_master_key);

-- 3. audit_log：6 步结构化审计（worker + event_id + algorithm_id + suspicious_score + operator + occurred_at + step）
CREATE TABLE IF NOT EXISTS audit_log (
    id                    INTEGER PRIMARY KEY AUTOINCREMENT,
    step                  TEXT NOT NULL,                -- 10 step 枚举
    worker                TEXT NOT NULL,                -- 责任组件
    event_id              TEXT,
    algorithm_id          TEXT,
    device_master_key     TEXT,
    suspicious_score      REAL,
    operator_id           TEXT,
    operator_role         TEXT,
    payload               TEXT,                          -- JSON 字符串
    occurred_at           TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_audit_log_event_id ON audit_log (event_id);
CREATE INDEX IF NOT EXISTS idx_audit_log_step ON audit_log (step);
CREATE INDEX IF NOT EXISTS idx_audit_log_occurred_at ON audit_log (occurred_at);

-- 4. call_log：调用模式异常检测滑动窗口（CallPatternTransformer 用）
CREATE TABLE IF NOT EXISTS call_log (
    id                    INTEGER PRIMARY KEY AUTOINCREMENT,
    algorithm_id          TEXT NOT NULL,
    device_master_key     TEXT NOT NULL,
    result_code           INTEGER NOT NULL,             -- 0 成功 / 非零失败（含 5xx 等）
    latency_ms            INTEGER,
    called_at             TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_call_log_algo_device_time
    ON call_log (algorithm_id, device_master_key, called_at);

-- 5. trace_requests：lineage DAG 构建任务（异步）
CREATE TABLE IF NOT EXISTS trace_requests (
    trace_id              TEXT PRIMARY KEY,
    event_id              TEXT NOT NULL,
    since                 TEXT,
    until                 TEXT,
    status                TEXT NOT NULL,                -- queued / running / done / failed
    report_md_path         TEXT,
    report_csv_path        TEXT,
    error_message         TEXT,
    requested_at          TEXT NOT NULL,
    finished_at           TEXT
);

CREATE INDEX IF NOT EXISTS idx_trace_requests_status ON trace_requests (status);
CREATE INDEX IF NOT EXISTS idx_trace_requests_event_id ON trace_requests (event_id);