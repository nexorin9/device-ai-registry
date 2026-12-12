package com.cf.deviceairegistry.transformer;

import com.cf.deviceairegistry.event.Event;

/**
 * Transformer 链节点统一接口。
 *
 * <p>一条 pipeline 内的 transformer 链按顺序对 Event 做"是否可信 / 是否有可疑漂移"的判定。
 * 每个 transformer 输出一份 {@link TransformerResult}：通过则放行到下一节点；可疑则
 * 由调用方（{@link com.cf.deviceairegistry.pipeline.PipelineThread}）按 failureMode 走
 * DLQ 落库或终止线程。</p>
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li>{@code execute()} 是纯函数（除读白名单 / 模型网关等外部资源外），不修改 Event</li>
 *   <li>任何抛出的 RuntimeException 视为该 transformer 自身故障，由 PipelineThread 走
 *       DLQ 而不是悄默推进事件状态（避免脏数据入库）</li>
 *   <li>同名同 algorithmId 的事件多次执行应是幂等的（用白名单 JSON 缓存保证）</li>
 * </ul>
 *
 * <p>由 Task 5 落盘；后续 Task 6-9 的 ParamDrift / FirmwareSignature / CallPattern /
 * Classifier 都会实现本接口。</p>
 */
public interface Transformer {

    /**
     * 对单条 Event 做一次守门判定。
     *
     * @param event 入站事件（已完成 Bean Validation + RedLineValidator 扫描）
     * @return 守门结果：passed=true 表示放行；false 表示拒绝并写 DLQ
     */
    TransformerResult execute(Event event);

    /**
     * 给 PipelineThread 链路日志用：人类可读的步骤名（如 "whitelist"、"param_drift"）。
     */
    default String name() {
        return getClass().getSimpleName();
    }
}
