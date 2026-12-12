package com.cf.deviceairegistry.event;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * events 表仓储。
 *
 * <p>采用 Spring JdbcTemplate + 直写 SQL（不走 JPA），原因：</p>
 * <ul>
 *   <li>SQLite 直连，体量小、调试直接</li>
 *   <li>幂等键命中语义必须显式实现（findByIdempotencyKey 抛 EmptyResultDataAccessException → 落新行）</li>
 *   <li>复合幂等键 4 元组在 (event_id, algorithm_id, device_master_key, prev_hash) UNIQUE INDEX 上 DB 兜底</li>
 * </ul>
 *
 * <p>events.status 6 态 + 1 过滤态 filtered（仅 DLQ 文件留痕，events 表**不**出现该状态的行）。
 * 状态由调用方（如 PipelineThread）写库时主动设置。</p>
 */
@Repository
public class EventRepository {

    private static final Logger log = LoggerFactory.getLogger(EventRepository.class);

    private final JdbcTemplate jdbc;

    public EventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final RowMapper<EventRow> ROW_MAPPER = (rs, rowNum) -> new EventRow(
            rs.getString("event_id"),
            rs.getString("algorithm_id"),
            rs.getString("device_master_key"),
            rs.getString("change_type"),
            rs.getString("prev_version_params"),
            rs.getString("new_version_params"),
            rs.getString("prev_hash"),
            rs.getString("firmware_hash"),
            rs.getString("training_set_claim"),
            rs.getString("applicable_scope"),
            rs.getString("pushed_by"),
            rs.getString("pushed_at"),
            rs.getString("enqueued_at"),
            rs.getString("two_man_confirmed_at"),
            rs.getString("status"),
            rs.getDouble("suspicious_score"),
            rs.getString("dlq_reason")
    );

