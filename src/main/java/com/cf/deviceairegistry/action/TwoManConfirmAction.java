package com.cf.deviceairegistry.action;

import com.cf.deviceairegistry.aimeta.AiMetaRepository;
import com.cf.deviceairegistry.aimeta.AiMetaRepository.AiMetaRow;
import com.cf.deviceairegistry.audit.AuditService;
import com.cf.deviceairegistry.dlq.DlqHandler;
import com.cf.deviceairegistry.event.DuplicateConfirmException;
import com.cf.deviceairegistry.event.EventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Optional;

/**
 * 双人门禁 Action —— 设备科 + 信息科各点一次确认。
 *
 * <p>触发场景：Transformer 链全过 → 事件进入 action_triggering →
 * PipelineThread 调本 action.execute() 投递第一个确认。
 * 后续第二次确认由 ConfirmController 接到人工点击后再次调 execute()。</p>
 *
 * <h3>状态推进</h3>
 * <ul>
 *   <li>第一次确认（任一角色）→ events.status=awaiting_two_man + audit_log 1 行
 *       (step=awaiting_two_man) — 不写 ai_meta</li>
 *   <li>第二次确认（另一角色）→ SQLite 事务：insert ai_meta + update events
 *       status=registered + audit_log 2 行 (device_engineer_confirmed / it_engineer_confirmed)
 *       + events.two_man_confirmed_at=now</li>
 *   <li>同角色二次确认 → 抛 {@link DuplicateConfirmException}，HTTP 409，
 *       <strong>不</strong>进 DLQ（合法幂等边界）</li>
 *   <li>operator_role 非白名单 → {@link IllegalArgumentException}，HTTP 400</li>
 *   <li>事件状态非法（非 action_triggering / awaiting_two_man）→ 写 DLQ + 抛 IllegalStateException，
 *       HTTP 409</li>
 * </ul>
 *
 * <h3>幂等与并发</h3>
 * <ul>
 *   <li>复合幂等键 (event_id, algorithm_id, device_master_key, prev_hash) 由 events UNIQUE INDEX
 *       兜底；本 Action 不再额外去重</li>
 *   <li>同 (event_id, role) UNIQUE INDEX 走 DuplicateKeyException → 抛 DuplicateConfirmException
 *       （乐观锁 + UNIQUE 双重保险）</li>
 *   <li>双门禁齐全的写入走 SQLite Transaction —— 任一环节失败整笔回滚</li>
 * </ul>
 */
@Component
public class TwoManConfirmAction implements Action {

    private static final Logger log = LoggerFactory.getLogger(TwoManConfirmAction.class);

    private final EventRepository eventRepository;
    private final AiMetaRepository aiMetaRepository;
    private final AuditService auditService;
    private final DlqHandler dlqHandler;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper = new ObjectMapper();

