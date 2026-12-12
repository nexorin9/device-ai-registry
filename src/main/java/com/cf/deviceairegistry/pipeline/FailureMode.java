package com.cf.deviceairegistry.pipeline;

/**
 * pipeline 线程的失败处置策略。
 *
 * <p>与 {@code config/pipeline.yaml} 中 {@code failure_mode} 字段一一对应，
 * 由 {@link PipelineManager} 在加载配置时反序列化为本枚举。</p>
 *
 * <ul>
 *   <li>{@link #CONTINUE} —— 单轮异常事件落 DLQ + 写 audit_log，pipeline 线程继续
 *       处理下一条事件。生产环境推荐，避免一条脏数据终止整条 pipeline。</li>
 *   <li>{@link #THROW} —— 单轮异常直接抛出，终止本条 pipeline 线程（由
 *       PipelineManager 在 {@code stop()} 时通过 {@code isInterrupted} 标位）。
 *       仅调试或演练用，触发后必须人工介入重启。</li>
 * </ul>
 *
 * <p>切换语义：修改 {@code config/pipeline.yaml} 后调用 {@code POST /api/pipeline/reload}
 * 可热生效（无需重启服务），PipelineManager 重建本枚举值。</p>
 */
public enum FailureMode {
    /** 异常事件落 DLQ 后继续处理下一条（默认；生产环境推荐）。 */
    CONTINUE,
    /** 异常抛出终止本条 pipeline 线程（仅调试用）。 */
    THROW
}
