package com.cf.deviceairegistry.audit;

import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.model.ModelGatewayException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * M3 ModelGateway 审计写入 —— 每次模型调用（含失败降级）都留痕。
 *
 * <p>写入 audit_log 表，6 字段（沿用 AuditService 表结构）：</p>
 * <ul>
 *   <li>step — 固定 {@code model_gateway_call}</li>
 *   <li>worker — 固定 {@code model_gateway}（与 transformer_failed / action_triggered 等并列）</li>
 *   <li>event_id / algorithm_id / device_master_key — 业务标识</li>
 *   <li>suspicious_score — 模型给出 / 降级 0.5</li>
 *   <li>operator_id / operator_role — 留空（系统调用）</li>
 *   <li>payload — JSON 字符串：调用来源 (M2_Classifier / M3_Action) + request_hash + response_hash + latency_ms + error_type</li>
 *   <li>occurred_at — ISO-8601 UTC</li>
 * </ul>
 *
 * <p>异常处理：DB 写入失败**不**抛回业务层，仅 {@code log.error}，避免审计层反过来
 * 阻塞主流程（审计是 best-effort，不应让 AI 调用失败）。</p>
 */
@Component
public class ModelGatewayAudit {

    private static final Logger log = LoggerFactory.getLogger(ModelGatewayAudit.class);

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public ModelGatewayAudit(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * 记录一次模型调用审计。
     *
     * @param algorithmId  算法 ID（nullable）
     * @param eventId      事件 ID（nullable；M2 Classifier 调用时为空，M3 Action 调用时有值）
     * @param suspiciousScore 可疑分（0.0–1.0；降级场景传 0.5）
     * @param callerTag    调用方标签：{@code M2_Classifier} / {@code M3_Action}
     * @param requestHash  请求体 SHA-256（hex；nullable）
     * @param responseHash 响应体 SHA-256（hex；nullable）
     * @param latencyMs    端到端耗时
     * @param errorType    错误分类（nullable；成功时为 null）
     */
    public void recordCall(String algorithmId,
                           String eventId,
                           double suspiciousScore,
                           String callerTag,
                           String requestHash,
                           String responseHash,
                           long latencyMs,
                           String errorType) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("caller", callerTag);
            payload.put("request_hash", requestHash == null ? "" : requestHash);
            payload.put("response_hash", responseHash == null ? "" : responseHash);
            payload.put("latency_ms", latencyMs);
            payload.put("error_type", errorType == null ? "" : errorType);
            String payloadJson = objectMapper.writeValueAsString(payload);

            jdbcTemplate.update(
                    "INSERT INTO audit_log (step, worker, event_id, algorithm_id, device_master_key, "
                            + "suspicious_score, operator_id, operator_role, payload, occurred_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    "model_gateway_call",        // step
                    "model_gateway",              // worker
                    eventId == null ? "" : eventId,
                    algorithmId == null ? "" : algorithmId,
                    "",                           // device_master_key（系统调用，留空）
                    clamp01(suspiciousScore),
                    "",                           // operator_id（系统调用）
                    "system",                     // operator_role
                    payloadJson,
                    Instant.now().toString()
            );
        } catch (JsonProcessingException e) {
            log.error("ModelGatewayAudit 序列化 payload 失败：caller={} error={}", callerTag, e.getMessage());
        } catch (Exception e) {
            log.error("ModelGatewayAudit 写 audit_log 失败：caller={} error={}", callerTag, e.getMessage());
        }
    }

    private static double clamp01(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0.5;
        if (v < 0.0) return 0.0;
        if (v > 1.0) return 1.0;
        return v;
    }

    /**
     * 记录一次"模型不可达 → 走 FALLBACK_RULE 降级"事件 —— Task 12 新增。
     *
     * <p>与 {@link #recordCall} 的区别：</p>
     * <ul>
     *   <li>{@code step} 字段为 {@code model_unreachable}（独立分类，便于监控告警 / 审计追查）</li>
     *   <li>{@code payload} 含 {@code "model_unreachable": true} 标志位 + 4 类 errorType</li>
     *   <li>直接由业务事件绑定（{@code event_id / algorithm_id / device_master_key} 来自 Event 主键）</li>
     * </ul>
     *
     * <p>业务语义：M3 ModelGateway 在 catch {@link ModelGatewayException} 后调用本方法，
     * 表示"该事件的最终可疑分不由模型给出，需走双门禁人工确认"。</p>
     *
     * <p>事件状态：{@link HttpModelGateway#explainDiff} 不会因降级修改 events.status，
     * 状态机继续走 PipelineThread 推进到 {@code awaiting_two_man}，由后续 Task 13
     * TwoManConfirmAction 完成确认后改写为 {@code registered}。</p>
     *
     * @param event     设备推送的注册/变更事件（可空；空时所有 event 字段留空）
     * @param errorType 模型不可达的具体分类（TIMEOUT / UNAVAILABLE / UNPARSEABLE / VALIDATION_FAILED）
     */
    public void recordModelUnreachable(Event event, ModelGatewayException.ErrorType errorType) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("caller", "M3_Action");
            payload.put("error_type", errorType == null ? "" : errorType.name());
            payload.put("model_unreachable", true);
            payload.put("reason", "模型不可达 → 走 FALLBACK_RULE 路径，需人工双门禁确认");
            String payloadJson = objectMapper.writeValueAsString(payload);

            jdbcTemplate.update(
                    "INSERT INTO audit_log (step, worker, event_id, algorithm_id, device_master_key, "
                            + "suspicious_score, operator_id, operator_role, payload, occurred_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    "model_unreachable",        // step（与 model_gateway_call 区分）
                    "model_gateway",            // worker
                    event == null || event.eventId() == null ? "" : event.eventId(),
                    event == null || event.algorithmId() == null ? "" : event.algorithmId(),
                    event == null || event.deviceMasterKey() == null ? "" : event.deviceMasterKey(),
                    0.5,                        // suspicious_score（降级中等可疑分）
                    "",                         // operator_id（系统调用）
                    "system",                   // operator_role
                    payloadJson,
                    Instant.now().toString()
            );
        } catch (JsonProcessingException e) {
            log.error("ModelGatewayAudit 序列化 model_unreachable payload 失败：error={}", e.getMessage());
        } catch (Exception e) {
            log.error("ModelGatewayAudit 写 model_unreachable audit_log 失败：error={}", e.getMessage());
        }
    }
}
