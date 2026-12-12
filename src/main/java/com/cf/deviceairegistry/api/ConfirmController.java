package com.cf.deviceairegistry.api;

import com.cf.deviceairegistry.action.ActionOutcome;
import com.cf.deviceairegistry.action.ConfirmContext;
import com.cf.deviceairegistry.action.TwoManConfirmAction;
import com.cf.deviceairegistry.audit.AuditService;
import com.cf.deviceairegistry.dlq.DlqHandler;
import com.cf.deviceairegistry.event.DuplicateConfirmException;
import com.cf.deviceairegistry.event.EventRepository;
import com.cf.deviceairegistry.event.EventRepository.EventRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 双门禁确认 HTTP 入口 —— POST /api/events/{event_id}/confirm。
 *
 * <h3>职责</h3>
 * <ul>
 *   <li>接收 ConfirmRequest（operator_id / operator_role / session_id）</li>
 *   <li>cookie + body 双向 session_id 校验（防 CSRF + 防同 session_id 跨人重放）</li>
 *   <li>白名单角色校验（仅 device_engineer / it_engineer）</li>
 *   <li>调 TwoManConfirmAction.execute() 推进状态</li>
 *   <li>将 ActionOutcome 映射为 HTTP 200/409/400/401/404</li>
 *   <li>将业务失败（状态非法 / 异常）转写 DLQ（与 DuplicateConfirm 区分）</li>
 * </ul>
 *
 * <h3>HTTP 状态码</h3>
 * <ul>
 *   <li>200 —— 第一角色已点（status=awaiting_two_man） / 第二角色已点（status=registered）</li>
 *   <li>400 —— 请求体字段缺失 / role 非白名单</li>
 *   <li>401 —— 缺失 cookie / cookie 与 body session_id 不一致</li>
 *   <li>404 —— 事件不存在</li>
 *   <li>409 —— 同角色二次确认（DuplicateConfirmException）/ 状态非法（IllegalStateException）</li>
 *   <li>500 —— 未捕获异常（已写 DLQ）</li>
 * </ul>
 *
 * <p><b>WebFlux 形态</b>：所有方法返回 {@link Mono}；无 servlet 依赖。
 * Cookie 来自 {@link ServerHttpRequest#getCookies()}。</p>
 */
@RestController
@RequestMapping("/api/events")
public class ConfirmController {

    private static final Logger log = LoggerFactory.getLogger(ConfirmController.class);

    /** 与前端约定：SSE 拉流用的 session_id 同时存到 cookie + body */
    public static final String SESSION_COOKIE = "device_registry_session";

    private final TwoManConfirmAction twoManConfirmAction;
    private final EventRepository eventRepository;
    private final AuditService auditService;
    private final DlqHandler dlqHandler;

    public ConfirmController(TwoManConfirmAction twoManConfirmAction,
                             EventRepository eventRepository,
                             AuditService auditService,
                             DlqHandler dlqHandler) {
        this.twoManConfirmAction = twoManConfirmAction;
        this.eventRepository = eventRepository;
        this.auditService = auditService;
        this.dlqHandler = dlqHandler;
    }

    /**
     * 双门禁确认端点。
     */
    @PostMapping("/{event_id}/confirm")
    public Mono<ResponseEntity<Map<String, Object>>> confirm(
            @PathVariable("event_id") String eventId,
            @RequestBody(required = false) ConfirmRequest body,
            ServerHttpRequest request) {

        // 1) 请求体校验
        if (body == null || !body.isValid()) {
            return Mono.just(badRequest("请求体字段缺失或为空：operator_id / operator_role / session_id 必填",
                    eventId, null, null));
        }

        // 2) cookie + body session_id 双向校验
        String cookieSession = readCookie(request, SESSION_COOKIE);
        if (cookieSession == null || cookieSession.isBlank()) {
            return Mono.just(unauthorized("缺少会话 cookie：" + SESSION_COOKIE, eventId, body));
        }
        if (!cookieSession.equals(body.sessionId())) {
            return Mono.just(unauthorized("cookie 与 body session_id 不一致", eventId, body));
        }

        // 3) 事件存在性
        Optional<EventRow> rowOpt = eventRepository.findByEventId(eventId);
        if (rowOpt.isEmpty()) {
            Map<String, Object> err = errorBody("event_not_found", "事件不存在 event_id=" + eventId,
                    eventId, body.operatorId(), body.operatorRole());
            return Mono.just(ResponseEntity.status(HttpStatus.NOT_FOUND).body(err));
        }
        EventRow row = rowOpt.get();

        // 4) 构造 ConfirmContext 并调 action（同步阻塞调用 → wrap 到 Mono.fromCallable）
        ConfirmContext ctx = new ConfirmContext(
                body.operatorId(),
                body.operatorRole(),
                body.sessionId(),
                Instant.now().toString()
        );

        try {
            ActionOutcome outcome = twoManConfirmAction.execute(ctx, row);

            // 5) 成功：根据 ActionOutcome 决定 200 + 当前 status
            EventRow after = eventRepository.findByEventId(eventId).orElse(row);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("event_id", eventId);
            resp.put("status", after.status());
            resp.put("operator_id", body.operatorId());
            resp.put("operator_role", body.operatorRole());
            resp.put("outcome", outcome.name());
            if (after.twoManConfirmedAt() != null) {
                resp.put("two_man_confirmed_at", after.twoManConfirmedAt());
            }
            return Mono.just(ResponseEntity.ok(resp));
        } catch (DuplicateConfirmException dup) {
            // 同角色二次确认 → 409，**不**进 DLQ（合法幂等边界）
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "duplicate_confirm");
            err.put("event_id", dup.getEventId());
            err.put("operator_id", dup.getOperatorId());
            err.put("operator_role", dup.getOperatorRole());
            err.put("session_id", dup.getSessionId());
            err.put("message", "同角色已确认过；本次点击视为重放");
            return Mono.just(ResponseEntity.status(HttpStatus.CONFLICT).body(err));
        } catch (IllegalStateException badState) {
            // 状态非法 → 409 + DLQ（DLQ 已在 Action 内写过）
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "invalid_state");
            err.put("event_id", eventId);
            err.put("operator_id", body.operatorId());
            err.put("operator_role", body.operatorRole());
            err.put("message", badState.getMessage());
            return Mono.just(ResponseEntity.status(HttpStatus.CONFLICT).body(err));
        } catch (IllegalArgumentException badInput) {
            // role 非白名单 / 字段非法 → 400
            return Mono.just(badRequest(badInput.getMessage(), eventId, body.operatorId(), body.operatorRole()));
        } catch (RuntimeException ex) {
            // 兜底：未预期异常 → 写 DLQ + 500
            log.error("ConfirmController: 未预期异常 event_id={} reason={}", eventId, ex.getMessage(), ex);
            dlqHandler.appendToDlq(row, DlqHandler.WORKER_TWO_MAN_CONFIRM,
                    "TWO_MAN_CONFIRM_UNEXPECTED", ex.getMessage());
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "internal_error");
            err.put("event_id", eventId);
            err.put("message", "未预期异常，已写 DLQ 待人工排查");
            return Mono.just(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(err));
        }
    }

    // ==================== 工具方法 ====================

    private static String readCookie(ServerHttpRequest request, String name) {
        var cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        HttpCookie cookie = cookies.getFirst(name);
        return cookie == null ? null : cookie.getValue();
    }

    private static ResponseEntity<Map<String, Object>> badRequest(String message, String eventId,
                                                                    String operatorId, String operatorRole) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(errorBody(
                "bad_request", message, eventId, operatorId, operatorRole));
    }

    private static ResponseEntity<Map<String, Object>> unauthorized(String message, String eventId,
                                                                     ConfirmRequest body) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(errorBody(
                "unauthorized", message, eventId,
                body == null ? null : body.operatorId(),
                body == null ? null : body.operatorRole()));
    }

    private static Map<String, Object> errorBody(String code, String message, String eventId,
                                                  String operatorId, String operatorRole) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("error", code);
        err.put("message", message);
        if (eventId != null) {
            err.put("event_id", eventId);
        }
        if (operatorId != null) {
            err.put("operator_id", operatorId);
        }
        if (operatorRole != null) {
            err.put("operator_role", operatorRole);
        }
        return err;
    }
}
