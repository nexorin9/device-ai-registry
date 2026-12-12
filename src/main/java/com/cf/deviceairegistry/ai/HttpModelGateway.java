package com.cf.deviceairegistry.ai;

import com.cf.deviceairegistry.audit.ModelGatewayAudit;
import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.model.DiffExplanation;
import com.cf.deviceairegistry.model.ModelGatewayException;
import com.cf.deviceairegistry.model.OpenAiClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 真实 OpenAI-compatible HTTP ModelGateway 实现 —— Task 10 核心差异化 3/4 之一。
 *
 * <p>本类以 {@code @Primary} 标记，Spring 注入时优先于 {@link FallbackModelGateway}。
 * 业务层（ClassifierTransformer / M3 Action 链）只依赖 {@link ModelGateway} 接口，
 * 不耦合 OpenAI SDK / 任何特定厂商。</p>
 *
 * <p>两个业务方法：</p>
 * <ul>
 *   <li>{@link #classifyAiReconstruct(String, String)} — 2 参版本，给 M2 ClassifierTransformer。
 *       失败抛 {@link ModelGatewayUnavailable}（与接口契约一致），不返回降级结果。
 *       业务侧（Transformer）走 UNKNOWN + 放行。</li>
 *   <li>{@link #explainDiff(Event)} — 给 M3 Action 链，浏览器面板用。
 *       失败**不**抛异常，返回 {@code source=FALLBACK_RULE} 的降级实例，
 *       Action 链可继续推进，**不**因模型抖动阻塞整条注册流程。</li>
 * </ul>
 *
 * <p>每次调用均通过 {@link ModelGatewayAudit} 写 audit_log，6 字段：
 * worker=model_gateway / event_id / algorithm_id / suspicious_score / operator / occurred_at
 * + 增强元数据 request_hash / response_hash / latency_ms / error_type。</p>
 */
@Component
@Primary
public class HttpModelGateway implements ModelGateway {

    private static final Logger log = LoggerFactory.getLogger(HttpModelGateway.class);

    private final OpenAiClient openAiClient;
    private final ObjectMapper objectMapper;
    private final ModelGatewayAudit audit;

    public HttpModelGateway(OpenAiClient openAiClient,
                            ObjectMapper objectMapper,
                            ModelGatewayAudit audit) {
        this.openAiClient = openAiClient;
        this.objectMapper = objectMapper;
        this.audit = audit;
        log.info("HttpModelGateway 初始化完成（@Primary）：baseUrl={} model={}",
                openAiClient.currentBaseUrl(), openAiClient.currentModel());
    }

    @Override
    public Classification classifyAiReconstruct(String algorithmId, String newVersionParams) {
        long start = System.currentTimeMillis();
        try {
            String system = """
                    你是医疗设备 AI 算法的可信注册审查员。判断厂商推送的参数是否声明"AI 重构"——即：
                    厂商训练集与测试集存在不可忽略分布差异、且模型在生产数据上行为与厂商声明可能不一致。
                    返回严格 JSON：{"ai_reconstruct": true|false, "suspicious_score": 0.0-1.0, "reason": "≤80字中文"}
                    """;
            String user = "algorithm_id=" + safe(algorithmId)
                    + "\nparams=" + truncate(newVersionParams, 2000);
            String content = openAiClient.chatOnce(system, user);
            long latency = System.currentTimeMillis() - start;
            // 简化解析：只看 ai_reconstruct 字段。suspicious_score 留给 ClassifierTransformer 二次精修。
            ReconstructResult parsed = parseReconstruct(content);
            audit.recordCall(algorithmId, null, parsed.suspiciousScore, "M2_Classifier",
                    requestHash(system + "\n" + user), responseHash(content), latency, null);
            Flag flag = parsed.aiReconstruct == null
                    ? Flag.UNKNOWN
                    : (parsed.aiReconstruct ? Flag.POSSIBLE_RISK : Flag.KNOWN_SAFE);
            return new Classification(parsed.suspiciousScore, flag, parsed.reason);
        } catch (ModelGatewayException e) {
            long latency = System.currentTimeMillis() - start;
            audit.recordCall(algorithmId, null, 0.0, "M2_Classifier",
                    null, null, latency, e.getErrorType().name());
            log.warn("classifyAiReconstruct 失败：algorithmId={} errorType={} msg={}",
                    algorithmId, e.getErrorType(), e.getMessage());
            throw new ModelGatewayUnavailable(
                    "ModelGateway classifyAiReconstruct 失败：" + e.getErrorType() + " " + e.getMessage(), e);
        }
    }

    @Override
    public DiffExplanation explainDiff(Event event) {
        if (event == null) {
            return DiffExplanation.fallback("事件为空，无法生成 diff 解释", "请确认设备推送的事件字段完整", 0.5);
        }
        long start = System.currentTimeMillis();
        String algorithmId = event.algorithmId();
        String eventId = event.eventId();
        try {
            String system = """
                    你是医疗设备 AI 算法的可信注册审查员。请用中文解释这次参数变更的含义。
                    返回严格 JSON：{"why": "≤150字", "improvement": "≤150字", "suspicious_score": 0.0-1.0}
                    """;
            String user = "algorithm_id=" + safe(algorithmId)
                    + "\nchange_type=" + safe(event.changeType())
                    + "\nprev_params=" + truncate(event.prevVersionParams(), 1500)
                    + "\nnew_params=" + truncate(event.newVersionParams(), 1500)
                    + "\nfirmware_hash=" + safe(event.firmwareHash())
                    + "\ntraining_set_claim=" + safe(event.trainingSetClaim())
                    + "\napplicable_scope=" + truncate(joinList(event.applicableScope()), 1500);
            String content = openAiClient.chatOnce(system, user);
            long latency = System.currentTimeMillis() - start;
            DiffExplanation parsed = DiffExplanation.fromJson(content, objectMapper);
            audit.recordCall(algorithmId, eventId, parsed.suspiciousScore(), "M3_Action",
                    requestHash(system + "\n" + user), responseHash(content), latency, null);
            return parsed;
        } catch (ModelGatewayException e) {
            long latency = System.currentTimeMillis() - start;
            // 1) 通用 model_gateway_call 审计：保留调用延迟 / errorType 元数据
            audit.recordCall(algorithmId, eventId, 0.5, "M3_Action",
                    null, null, latency, e.getErrorType().name());
            // 2) 独立 model_unreachable 审计：Step 分类 + 业务事件绑定，便于监控告警 / 飞检复盘
            audit.recordModelUnreachable(event, e.getErrorType());
            log.warn("explainDiff 失败：eventId={} algorithmId={} errorType={} msg={}",
                    eventId, algorithmId, e.getErrorType(), e.getMessage());
            // 关键：失败时返回降级实例，**不**抛异常 → Action 链可继续推进
            // 状态机由 PipelineThread 后续推进到 awaiting_two_man（不在本类维护）
            return DiffExplanation.fallback(
                    "模型不可达（" + e.getErrorType() + "），由设备科/信息科人工复核本次 diff",
                    "请人工比对 prev/new 参数并确认是否批准注册",
                    0.5);
        }
    }

    // ---------- helpers ----------

    private String requestHash(String s) {
        return openAiClient.requestHash(s);
    }

    private String responseHash(String s) {
        return openAiClient.responseHash(s);
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String joinList(List<String> list) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        return String.join(",", list);
    }

    private ReconstructResult parseReconstruct(String content) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = objectMapper.readValue(content, Map.class);
            ReconstructResult r = new ReconstructResult();
            Object ar = map.get("ai_reconstruct");
            if (ar instanceof Boolean b) {
                r.aiReconstruct = b;
            }
            Object s = map.get("suspicious_score");
            if (s instanceof Number n) {
                r.suspiciousScore = clamp01(n.doubleValue());
            } else if (s instanceof String str && !str.isBlank()) {
                try {
                    r.suspiciousScore = clamp01(Double.parseDouble(str.trim()));
                } catch (NumberFormatException ignored) {
                    r.suspiciousScore = 0.0;
                }
            } else {
                r.suspiciousScore = 0.0;
            }
            Object reasonObj = map.get("reason");
            r.reason = reasonObj == null ? "模型未返回 reason" : String.valueOf(reasonObj);
            return r;
        } catch (Exception e) {
            // 解析失败 → 标 UNKNOWN，suspiciousScore=0（不影响 ClassifierTransformer 后续打分）
            ReconstructResult r = new ReconstructResult();
            r.aiReconstruct = null;
            r.suspiciousScore = 0.0;
            r.reason = "模型答复 JSON 解析失败：" + e.getMessage();
            return r;
        }
    }

    private static double clamp01(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0.0;
        if (v < 0.0) return 0.0;
        if (v > 1.0) return 1.0;
        return v;
    }

    private static class ReconstructResult {
        Boolean aiReconstruct;
        double suspiciousScore;
        String reason;
    }

    /** 暴露给测试 / 调试：当前 baseUrl。 */
    public String currentBaseUrl() {
        return openAiClient.currentBaseUrl();
    }

    /** 暴露给测试 / 调试：当前 model。 */
    public String currentModel() {
        return openAiClient.currentModel();
    }
}
