package com.cf.deviceairegistry.ai;

import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.model.DiffExplanation;

/**
 * AI 算法可信网关 —— M2 守门链 ClassifierTransformer 与 M3 Action 链双调用方
 * 都通过本接口与"模型侧"对话，**不直接耦合 OpenAI SDK**。
 *
 * <p>Task 9 阶段：仅提供接口契约 + 默认降级实现（{@link FallbackModelGateway}）。</p>
 * <p>Task 10 阶段：新增 {@code @Primary} HTTP 实现（{@code HttpModelGateway}），
 * 真实 OpenAI-compatible 协议 + 结构化 IO + 超时/错误/审计元数据。</p>
 *
 * <p>协议：OpenAI-compatible HTTP（{@code /v1/chat/completions}，
 * {@code response_format={"type":"json_object"}} 强制结构化）。</p>
 */
public interface ModelGateway {

    /**
     * 对厂商新版本参数做"AI 重构分类"（M2 ClassifierTransformer 调用）。
     *
     * <p>不可达 / 超时 / 返回不可解析 → 抛 {@link ModelGatewayUnavailable}，由调用方
     * 走降级 + 标 ai_reconstruct_flag=unknown，不拦截主链。</p>
     *
     * @param algorithmId 算法 ID（用于日志/可观测性，不参与判定）
     * @param newVersionParams 新版本参数 JSON 字符串
     * @return 分类结果（含可疑分 + ai_reconstruct_flag 枚举）
     * @throws ModelGatewayUnavailable 模型不可达 / 超时 / 协议错误
     */
    Classification classifyAiReconstruct(String algorithmId, String newVersionParams);

    /**
     * 对设备推送的注册/变更事件做"diff 解释"（M3 Action 链调用，浏览器一屏面板用）。
     *
     * <p>失败语义：模型不可达 / 超时 / 返回不可解析时，**不抛异常**，
     * 返回 {@link DiffExplanation#isFallback()} = true 的降级实例，
     * 便于 Action 链继续推进（仅 source 字段标记为 {@code FALLBACK_RULE}）。</p>
     *
     * @param event 设备科推送的注册/变更事件（含 prev/new params）
     * @return 含 why / improvement / suspicious_score 的解释；source 标识 MODEL 或 FALLBACK_RULE
     */
    DiffExplanation explainDiff(Event event);

    /**
     * 分类结果。
     *
     * @param suspiciousScore 0.0–1.0 连续可疑分
     * @param flag 分类标签（known_safe / unknown / possible_risk）
     * @param reason 中文 reason
     */
    record Classification(double suspiciousScore, Flag flag, String reason) {
        public static Classification unknown(String reason) {
            return new Classification(0.0, Flag.UNKNOWN, reason);
        }
    }

    /** 分类标签。 */
    enum Flag {
        /** 已知安全（厂商声明 + 行为比对一致）。 */
        KNOWN_SAFE,
        /** 不可达 / 降级（默认 fallback 路径）。 */
        UNKNOWN,
        /** 疑似风险（行为与厂商声明不符）。 */
        POSSIBLE_RISK
    }

    /** 模型网关不可达信号。ClassifierTransformer 捕获后走降级 + 标 UNKNOWN + 放行。 */
    class ModelGatewayUnavailable extends RuntimeException {
        public ModelGatewayUnavailable(String message) { super(message); }
        public ModelGatewayUnavailable(String message, Throwable cause) { super(message, cause); }
    }
}
