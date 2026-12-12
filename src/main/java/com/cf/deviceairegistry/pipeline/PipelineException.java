package com.cf.deviceairegistry.pipeline;

/**
 * pipeline 线程专属异常 —— 标记需要由 {@link PipelineThread} 按
 * {@link FailureMode} 决策处置的异常事件。
 *
 * <p>与普通 RuntimeException 的区别：</p>
 * <ul>
 *   <li>{@link PipelineException}：transformer / action 节点在守门 / 推进过程中
 *       触发的预期内失败（如 WhitelistTransformer 命中未注册 algorithmId、ParamDrift
 *       越界），由 PipelineThread 决定走 DLQ 落库（CONTINUE）还是终止线程（THROW）。</li>
 *   <li>其他 RuntimeException：标记为非预期异常，PipelineThread 仍走 CONTINUE / THROW
 *       决策路径，但 DlqHandler 写入的 reason 会标记为 UNEXPECTED，便于事后排查。</li>
 * </ul>
 *
 * <p>本类为 unchecked，便于 transformer / action 直接抛出而不必每处声明 throws。</p>
 */
public class PipelineException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 触发该异常的事件 ID（用于 DLQ 落库与 audit_log 关联）。 */
    private final String eventId;

    /** 触发该异常的 transformer / action 名（供日志与审计）。 */
    private final String worker;

    public PipelineException(String eventId, String worker, String message) {
        super(message);
        this.eventId = eventId;
        this.worker = worker;
    }

    public PipelineException(String eventId, String worker, String message, Throwable cause) {
        super(message, cause);
        this.eventId = eventId;
        this.worker = worker;
    }

    public String getEventId() {
        return eventId;
    }

    public String getWorker() {
        return worker;
    }
}