    @Autowired
    public TwoManConfirmAction(EventRepository eventRepository,
                               AiMetaRepository aiMetaRepository,
                               AuditService auditService,
                               DlqHandler dlqHandler,
                               JdbcTemplate jdbc,
                               TransactionTemplate tx) {
        this.eventRepository = eventRepository;
        this.aiMetaRepository = aiMetaRepository;
        this.auditService = auditService;
        this.dlqHandler = dlqHandler;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    @Override
    public String name() {
        return "TwoManConfirmAction";
    }

    @Override
    public ActionOutcome execute(ConfirmContext ctx, EventRepository.EventRow row) {
        if (ctx == null || !ctx.isValidRole()) {
            throw new IllegalArgumentException("operator_role 必须是 device_engineer / it_engineer，实际："
                    + (ctx == null ? "null" : ctx.operatorRole()));
        }
        if (row == null) {
            throw new IllegalArgumentException("EventRow 不能为 null");
        }

        // 乐观锁：读 events.status 当前值；非 awaiting_two_man / action_triggering 一律拒收
        Optional<EventRepository.EventRow> currentOpt = eventRepository.findByEventId(row.eventId());
        if (currentOpt.isEmpty()) {
            // 事件不存在 → 写 DLQ + 抛 IllegalStateException
            IllegalStateException ex = new IllegalStateException("事件不存在 event_id=" + row.eventId());
            dlqHandler.appendToDlq((com.cf.deviceairegistry.event.Event) null,
                    DlqHandler.WORKER_TWO_MAN_CONFIRM,
                    "TWO_MAN_CONFIRM_EVENT_NOT_FOUND",
                    ex.getMessage());
            throw ex;
        }
        EventRepository.EventRow current = currentOpt.get();
        String currentStatus = current.status();

        if (!"action_triggering".equals(currentStatus) && !"awaiting_two_man".equals(currentStatus)) {
            // 状态非法 → 写 DLQ + 抛 IllegalStateException（HTTP 409）
            String reason = "状态非法：event_id=" + row.eventId() + " status=" + currentStatus
                    + "（仅 action_triggering / awaiting_two_man 可推进）";
            dlqHandler.appendToDlq(current, DlqHandler.WORKER_TWO_MAN_CONFIRM,
                    "TWO_MAN_CONFIRM_INVALID_STATE", reason);
            throw new IllegalStateException(reason);
        }

        // 检查是否同角色已点过
        if (hasOtherRoleConfirmed(current.eventId(),
                ctx.isDeviceEngineer() ? "device_engineer" : "it_engineer")) {
            // 同角色重复点击：抛 DuplicateConfirmException（**不**写 DLQ，HTTP 409）
            throw new DuplicateConfirmException(row.eventId(), ctx.operatorId(), ctx.operatorRole(), ctx.sessionId());
        }

        // 在 SQLite 事务里推进：先写 audit_log + 更新 events；两人都齐了再 insert ai_meta + 改 status=registered
        try {
            return tx.execute(status -> {
                try {
                    String nowIso = Instant.now().toString();
                    return awaitOrComplete(ctx, current, nowIso, ctx.isDeviceEngineer());
                } catch (DuplicateKeyException dup) {
                    throw new DuplicateConfirmException(row.eventId(), ctx.operatorId(),
                            ctx.operatorRole(), ctx.sessionId());
                }
            });
        } catch (IllegalStateException | DuplicateConfirmException ex) {
            // 兜底：事务内若仍抛这两类，DLQ 已在外层或 catch 分支写过；不重复写
            throw ex;
        } catch (RuntimeException ex) {
            // 兜底：任何未预期异常 → 写 DLQ + 抛出
            dlqHandler.appendToDlq(current, DlqHandler.WORKER_TWO_MAN_CONFIRM,
                    "TWO_MAN_CONFIRM_UNEXPECTED", ex.getMessage());
            throw ex;
        }
    }

    /**
     * 单角色点击的推进路径。
     * <p>逻辑：</p>
     * <ol>
     *   <li>检查另一角色是否已确认（看 audit_log 是否已有 device_engineer_confirmed / it_engineer_confirmed）</li>
     *   <li>若已确认 → 完成注册（写 ai_meta + 改 status=registered + 写 2 行 audit_log）</li>
     *   <li>若未确认 → 切到 awaiting_two_man + 写 1 行 audit_log</li>
     * </ol>
     */
    private ActionOutcome awaitOrComplete(ConfirmContext ctx, EventRepository.EventRow current, String nowIso, boolean isDevice) {
        boolean otherRoleConfirmed = hasOtherRoleConfirmed(current.eventId(), isDevice ? "it_engineer" : "device_engineer");

        if (otherRoleConfirmed) {
            // 两门禁齐全 → 写 ai_meta + 改 status=registered + 写 2 行 audit_log
            // 先写自己这一步的 audit_log（使用 AuditService 便捷方法）
            auditService.recordTwoManConfirmed(null, name(), ctx.operatorId(), ctx.operatorRole(), isDevice);

            // 写 ai_meta
            AiMetaRow row = new AiMetaRow(
                    current.algorithmId(),
                    current.deviceMasterKey(),
                    current.changeType(),
                    current.prevVersionParams(),
                    current.newVersionParams(),
                    current.prevHash(),
                    current.firmwareHash(),
                    current.applicableScope(),
                    nowIso,
                    isDevice ? ctx.operatorId() : findOtherOperator(current.eventId(), "device_engineer"),
                    isDevice ? findOtherOperator(current.eventId(), "it_engineer") : ctx.operatorId(),
                    current.eventId()
            );
            aiMetaRepository.insert(row);

            // events.status=registered + two_man_confirmed_at
            eventRepository.markTwoManConfirmed(current.eventId(), ctx.operatorId(), ctx.operatorId());

            // 第二行 audit_log: registered
            String otherOp = isDevice ? findOtherOperator(current.eventId(), "device_engineer")
                    : findOtherOperator(current.eventId(), "it_engineer");
            String otherRole = isDevice ? "device_engineer" : "it_engineer";
            auditService.recordRegistered(null, name(), ctx.operatorId(), otherOp);

            log.info("TwoManConfirm 双门禁齐全：event_id={} device_op={} it_op={}",
                    current.eventId(),
                    isDevice ? ctx.operatorId() : otherOp,
                    isDevice ? otherOp : ctx.operatorId());

            return ActionOutcome.PROCEED;
        } else {
            // 仅一个角色已点 → events.status=awaiting_two_man + audit_log 2 行
            // 第一次进 awaiting_two_man：先改 status
            jdbc.update("UPDATE events SET status='awaiting_two_man' WHERE event_id=?", current.eventId());
            // 写 device_engineer_confirmed / it_engineer_confirmed
            auditService.recordTwoManConfirmed(null, name(), ctx.operatorId(), ctx.operatorRole(), isDevice);
            // 同时记录 awaiting_two_man 这一过渡 step（便于审计追溯"哪一刻切到等人"）
            auditService.recordAwaitingTwoMan(null, name(), ctx.operatorId(), ctx.operatorRole());

            log.info("TwoManConfirm 单角色已点：event_id={} operator={}({}) 等待另一角色",
                    current.eventId(), ctx.operatorId(), ctx.operatorRole());

            return ActionOutcome.AWAIT;
        }
    }

    /**
     * 检查指定角色是否已对该 event 做过确认（通过 audit_log 查 step 计数）。
     */
    private boolean hasOtherRoleConfirmed(String eventId, String role) {
        String step = "device_engineer".equals(role) ? AuditService.STEP_DEVICE_ENGINEER_CONFIRMED
                : AuditService.STEP_IT_ENGINEER_CONFIRMED;
        Long n = jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event_id=? AND step=?",
                Long.class, eventId, step);
        return n != null && n > 0;
    }

    private String findOtherOperator(String eventId, String role) {
        String step = "device_engineer".equals(role) ? AuditService.STEP_DEVICE_ENGINEER_CONFIRMED
                : AuditService.STEP_IT_ENGINEER_CONFIRMED;
        try {
            return jdbc.queryForObject(
                    "SELECT operator_id FROM audit_log WHERE event_id=? AND step=? ORDER BY id DESC LIMIT 1",
                    String.class, eventId, step);
        } catch (Exception e) {
            return "<UNKNOWN>";
        }
    }
}
