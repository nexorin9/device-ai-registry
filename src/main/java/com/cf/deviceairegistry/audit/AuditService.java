package com.cf.deviceairegistry.audit;

import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.event.EventRepository;
import com.cf.deviceairegistry.transformer.TransformerResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;

/**
 * 结构化审计写入器 —— 把 M2 守门链 / 后续 action 链 / 流水线 worker / 双门禁的关键动作
 * 全部写入 audit_log 表。
 *
 * <h3>10 step 枚举（与 schema.sql audit_log.step 字段约束一致）</h3>
 * <ol>
 *   <li>{@link #STEP_UPLOADED} —— 事件被接收（EventController 入口）</li>
 *   <li>{@link #STEP_TRANSFORMER_PASSED} —— Transformer 通过（1 个 step 记 1 个 transformer 名）</li>
 *   <li>{@link #STEP_TRANSFORMER_FAILED} —— Transformer 拒收（事件入 DLQ）</li>
 *   <li>{@link #STEP_AWAITING_TWO_MAN} —— 事件切到 awaiting_two_man 等双人门禁</li>
 *   <li>{@link #STEP_DEVICE_ENGINEER_CONFIRMED} —— 设备科已点确认</li>
 *   <li>{@link #STEP_IT_ENGINEER_CONFIRMED} —— 信息科已点确认</li>
 *   <li>{@link #STEP_REGISTERED} —— 双门禁齐全 + 写 ai_meta 成功</li>
 *   <li>{@link #STEP_DLQ_APPENDED} —— DLQ 写入完成（与 transformer_failed / action_reject 配套）</li>
 *   <li>{@link #STEP_MODEL_UNREACHABLE} —— 大模型不可达（ModelGateway 兜底）</li>
 *   <li>{@link #STEP_LINEAGE_DONE} —— lineage DAG 构建完成</li>
 * </ol>
 *
 * <h3>字段规范</h3>
 * <ul>
 *   <li>step / worker / event_id / algorithm_id / device_master_key —— 业务实体三件套</li>
 *   <li>suspicious_score —— 0.0–1.0 连续可疑分</li>
 *   <li>operator_id / operator_role —— 双门禁确认人（双门禁步骤时填）</li>
 *   <li>payload —— JSON 字符串，附 step 专属上下文</li>
 *   <li>occurred_at —— ISO-8601 UTC 时间戳（服务端落库）</li>
 * </ul>
 *
 * <p>写库失败不阻断主流程；只 log error，由 PipelineThread 重试或人工补录。</p>
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    // ===== 10 步枚举（与 schema.sql 字段约束 + Task 16/17 验收对齐） =====

    public static final String STEP_UPLOADED = "uploaded";
    public static final String STEP_TRANSFORMER_PASSED = "transformer_passed";
    public static final String STEP_TRANSFORMER_FAILED = "transformer_failed";
    public static final String STEP_AWAITING_TWO_MAN = "awaiting_two_man";
    public static final String STEP_DEVICE_ENGINEER_CONFIRMED = "device_engineer_confirmed";
    public static final String STEP_IT_ENGINEER_CONFIRMED = "it_engineer_confirmed";
    public static final String STEP_REGISTERED = "registered";
    public static final String STEP_DLQ_APPENDED = "dlq_appended";
    public static final String STEP_MODEL_UNREACHABLE = "model_unreachable";
    public static final String STEP_LINEAGE_DONE = "lineage_done";

    /** 全部 step 常量集合（运维脚本 / 测试用） */
    public static final java.util.List<String> ALL_STEPS = java.util.List.of(
            STEP_UPLOADED,
            STEP_TRANSFORMER_PASSED,
            STEP_TRANSFORMER_FAILED,
            STEP_AWAITING_TWO_MAN,
            STEP_DEVICE_ENGINEER_CONFIRMED,
            STEP_IT_ENGINEER_CONFIRMED,
            STEP_REGISTERED,
            STEP_DLQ_APPENDED,
            STEP_MODEL_UNREACHABLE,
            STEP_LINEAGE_DONE
    );

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();

    public AuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ==================== 步骤级便捷方法 ====================

    /**
     * 记录事件接收。
     */
    public void recordUploaded(Event event, String worker) {
        String payload = toJson(Map.of(
                "event_id", event == null ? null : event.eventId(),
                "algorithm_id", event == null ? null : event.algorithmId(),
                "device_master_key", event == null ? null : event.deviceMasterKey()
        ));
        recordAction(STEP_UPLOADED, worker,
                event == null ? null : event.eventId(),
                event == null ? null : event.algorithmId(),
                event == null ? null : event.deviceMasterKey(),
                0.0, null, null, payload);
    }

    /**
     * 记录单个 Transformer 通过。
     */
    public void recordTransformerPassed(Event event, String transformerName, Double suspiciousScore) {
        String payload = toJson(Map.of("transformer", transformerName));
        recordAction(STEP_TRANSFORMER_PASSED, transformerName,
                event == null ? null : event.eventId(),
                event == null ? null : event.algorithmId(),
                event == null ? null : event.deviceMasterKey(),
                suspiciousScore == null ? 0.0 : suspiciousScore,
                null, null, payload);
    }

    /**
     * 记录 Transformer 拒收（事件入 DLQ）。
     */
    public void recordTransformFailed(Event event, String transformerName,
                                      TransformerResult.DlqReason dlqReason, String reason) {
        String payload = toJson(Map.of(
                "transformer", transformerName,
                "dlqReason", dlqReason == null ? null : dlqReason.name(),
                "reason", reason
        ));
        recordAction(STEP_TRANSFORMER_FAILED, transformerName,
                event == null ? null : event.eventId(),
                event == null ? null : event.algorithmId(),
                event == null ? null : event.deviceMasterKey(),
                1.0, null, null, payload);
    }

    /**
     * 记录事件切到 awaiting_two_man 状态。
     */
    public void recordAwaitingTwoMan(Event event, String worker, String operatorId, String operatorRole) {
        String payload = toJson(Map.of(
                "event_id", event == null ? null : event.eventId(),
                "operator_id", operatorId,
                "operator_role", operatorRole
        ));
        recordAction(STEP_AWAITING_TWO_MAN, worker,
                event == null ? null : event.eventId(),
                event == null ? null : event.algorithmId(),
                event == null ? null : event.deviceMasterKey(),
                event == null ? 0.0 : 0.0,
                operatorId, operatorRole, payload);
    }

    /**
     * 记录单角色点击确认（设备科 or 信息科任一）。
     *
     * @param isDevice true=device_engineer 步 / false=it_engineer 步
     */
    public void recordTwoManConfirmed(Event event, String worker, String operatorId, String operatorRole,
                                      boolean isDevice) {
        String step = isDevice ? STEP_DEVICE_ENGINEER_CONFIRMED : STEP_IT_ENGINEER_CONFIRMED;
        String payload = toJson(Map.of(
                "event_id", event == null ? null : event.eventId(),
                "operator_id", operatorId,
                "operator_role", operatorRole,
                "kind", isDevice ? "device" : "it"
        ));
        recordAction(step, worker,
                event == null ? null : event.eventId(),
                event == null ? null : event.algorithmId(),
                event == null ? null : event.deviceMasterKey(),
                0.0, operatorId, operatorRole, payload);
    }

    /**
     * 记录双门禁齐全 + ai_meta 已写。
     */
    public void recordRegistered(Event event, String worker, String deviceOp, String itOp) {
        String payload = toJson(Map.of(
                "event_id", event == null ? null : event.eventId(),
                "confirmed_by_device", deviceOp,
                "confirmed_by_it", itOp,
                "two_man_complete", true
        ));
        recordAction(STEP_REGISTERED, worker,
                event == null ? null : event.eventId(),
                event == null ? null : event.algorithmId(),
                event == null ? null : event.deviceMasterKey(),
                0.0, deviceOp, "device_engineer", payload);
    }

    /**
     * 记录 DLQ 写入（与 transformer_failed / action_reject 配套；用于追溯 DLQ 落盘时刻）。
     */
    public void recordDlqAppended(String eventId, String algorithmId, String deviceMasterKey,
                                  String worker, String reasonCode) {
        String payload = toJson(Map.of(
                "dlq_reason_code", reasonCode,
                "event_id", eventId
        ));
        recordAction(STEP_DLQ_APPENDED, worker, eventId, algorithmId, deviceMasterKey,
                1.0, null, null, payload);
    }

    /**
     * 记录大模型不可达（ModelGateway 兜底触发）。
     */
    public void recordModelUnreachable(Event event, String worker, String reason) {
        String payload = toJson(Map.of(
                "event_id", event == null ? null : event.eventId(),
                "reason", reason
        ));
        recordAction(STEP_MODEL_UNREACHABLE, worker,
                event == null ? null : event.eventId(),
                event == null ? null : event.algorithmId(),
                event == null ? null : event.deviceMasterKey(),
                1.0, null, null, payload);
    }

    /**
     * 记录 lineage DAG 构建完成。
     */
    public void recordLineageDone(Event event, String worker, String lineagePath) {
        String payload = toJson(Map.of(
                "event_id", event == null ? null : event.eventId(),
                "lineage_path", lineagePath
        ));
        recordAction(STEP_LINEAGE_DONE, worker,
                event == null ? null : event.eventId(),
                event == null ? null : event.algorithmId(),
                event == null ? null : event.deviceMasterKey(),
                0.0, null, null, payload);
    }

    // ==================== 通用入口 ====================

    /**
     * 通用审计写入入口。所有 step 枚举值都必须来自 ALL_STEPS；调用方负责序列化 payload。
     */
    public void recordAction(String step, String worker, String eventId, String algorithmId,
                             String deviceMasterKey, Double suspiciousScore,
                             String operatorId, String operatorRole, String payloadJson) {
        if (step == null || step.isBlank()) {
            log.warn("AuditService.recordAction: step 为空，跳过写入");
            return;
        }
        String sql = """
                INSERT INTO audit_log (
                    step, worker, event_id, algorithm_id, device_master_key,
                    suspicious_score, operator_id, operator_role, payload, occurred_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try {
            jdbc.update(sql,
                    step, worker, eventId, algorithmId, deviceMasterKey,
                    suspiciousScore, operatorId, operatorRole, payloadJson,
                    Instant.now().toString());
        } catch (Exception ex) {
            // audit_log 写失败不阻断主流程
            log.error("AuditService.recordAction: audit_log 写库失败 step={} worker={} event_id={} reason={}",
                    step, worker, eventId, ex.getMessage(), ex);
        }
    }

    /**
     * 按 EventRow 镜像写入（用于事务回滚后补写 / 异步追溯）。
     */
    public void recordAction(String step, String worker, EventRepository.EventRow row,
                             Double suspiciousScore, String operatorId, String operatorRole,
                             String payloadJson) {
        recordAction(step, worker,
                row == null ? null : row.eventId(),
                row == null ? null : row.algorithmId(),
                row == null ? null : row.deviceMasterKey(),
                suspiciousScore, operatorId, operatorRole, payloadJson);
    }

    // ==================== 工具方法 ====================

    private String toJson(Map<String, ?> map) {
        try {
            ObjectNode node = mapper.createObjectNode();
            map.forEach((k, v) -> {
                if (v == null) {
                    node.putNull(k);
                } else {
                    node.putPOJO(k, v);
                }
            });
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            log.warn("AuditService.toJson: payload 序列化失败：{}", e.getMessage());
            return "{}";
        }
    }
}
