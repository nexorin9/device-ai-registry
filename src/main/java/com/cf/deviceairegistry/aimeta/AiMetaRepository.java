package com.cf.deviceairegistry.aimeta;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * ai_meta 表仓储 —— 双人门禁齐全后写入 AI 算法快照（参数 + 适用场景 + 确认人）。
 *
 * <p>写入语义：</p>
 * <ul>
 *   <li>仅 registered 状态（TwoManConfirmAction 触发）会写本表</li>
 *   <li>UNIQUE (algorithm_id, device_master_key, registered_at) —— 同算法同设备同一确认时刻
 *       不会重复落库（业务上几乎不可能：registered_at 秒级精度，但兜底）</li>
 *   <li>复合幂等键（event_id, algorithm_id, device_master_key, prev_hash）由 events 表 UNIQUE
 *       INDEX 兜底；ai_meta 自身不再加 UNIQUE（registered_at 允许相同，靠 events 表 UNIQUE 去重）</li>
 * </ul>
 *
 * <p>查询语义：</p>
 * <ul>
 *   <li>{@link #findByAlgorithmIdLatest} —— ParamDriftTransformer 拉上一版基线</li>
 * </ul>
 */
@Repository
public class AiMetaRepository {

    private final JdbcTemplate jdbc;

    public AiMetaRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 写入一条 AI 算法快照。两边都点齐后由 TwoManConfirmAction 在 SQLite 事务中调用。
     */
    public void insert(AiMetaRow row) {
        String sql = """
                INSERT INTO ai_meta (
                    algorithm_id, device_master_key, change_type,
                    prev_version_params, new_version_params, prev_hash,
                    firmware_hash, applicable_scope, registered_at,
                    confirmed_by_device, confirmed_by_it, event_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        jdbc.update(sql,
                row.algorithmId(),
                row.deviceMasterKey(),
                row.changeType(),
                row.prevVersionParams(),
                row.newVersionParams(),
                row.prevHash(),
                row.firmwareHash(),
                row.applicableScope(),
                row.registeredAt(),
                row.confirmedByDevice(),
                row.confirmedByIt(),
                row.eventId());
    }

    /**
     * 按 algorithm_id 取最新一条已注册快照（registered_at DESC）。
     * ParamDriftTransformer 用：与新入参对比算 drift ratio。
     */
    public Optional<AiMetaRow> findByAlgorithmIdLatest(String algorithmId) {
        String sql = """
                SELECT algorithm_id, device_master_key, change_type,
                       prev_version_params, new_version_params, prev_hash,
                       firmware_hash, applicable_scope, registered_at,
                       confirmed_by_device, confirmed_by_it, event_id
                FROM ai_meta
                WHERE algorithm_id = ?
                ORDER BY registered_at DESC
                LIMIT 1
                """;
        try {
            AiMetaRow row = jdbc.queryForObject(sql, (rs, rn) -> new AiMetaRow(
                    rs.getString("algorithm_id"),
                    rs.getString("device_master_key"),
                    rs.getString("change_type"),
                    rs.getString("prev_version_params"),
                    rs.getString("new_version_params"),
                    rs.getString("prev_hash"),
                    rs.getString("firmware_hash"),
                    rs.getString("applicable_scope"),
                    rs.getString("registered_at"),
                    rs.getString("confirmed_by_device"),
                    rs.getString("confirmed_by_it"),
                    rs.getString("event_id")
            ), algorithmId);
            return Optional.ofNullable(row);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    /**
     * 取 algorithm_id 下所有已注册快照（按 registered_at DESC）。
     * lineage 模块用：构建算法演进图。
     */
    public List<AiMetaRow> findByAlgorithmIdAll(String algorithmId) {
        String sql = """
                SELECT algorithm_id, device_master_key, change_type,
                       prev_version_params, new_version_params, prev_hash,
                       firmware_hash, applicable_scope, registered_at,
                       confirmed_by_device, confirmed_by_it, event_id
                FROM ai_meta
                WHERE algorithm_id = ?
                ORDER BY registered_at DESC
                """;
        return jdbc.query(sql, (rs, rn) -> new AiMetaRow(
                rs.getString("algorithm_id"),
                rs.getString("device_master_key"),
                rs.getString("change_type"),
                rs.getString("prev_version_params"),
                rs.getString("new_version_params"),
                rs.getString("prev_hash"),
                rs.getString("firmware_hash"),
                rs.getString("applicable_scope"),
                rs.getString("registered_at"),
                rs.getString("confirmed_by_device"),
                rs.getString("confirmed_by_it"),
                rs.getString("event_id")
        ), algorithmId);
    }

    /**
     * 计数（时间窗口 / 总数）—— StatsController 用。
     */
    public long count() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM ai_meta", Long.class);
        return n == null ? 0L : n;
    }

    /**
     * ai_meta 表行镜像（区别于 events / ai_meta 各自的 DTO）。
     */
    public record AiMetaRow(
            String algorithmId,
            String deviceMasterKey,
            String changeType,
            String prevVersionParams,
            String newVersionParams,
            String prevHash,
            String firmwareHash,
            String applicableScope,
            String registeredAt,
            String confirmedByDevice,
            String confirmedByIt,
            String eventId
    ) {
    }
}
