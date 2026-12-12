package com.cf.deviceairegistry.pipeline;

import com.cf.deviceairegistry.api.PipelineEventBus;
import com.cf.deviceairegistry.audit.AuditService;
import com.cf.deviceairegistry.dlq.DlqHandler;
import com.cf.deviceairegistry.event.EventRepository;
import com.cf.deviceairegistry.event.EventRepository.EventRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 单条 pipeline 的工作线程。
 *
 * <p>构造时绑定一个 {@link PipelineSpec}；{@link #run()} 启动后死循环执行
 * <strong>poll → transform → action → 状态推进</strong>四步：</p>
 *
 * <ol>
 *   <li>从 events 表拉取本 deviceType 匹配且 status=queued 的事件（按 enqueued_at 升序）</li>
 *   <li>先 updateStatus('transforming')，再依次加载 transformerChain 中的类（Task 4 阶段
 *       仅做 Class.forName 可加载性校验 + 链路步骤日志；Task 5-9 会注入真实 Transformer 接口）</li>
 *   <li>updateStatus('action_triggering') 后同样处理 actionChain（Task 13-15 接入真实 Action）</li>
 *   <li>Task 4 阶段暂把状态推进到 {@code awaiting_two_man}，由 Task 13 TwoManConfirmAction
 *       完成双人确认后改写为 {@code registered}。这样既能在 Task 4 跑通闭环，又不抢跑后续任务</li>
 *   <li>空轮询时按 pollIntervalMs 退避；遇 InterruptedException 立即退出</li>
 * </ol>
 *
 * <p>异常按 {@link FailureMode} 决策：CONTINUE 走 DlqHandler 落库 + AuditService
 * 留痕后继续；THROW 直接抛出终止本线程。本线程不持有任何对外可见的 Java 状态机；
 * 所有共享状态走 SQLite + MDC。</p>
 */
public class PipelineThread implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(PipelineThread.class);

    /** 事件状态常量。集中放这里便于 Task 4-13 共用；后续任务可能改写为 enum。 */
    public static final String STATUS_QUEUED = "queued";
    public static final String STATUS_TRANSFORMING = "transforming";
    public static final String STATUS_ACTION_TRIGGERING = "action_triggering";
    public static final String STATUS_AWAITING_TWO_MAN = "awaiting_two_man";
    public static final String STATUS_REGISTERED = "registered";
    public static final String STATUS_DLQ = "dlq";

    private final PipelineSpec spec;
    private final EventRepository eventRepository;
    private final DlqHandler dlqHandler;
    private final AuditService auditService;
    private final PipelineEventBus eventBus;
    private final AtomicBoolean running;
    private volatile boolean lastLoopDidWork = false;

    public PipelineThread(PipelineSpec spec,
                          EventRepository eventRepository,
                          DlqHandler dlqHandler,
                          AuditService auditService,
                          AtomicBoolean running) {
        this(spec, eventRepository, dlqHandler, auditService, null, running);
    }

    /**
     * 6 参构造：注入 {@link PipelineEventBus} 用于 M7 SSE 实时推送。
     * 保留 5 参构造委托给本构造（{@code eventBus=null}）以兼容已有测试（如
     * {@code PipelineFailureModeTest} / {@code PipelineManagerTest}）。
     */
    public PipelineThread(PipelineSpec spec,
                          EventRepository eventRepository,
                          DlqHandler dlqHandler,
                          AuditService auditService,
                          PipelineEventBus eventBus,
                          AtomicBoolean running) {
        this.spec = spec;
        this.eventRepository = eventRepository;
        this.dlqHandler = dlqHandler;
        this.auditService = auditService;
        this.eventBus = eventBus;
        this.running = running;
    }

    public PipelineSpec spec() {
        return spec;
    }

    /** 线程名约定：pipeline-{deviceType 小写}，如 pipeline-ct / pipeline-monitor。 */
    public String threadName() {
        return "pipeline-" + spec.deviceType().toLowerCase();
    }

    /**
     * 暴露给 PipelineManager / 测试用：最近一轮主循环是否实际处理了事件。
     * 仅供心跳/健康检查观察，不参与业务状态推进。
     */
    public boolean didWorkInLastLoop() {
        return lastLoopDidWork;
    }

    @Override
    public void run() {
        FailureMode failureMode = resolveFailureMode();
        log.info("PipelineThread 启动：deviceType={} filterPrefix={} transformers={} actions={} failureMode={} pollIntervalMs={}",
                spec.deviceType(), spec.filterPrefix(), spec.transformerChain().size(),
                spec.actionChain().size(), failureMode, spec.pollIntervalMs());
        try {
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                lastLoopDidWork = false;
                try {
                    int processed = drainOnce();
                    lastLoopDidWork = processed > 0;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    log.info("PipelineThread 被中断：deviceType={}", spec.deviceType());
                    break;
                } catch (PipelineException pe) {
                    handlePipelineException(pe, failureMode);
                    if (failureMode == FailureMode.THROW) {
                        // THROW 模式：handlePipelineException 不消化，重新抛回主循环
                        throw pe;
                    }
                    // CONTINUE：handlePipelineException 已落 DLQ + audit_log，线程继续
                } catch (RuntimeException e) {
                    // 非 PipelineException 的非预期异常（DB 不可用、JSON 解析等）：
                    // 同样按 failureMode 决策，但 DLQ reason 标记 UNEXPECTED
                    handleUnexpectedException(e, failureMode);
                    if (failureMode == FailureMode.THROW) {
                        throw e;
                    }
                }
                if (!lastLoopDidWork) {
                    try {
                        sleepQuietly(spec.pollIntervalMs());
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        log.info("PipelineThread 轮询睡眠被中断：deviceType={}", spec.deviceType());
                        break;
                    }
                }
            }
        } finally {
            log.info("PipelineThread 退出：deviceType={} interrupted={} failureMode={}",
                    spec.deviceType(), Thread.currentThread().isInterrupted(), failureMode);
        }
    }

    /**
     * 把 spec.failureMode()（String）转 FailureMode 枚举；
     * 解析失败时按生产安全策略降级为 CONTINUE（不擅自终止线程）。
     */
    private FailureMode resolveFailureMode() {
        if (spec.failureMode() == null || spec.failureMode().isBlank()) {
            return FailureMode.CONTINUE;
        }
        try {
            return FailureMode.valueOf(spec.failureMode().trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            log.warn("PipelineThread: 未知 failureMode='{}'，降级为 CONTINUE：deviceType={}",
                    spec.failureMode(), spec.deviceType());
            return FailureMode.CONTINUE;
        }
    }

    /**
     * 处理 PipelineException —— 落 DLQ + 写 audit_log（由调用方决定是否 re-throw）。
     * 本方法不抛异常；DLQ / 审计写失败仅 log error，不阻断主流程。
     */
    private void handlePipelineException(PipelineException pe, FailureMode failureMode) {
        String eventId = pe.getEventId();
        String worker = pe.getWorker() == null ? threadName() : pe.getWorker();
        String reason = pe.getMessage() == null ? "PipelineException" : pe.getMessage();
        log.warn("PipelineException 事件落 DLQ（failureMode={}）：deviceType={} eventId={} worker={} reason={}",
                failureMode, spec.deviceType(), eventId, worker, reason, pe);
        try {
            eventRepository.findByEventId(eventId).ifPresentOrElse(
                    row -> {
                        // 1) updateStatus 写 events.status=dlq + reason
                        eventRepository.updateStatus(row.eventId(), STATUS_DLQ, null,
                                "PIPELINE_EXCEPTION: " + reason);
                        // M7 SSE：落 DLQ 时通知前端（前端可标红 / 弹出拦截提示）
                        publishStateChange(row, STATUS_DLQ);
                        // 2) DLQ 写盘（worker=threadName，reasonCode=PIPELINE_EXCEPTION）
                        dlqHandler.appendToDlq(row, threadName(), "PIPELINE_EXCEPTION", reason);
                        // 3) audit_log 写两条（transformer_failed + dlq_appended）
                        EventRow forAudit = row;
                        try {
                            com.cf.deviceairegistry.event.Event evt =
                                    com.cf.deviceairegistry.event.Event.fromRow(forAudit);
                            auditService.recordTransformFailed(evt, worker,
                                    com.cf.deviceairegistry.transformer.TransformerResult.DlqReason
                                            .ALGORITHM_NOT_REGISTERED,
                                    reason);
                        } catch (Exception ex) {
                            // Event.fromRow 暂未实现时兜底：直接用 row 字段写 audit
                            auditService.recordAction(AuditService.STEP_TRANSFORMER_FAILED, worker,
                                    forAudit.eventId(), forAudit.algorithmId(),
                                    forAudit.deviceMasterKey(), 1.0, null, null,
                                    "{\"reason\":\"" + reason.replace("\"", "'") + "\"}");
                        }
                        auditService.recordDlqAppended(row.eventId(), row.algorithmId(),
                                row.deviceMasterKey(), threadName(), "PIPELINE_EXCEPTION");
                    },
                    () -> log.error("PipelineException 事件在 events 表中找不到：eventId={}", eventId));
        } catch (Exception ex) {
            log.error("PipelineThread: DLQ / audit 落盘失败（不阻断主流程）：eventId={} reason={}",
                    eventId, ex.getMessage(), ex);
        }
    }

    /**
     * 处理非 PipelineException 的非预期异常 —— 同样落 DLQ + audit，但 reason 标记 UNEXPECTED。
     */
    private void handleUnexpectedException(RuntimeException e, FailureMode failureMode) {
        String reason = "UNEXPECTED: " + e.getClass().getSimpleName() + ": "
                + (e.getMessage() == null ? "<no message>" : e.getMessage());
        log.error("PipelineThread 非预期异常（failureMode={}）：deviceType={} reason={}",
                failureMode, spec.deviceType(), reason, e);
        try {
            // 拿到当前正在处理的事件（如果 MDC 里有）—— 此处取不到具体 eventId，仅写通用 DLQ
            String curEventId = MDC.get("event_id");
            if (curEventId != null) {
                eventRepository.findByEventId(curEventId).ifPresent(row -> {
                    eventRepository.updateStatus(row.eventId(), STATUS_DLQ, null, reason);
                    // M7 SSE：UNEXPECTED 落 DLQ 也通知前端
                    publishStateChange(row, STATUS_DLQ);
                    dlqHandler.appendToDlq(row, threadName(), "UNEXPECTED", reason);
                    auditService.recordDlqAppended(row.eventId(), row.algorithmId(),
                            row.deviceMasterKey(), threadName(), "UNEXPECTED");
                });
            }
        } catch (Exception ex) {
            log.error("PipelineThread: 非预期异常 DLQ 落盘失败：{}", ex.getMessage(), ex);
        }
    }

    /**
     * 单轮拉取 + 处理。返回本轮处理的事件条数（用于测试断言与心跳指标）。
     * 处理动作：queued → transforming → action_triggering → awaiting_two_man。
     */
    int drainOnce() throws InterruptedException {
        List<EventRow> rows = eventRepository.findByStatus(STATUS_QUEUED, spec.batchSize());
        // 用 deviceType 前缀在内存中过滤（索引已按 enqueued_at 排好，命中量很小）
        List<EventRow> mine = rows.stream()
                .filter(r -> spec.matches(r.deviceMasterKey()))
                .toList();
        if (mine.isEmpty()) {
            return 0;
        }
        for (EventRow row : mine) {
            processOne(row);
        }
        return mine.size();
    }

    private void processOne(EventRow row) {
        MDC.put("worker", threadName());
        MDC.put("event_id", row.eventId());
        MDC.put("algorithm_id", row.algorithmId());
        MDC.put("device_master_key", row.deviceMasterKey());
        try {
            // 步骤 1：queued → transforming
            eventRepository.updateStatus(row.eventId(), STATUS_TRANSFORMING, null, null);
            publishStateChange(row, STATUS_TRANSFORMING);
            runChain(row, "transformer", spec.transformerChain());

            // 步骤 2：transforming → action_triggering
            eventRepository.updateStatus(row.eventId(), STATUS_ACTION_TRIGGERING, null, null);
            publishStateChange(row, STATUS_ACTION_TRIGGERING);
            runChain(row, "action", spec.actionChain());

            // 步骤 3：action_triggering → awaiting_two_man（Task 13 TwoManConfirmAction 接管后改写为 registered）
            eventRepository.updateStatus(row.eventId(), STATUS_AWAITING_TWO_MAN, 0.0, null);
            // M7 SSE 推送：状态进入 awaiting_two_man 时通知前端可弹双门禁确认 UI
            publishStateChange(row, STATUS_AWAITING_TWO_MAN);
            // M5 6 步结构化审计：transforming → action_triggering → awaiting_two_man 完成时
            // 写 1 行 step=awaiting_two_man（TwoManConfirmAction 接管后会在用户点确认时再追加 3 行：
            // device_engineer_confirmed / it_engineer_confirmed / registered）
            try {
                auditService.recordAwaitingTwoMan(null, threadName(), null, null);
            } catch (Exception auditEx) {
                // audit 写失败不阻断主流程（AuditService.recordAction 内部已 log error）
                log.warn("PipelineThread.recordAwaitingTwoMan 失败（不阻断主流程）：event_id={} reason={}",
                        row.eventId(), auditEx.getMessage());
            }
            log.info("事件已推进到 awaiting_two_man，等待双人确认：deviceType={} eventId={}",
                    spec.deviceType(), row.eventId());
        } finally {
            MDC.clear();
        }
    }

    /**
     * M7 SSE：状态迁移时通知 {@link PipelineEventBus}。仅当 eventBus 非空时调用
     * （5 参构造的回退路径 eventBus=null，不破坏现有 PipelineFailureModeTest / PipelineManagerTest）。
     * 失败仅 log warn，不阻断主流程。
     */
    private void publishStateChange(EventRow row, String newStatus) {
        if (eventBus == null || row == null) {
            return;
        }
        try {
            eventBus.publish(
                    row.eventId(),
                    newStatus,
                    row.algorithmId(),
                    row.deviceMasterKey(),
                    threadName(),
                    Instant.now()
            );
        } catch (Exception busEx) {
            log.warn("PipelineThread.publishStateChange 失败（不阻断主流程）：eventId={} newStatus={} reason={}",
                    row.eventId(), newStatus, busEx.getMessage());
        }
    }

    /**
     * 顺序遍历 chain 中的类全限定名。Task 4 阶段仅做 Class.forName 可加载性校验与
     * 步骤日志；Task 5-9 / Task 13-15 会替换为真实接口调用。
     *
     * <p>设计理由：让 Task 4 既能端到端跑通（事件从 queued 一路推进到 awaiting_two_man），
     * 又不抢跑后续任务的接口契约。ClassNotFoundException 走 WARN 跳过，使 pipeline 在
     * 后续任务尚未落盘 Transformer/Action 类的中间状态仍可干净运行。</p>
     *
     * <p>M5 6 步结构化审计：chain 仅包含 <strong>transformer</strong> 时，每个成功加载的
     * transformer 写 1 行 step=transformer_passed（worker=类简名，payload.transformer=fqn），
     * 用于追溯每个 transformer 都通过过；action chain 不在此处写 audit（由对应 Action 写）。</p>
     */
    private void runChain(EventRow row, String kind, List<String> classNames) {
        if (classNames == null || classNames.isEmpty()) {
            log.debug("{} chain 为空，跳过：deviceType={} eventId={}", kind, spec.deviceType(), row.eventId());
            return;
        }
        for (String fqn : classNames) {
            try {
                Class<?> clazz = Class.forName(fqn);
                log.info("链路步骤可加载：{}={} step={} eventId={}", kind, fqn, clazz.getSimpleName(), row.eventId());
                if ("transformer".equals(kind)) {
                    // M5 6 步结构化审计：transformer 链每通过 1 个 → 1 行 audit_log
                    try {
                        auditService.recordTransformerPassed(null, clazz.getSimpleName(), 0.0);
                    } catch (Exception auditEx) {
                        log.warn("PipelineThread.recordTransformerPassed 失败（不阻断主流程）：event_id={} transformer={} reason={}",
                                row.eventId(), clazz.getSimpleName(), auditEx.getMessage());
                    }
                }
            } catch (ClassNotFoundException e) {
                log.warn("{} 类尚未落盘，跳过本步骤：fqn={} eventId={}（后续 Task 会补齐）",
                        kind, fqn, row.eventId());
            }
        }
    }

    private void sleepQuietly(long ms) throws InterruptedException {
        if (ms <= 0) {
            return;
        }
        Thread.sleep(ms);
    }
}
