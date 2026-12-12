package com.cf.deviceairegistry.pipeline;

import java.util.List;

/**
 * 一条 pipeline 的注册项。
 *
 * <p>与 {@code config/pipeline.yaml} 中每个 {@code pipelines[]} 元素一一对应，由
 * {@link PipelineManager} 在 {@code @PostConstruct} 阶段反序列化得到。</p>
 *
 * <p>字段语义：</p>
 * <ul>
 *   <li>{@code deviceType}：CT / MR / MONITOR / ANESTHESIA 四类之一，命名沿用设备厂商约定；
 *       决定 {@link PipelineThread} 线程名前缀与故障定位标签</li>
 *   <li>{@code filterPrefix}：{@code device_master_key} 前缀匹配；推送端 device_master_key
 *       必须以该前缀开头才会被本条 pipeline 拉走</li>
 *   <li>{@code transformerChain}：按顺序执行的 Transformer 类全限定名；
 *       Task 4 阶段只验证类是否在 classpath 上，真实执行逻辑由 Task 5-9 接入</li>
 *   <li>{@code actionChain}：按顺序执行的 Action 类全限定名；同样在 Task 4 阶段仅做
 *       可加载性校验，业务执行由 Task 13-15 接入</li>
 *   <li>{@code failureMode}：CONTINUE（异常事件落 DLQ 后线程继续处理下一条）/ THROW
 *       （异常抛出终止本线程，仅调试用）</li>
 *   <li>{@code pollIntervalMs}：空轮询时的退避毫秒数；防止 CPU 飙高</li>
 *   <li>{@code batchSize}：单次轮询拉取的事件条数上限</li>
 * </ul>
 */
public record PipelineSpec(
        String deviceType,
        String filterPrefix,
        String description,
        List<String> transformerChain,
        List<String> actionChain,
        String failureMode,
        long pollIntervalMs,
        int batchSize
) {
    public PipelineSpec {
        // 紧凑构造器：补齐 null / 默认值。允许 yml 中省略非必填字段。
        if (transformerChain == null) {
            transformerChain = List.of();
        }
        if (actionChain == null) {
            actionChain = List.of();
        }
        if (failureMode == null || failureMode.isBlank()) {
            failureMode = "CONTINUE";
        }
        if (pollIntervalMs <= 0) {
            pollIntervalMs = 500L;
        }
        if (batchSize <= 0) {
            batchSize = 32;
        }
    }

    /**
     * 设备主键是否归本 pipeline 处理。前缀匹配为厂商约定（如 CT-* / MR-* / MONITOR-* / ANES-*）。
     */
    public boolean matches(String deviceMasterKey) {
        if (deviceMasterKey == null || filterPrefix == null) {
            return false;
        }
        return deviceMasterKey.startsWith(filterPrefix);
    }
}
