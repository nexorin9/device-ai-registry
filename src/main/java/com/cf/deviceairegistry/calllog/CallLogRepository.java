package com.cf.deviceairegistry.calllog;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

/**
 * call_log 写读仓 —— M2 守门链 CallPatternTransformer 的唯一数据源。
 *
 * <p>表结构（见 {@code src/main/resources/db/schema.sql}）：</p>
 * <pre>
 * CREATE TABLE call_log (
 *     id INTEGER PRIMARY KEY AUTOINCREMENT,
 *     algorithm_id TEXT NOT NULL,
 *     device_master_key TEXT NOT NULL,
 *     result_code INTEGER NOT NULL,   -- 0 = 成功；非 0 = 失败（5xx/超时/解析错）
 *     latency_ms INTEGER,              -- 可空；采样缺失
 *     called_at TEXT NOT NULL          -- ISO 8601 字符串，按字典序即可正确排序
 * );
 * CREATE INDEX idx_call_log_algo_device_time
 *   ON call_log (algorithm_id, device_master_key, called_at);
 * </pre>
 *
 * <p>约定：</p>
 * <ul>
 *   <li>行按 {@code called_at ASC} 返回，方便上游"最新一行视为当前调用、前 N-1 行视为基线"</li>
 *   <li>{@code resultCode=0} 表示成功；非 0（含 4xx / 5xx / 超时）视为失败</li>
 *   <li>写读都走这张表；没有别的影子状态</li>
 * </ul>
 */
@Repository
public class CallLogRepository {

    private final JdbcTemplate jdbc;

    private static final RowMapper<CallLogRow> ROW_MAPPER = (rs, rowNum) -> new CallLogRow(
            rs.getLong("id"),
            rs.getString("algorithm_id"),
            rs.getString("device_master_key"),
            rs.getInt("result_code"),
            rs.getObject("latency_ms") == null ? null : rs.getLong("latency_ms"),
            rs.getString("called_at")
    );

    public CallLogRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 写一行调用结果。
     *
     * @param algorithmId    设备上报的 AI 算法 ID（已过白名单）
     * @param deviceMasterKey 设备唯一标识
     * @param resultCode     0=成功；非 0=失败
     * @param latencyMs      端到端耗时毫秒；可空
     * @param calledAt       ISO 8601 字符串（UTC 形如 2026-10-15T10:00:00Z）
     */
    public void insert(String algorithmId, String deviceMasterKey, int resultCode,
                       Long latencyMs, String calledAt) {
        jdbc.update(
                "INSERT INTO call_log (algorithm_id, device_master_key, result_code, latency_ms, called_at) "
                        + "VALUES (?, ?, ?, ?, ?)",
                algorithmId, deviceMasterKey, resultCode, latencyMs, calledAt
        );
    }

    /**
     * 查 (algorithm_id, device_master_key) 自 {@code since} 以来的全部调用记录，
     * 按 called_at 升序。供 CallPatternTransformer 做滑动窗口 z-score。
     */
    public List<CallLogRow> findByAlgorithmAndDeviceAndSince(String algorithmId,
                                                             String deviceMasterKey,
                                                             Instant since) {
        return jdbc.query(
                "SELECT id, algorithm_id, device_master_key, result_code, latency_ms, called_at "
                        + "FROM call_log "
                        + "WHERE algorithm_id = ? AND device_master_key = ? AND called_at >= ? "
                        + "ORDER BY called_at ASC",
                ROW_MAPPER,
                algorithmId, deviceMasterKey, since.toString()
        );
    }

    /**
     * 统计自 {@code since} 以来 result_code 等于给定值（如 0 / 5xx）的行数。
     * 走 idx_call_log_algo_device_time 索引。
     */
    public long countByResultCode(String algorithmId, String deviceMasterKey,
                                  Instant since, int resultCode) {
        Long c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM call_log "
                        + "WHERE algorithm_id = ? AND device_master_key = ? "
                        + "AND called_at >= ? AND result_code = ?",
                Long.class,
                algorithmId, deviceMasterKey, since.toString(), resultCode
        );
        return c == null ? 0L : c;
    }

    /**
     * call_log 行的不可变快照。Test / 守门节点读基线时直接用本 record，
     * 避免在 Transformer 里再开 ResultSet 解析。
     */
    public record CallLogRow(
            long id,
            String algorithmId,
            String deviceMasterKey,
            int resultCode,
            Long latencyMs,
            String calledAt
    ) {
    }
}