    /**
     * 入库事件。重复 4 元组幂等键由 DB UNIQUE INDEX 兜底 —— 抛 DuplicateKeyException 时
     * 调用方应回退到 {@link #findByIdempotencyKey} 取已有 event_id。
     */
    public void insert(Event event, String status) {
        String sql = """
                INSERT INTO events (
                    event_id, algorithm_id, device_master_key, change_type,
                    prev_version_params, new_version_params, prev_hash,
                    firmware_hash, training_set_claim, applicable_scope,
                    pushed_by, pushed_at, enqueued_at,
                    status, suspicious_score
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try {
            jdbc.update(sql,
                    event.eventId(),
                    event.algorithmId(),
                    event.deviceMasterKey(),
                    event.changeType(),
                    event.prevVersionParams(),
                    event.newVersionParams(),
                    event.computePrevHash(),
                    event.firmwareHash(),
                    event.trainingSetClaim(),
                    event.applicableScope() == null ? null : String.join(",", event.applicableScope()),
                    event.pushedBy(),
                    event.pushedAt(),
                    Instant.now().toString(),
                    status,
                    0.0
            );
        } catch (DuplicateKeyException dup) {
            log.info("insert 命中复合幂等键：event_id={} algorithm_id={} device={} prev_hash={}",
                    event.eventId(), event.algorithmId(), event.deviceMasterKey(), event.computePrevHash());
            throw dup;
        }
    }

    /**
     * 按 event_id 查询事件。
     */
    public Optional<EventRow> findByEventId(String eventId) {
        String sql = "SELECT * FROM events WHERE event_id = ? LIMIT 1";
        try {
            EventRow row = jdbc.queryForObject(sql, ROW_MAPPER, eventId);
            return Optional.ofNullable(row);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    /**
     * 按复合幂等键 4 元组查询 —— 命中即返回已有 event_id（重复推送语义）。
     */
    public Optional<String> findByIdempotencyKey(String eventId, String algorithmId, String deviceMasterKey, String prevHash) {
        String sql = "SELECT event_id FROM events WHERE event_id=? AND algorithm_id=? AND device_master_key=? AND prev_hash=? LIMIT 1";
        try {
            String id = jdbc.queryForObject(sql, String.class, eventId, algorithmId, deviceMasterKey, prevHash);
            return Optional.ofNullable(id);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    /**
     * 更新事件状态 + 可疑分 + DLQ 原因。
     */
    public void updateStatus(String eventId, String status, Double suspiciousScore, String dlqReason) {
        String sql = "UPDATE events SET status=?, suspicious_score=?, dlq_reason=? WHERE event_id=?";
        jdbc.update(sql, status, suspiciousScore, dlqReason, eventId);
    }

    /**
     * 标记双门禁齐全时刻（仅 registered 状态使用）。
     */
    public void markTwoManConfirmed(String eventId, String operatorDevice, String operatorIt) {
        String sql = """
                UPDATE events
                SET status='registered',
                    two_man_confirmed_at=?,
                    suspicious_score=0.0
                WHERE event_id=?
                """;
        jdbc.update(sql, Instant.now().toString(), eventId);
    }

    /**
     * 拉取指定状态的事件（pipeline 线程轮询）。
     */
    public List<EventRow> findByStatus(String status, int limit) {
        String sql = "SELECT * FROM events WHERE status=? ORDER BY enqueued_at ASC LIMIT ?";
        return jdbc.query(sql, ROW_MAPPER, status, limit);
    }

    /**
     * 时间区间统计：注册总数。
     */
    public long countRegisteredSince(String since, String until) {
        String sql = "SELECT count(*) FROM events WHERE status='registered' AND enqueued_at >= ? AND enqueued_at < ?";
        Long n = jdbc.queryForObject(sql, Long.class, since, until);
        return n == null ? 0L : n;
    }

    /**
     * 时间区间统计：DLQ 总数。
     */
    public long countDlqSince(String since, String until) {
        String sql = "SELECT count(*) FROM events WHERE status='dlq' AND enqueued_at >= ? AND enqueued_at < ?";
        Long n = jdbc.queryForObject(sql, Long.class, since, until);
        return n == null ? 0L : n;
    }

    /**
     * 查 ai_meta 中某 algorithm_id 最新已注册版本的 new_version_params 快照。
     * 用于 ParamDriftTransformer 计算"上一版已注册基线"——若新事件 new_version_params 与之差比
     * 例超过阈值（默认 0.30），落 DLQ（PARAM_DRIFT）。
     *
     * <p>按 registered_at DESC 取第一条；同 algorithm_id + 设备可能在短时间内多次注册，
     * 因此这里只关心"最近一次已准入基线"。</p>
     *
     * @return 最近一次注册时写入的 new_version_params JSON 字符串；无记录则 Optional.empty()
     */
    public Optional<String> findLatestRegisteredParams(String algorithmId) {
        String sql = "SELECT new_version_params FROM ai_meta WHERE algorithm_id = ? ORDER BY registered_at DESC LIMIT 1";
        try {
            String params = jdbc.queryForObject(sql, String.class, algorithmId);
            return Optional.ofNullable(params);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    /**
     * 数据库初始化入口：首次启动时跑 schema.sql 建表。
     * 由 {@link com.cf.deviceairegistry.config.SchemaInitializer} 触发。
     */
    public int executeSchema(String ddl) {
        return jdbc.update(ddl);
    }

    /**
     * 内部 row 镜像（区别于 {@link Event} record —— 这里含全表字段）。
     */
    public record EventRow(
            String eventId,
            String algorithmId,
            String deviceMasterKey,
            String changeType,
            String prevVersionParams,
            String newVersionParams,
            String prevHash,
            String firmwareHash,
            String trainingSetClaim,
            String applicableScope,
            String pushedBy,
            String pushedAt,
            String enqueuedAt,
            String twoManConfirmedAt,
            String status,
            Double suspiciousScore,
            String dlqReason
    ) {
    }
}
