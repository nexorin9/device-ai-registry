package com.cf.deviceairegistry.transformer;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Transformer / Action 链节点的结果包。
 *
 * <p>约定：</p>
 * <ul>
 *   <li>{@code passed=true}：本节点放行；{@code reason} 写一句中文说明（供链路日志与可观测性）</li>
 *   <li>{@code passed=false}：本节点拒收；{@code dlqReason} 必填；{@code reason} 写具体命中原因</li>
 *   <li>{@code suspiciousScore} 是 0.0–1.0 的连续分（ClassifierTransformer 会用上，0–1 表示
 *       "多可疑"；白名单 / 漂移 / 哈希 / 模式等硬性拒收节点也用 1.0 表示"满可疑"）</li>
 * </ul>
 *
 * <p>DLQ 日志行由 PipelineThread 在拿到 passed=false 时统一构造，{@code dlqReason} 决定 reason
 * 字段（与 {@link com.cf.deviceairegistry.event.RedLineValidator#appendDlqLine} 保持枚举
 * 互通）。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TransformerResult(
        boolean passed,
        double suspiciousScore,
        String reason,
        DlqReason dlqReason
) {

    /** 便捷构造：通过 + 给一句中文原因。 */
    public static TransformerResult pass(String reason) {
        return new TransformerResult(true, 0.0, reason, null);
    }

    /** 便捷构造：拒收 + DLQ 原因 + 中文原因。默认 1.0 可疑分。 */
    public static TransformerResult reject(DlqReason dlqReason, String reason) {
        return new TransformerResult(false, 1.0, reason, dlqReason);
    }

    /**
     * 拒收入 DLQ 的枚举原因。覆盖全链路五类硬性命中：
     * <ul>
     *   <li>{@link #RED_LINE_VIOLATION}：含患者个人信息（与 RedLineValidator 互通）</li>
     *   <li>{@link #ALGORITHM_NOT_REGISTERED}：algorithmId 不在白名单</li>
     *   <li>{@link #PARAM_DRIFT}：新旧参数差异超阈值（Task 6 引入）</li>
     *   <li>{@link #FIRMWARE_HASH_MISSING}：固件推送但缺哈希（Task 7 引入）</li>
     *   <li>{@link #CALL_PATTERN_ANOMALY}：调用模式异常（Task 8 引入）</li>
     * </ul>
     */
    public enum DlqReason {
        RED_LINE_VIOLATION,
        ALGORITHM_NOT_REGISTERED,
        PARAM_DRIFT,
        FIRMWARE_HASH_MISSING,
        CALL_PATTERN_ANOMALY
    }
}
