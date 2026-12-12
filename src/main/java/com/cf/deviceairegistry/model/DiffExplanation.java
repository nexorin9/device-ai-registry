package com.cf.deviceairegistry.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * M3 ModelGateway 对参数 diff 的"为什么 + 改进建议 + 可疑度"解释 DTO。
 *
 * <p>由 {@link OpenAiClient} 拿到 OpenAI-compatible 模型的 JSON 答复后构造；
 * 与协议侧 {@code response_format={"type":"json_object"}} 配合，强制模型输出可解析的
 * 三字段结构。</p>
 *
 * <p>字段语义：</p>
 * <ul>
 *   <li>{@code why} — 简明中文解释参数差异的潜在影响（≤200 字）</li>
 *   <li>{@code improvement} — 改进建议或下游行动（≤200 字）</li>
 *   <li>{@code suspicious_score} — 0.0–1.0 连续可疑分；与 ClassifierTransformer 的 Classification.suspiciousScore 同口径</li>
 *   <li>{@code source} — 数据来源标签（{@code MODEL} 真实模型 / {@code FALLBACK_RULE} 降级规则），便于审计追溯</li>
 * </ul>
 *
 * <p>降级路径（模型不可达 / 不可解析）由调用方在 {@code HttpModelGateway#explainDiff}
 * catch 后构造 {@code source=FALLBACK_RULE} 的降级实例，**不**直接抛裸异常</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DiffExplanation(
        @JsonProperty("why") String why,
        @JsonProperty("improvement") String improvement,
        @JsonProperty("suspicious_score") Double suspiciousScore,
        @JsonProperty("source") String source
) {
    /** 来自真实模型。 */
    public static final String SOURCE_MODEL = "MODEL";
    /** 来自确定性降级规则（不可达 / 不可解析 / 校验失败）。 */
    public static final String SOURCE_FALLBACK_RULE = "FALLBACK_RULE";

    /**
     * 业务层（TransformerChain / 后续 Action）通常只关心是否存在该实例与 score 数值。
     */
    public boolean isFallback() {
        return SOURCE_FALLBACK_RULE.equals(source);
    }

    /**
     * 将模型答复的 JSON 字符串解析为 {@code DiffExplanation}。容忍字段缺失：缺失字段填默认值。
     *
     * @param json 模型答复 content（必须为合法 JSON object）
     * @param mapper Jackson ObjectMapper（复用业务侧的 single instance）
     * @return 解析后的实例
     * @throws ModelGatewayException 当 JSON 不是合法 object 时抛 UNPARSEABLE
     */
    public static DiffExplanation fromJson(String json, ObjectMapper mapper) {
        if (json == null || json.isBlank()) {
            throw new ModelGatewayException(
                    ModelGatewayException.ErrorType.UNPARSEABLE,
                    "模型答复为空，无法解析为 DiffExplanation");
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = mapper.readValue(json, Map.class);
            String why = map.get("why") == null ? "" : String.valueOf(map.get("why"));
            String improvement = map.get("improvement") == null ? "" : String.valueOf(map.get("improvement"));
            Double score = null;
            Object scoreObj = map.get("suspicious_score");
            if (scoreObj instanceof Number n) {
                score = clamp01(n.doubleValue());
            } else if (scoreObj instanceof String s && !s.isBlank()) {
                try {
                    score = clamp01(Double.parseDouble(s.trim()));
                } catch (NumberFormatException ignored) {
                    score = 0.5; // 模型答复 score 字段非数字 → 走中等可疑分兜底
                }
            } else if (scoreObj == null) {
                score = 0.5;
            }
            return new DiffExplanation(why, improvement, score, SOURCE_MODEL);
        } catch (Exception e) {
            throw new ModelGatewayException(
                    ModelGatewayException.ErrorType.UNPARSEABLE,
                    "模型答复 JSON 解析失败：" + e.getMessage(),
                    e);
        }
    }

    private static double clamp01(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0.5;
        if (v < 0.0) return 0.0;
        if (v > 1.0) return 1.0;
        return v;
    }

    /**
     * 构造降级实例（模型不可达 / 不可解析时使用）。
     */
    public static DiffExplanation fallback(String why, String improvement, double suspiciousScore) {
        return new DiffExplanation(why, improvement, clamp01(suspiciousScore), SOURCE_FALLBACK_RULE);
    }
}
