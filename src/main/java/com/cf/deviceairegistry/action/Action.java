package com.cf.deviceairegistry.action;

import com.cf.deviceairegistry.event.EventRepository;

/**
 * Action 链节点接口 —— Transformer 链全过之后，按 {@code config/pipeline.yaml}
 * 顺序串接执行。设计目标：与 {@link com.cf.deviceairegistry.transformer.Transformer}
 * 平行、但语义从「过滤」转为「推进」——多数 Action 是异步等门禁、把事件往 registered
 * 状态推。
 *
 * <p>当前唯一实现：{@link TwoManConfirmAction}（设备科 + 信息科双人确认）。
 * 后续可加：审计签发、合同方确认、监管上报等。</p>
 *
 * <p>Action 抛出异常时由调用方（PipelineThread 或 Task 14 ConfirmController）
 * 决定 fallback：写 DLQ / 重试 / 拒绝推进。</p>
 */
public interface Action {

    /**
     * Action 节点名（与 pipeline.yaml action id 对应；写入 audit_log.worker）。
     */
    String name();

    /**
     * 执行该 Action。返回 {@link ActionOutcome} 描述：
     * <ul>
     *   <li>{@code PROCEED} —— 已成功推进，可继续下一个 Action</li>
     *   <li>{@code AWAIT} —— 在等外部触发（如门禁），保持 events.status=awaiting_two_man</li>
     *   <li>{@code REJECT} —— 不可恢复，调用方应写 DLQ</li>
     * </ul>
     *
     * <p>任何抛出的非业务异常（如 DB 不可用、JSON 解析失败）由调用方兜底为 DLQ。</p>
     */
    ActionOutcome execute(ConfirmContext ctx, EventRepository.EventRow row);
}
