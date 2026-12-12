package com.cf.deviceairegistry.api;

import com.cf.deviceairegistry.action.ActionOutcome;
import com.cf.deviceairegistry.action.ConfirmContext;
import com.cf.deviceairegistry.action.TwoManConfirmAction;
import com.cf.deviceairegistry.audit.AuditService;
import com.cf.deviceairegistry.dlq.DlqHandler;
import com.cf.deviceairegistry.event.DuplicateConfirmException;
import com.cf.deviceairegistry.event.EventRepository;
import com.cf.deviceairegistry.event.EventRepository.EventRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ConfirmController 单测 —— 7 个核心用例（plain Mockito + StepVerifier 模式，匹配
 * {@code EventControllerTest} 的测试约定）。
 *
 * <ol>
 *   <li>device_engineer 单角色点击 → 200 + status=awaiting_two_man + outcome=AWAIT</li>
 *   <li>it_engineer 二次点击（device_engineer 已确认过）→ 200 + status=registered + outcome=PROCEED</li>
 *   <li>同 operator_id 重复点击 → 409 duplicate_confirm（**不**走 DLQ）</li>
 *   <li>cookie 缺失 → 401 unauthorized</li>
 *   <li>cookie 与 body session_id 不一致 → 401 unauthorized</li>
 *   <li>请求体字段缺失 → 400 bad_request</li>
 *   <li>事件不存在 → 404 event_not_found</li>
 * </ol>
 *
 * <p>本项目为 WebFlux 形态（无 {@code jakarta.servlet} 类路径），故**不**使用
 * {@code @WebMvcTest} / {@code MockMvc}；直接 {@code new ConfirmController(...)}
 * + 模拟 {@link ServerHttpRequest}（用 {@link MockServerHttpRequest} 携带 cookie）。</p>
 */
class ConfirmControllerTest {

    private static final String EVENT_ID = "EVT-20261015-001";
    private static final String SESSION_ID = "sess-abc-12345";
    private static final String SESSION_COOKIE_NAME = ConfirmController.SESSION_COOKIE;

    private TwoManConfirmAction twoManConfirmAction;
    private EventRepository eventRepository;
    private AuditService auditService;
    private DlqHandler dlqHandler;
    private ConfirmController controller;

    @BeforeEach
    void setUp() {
        twoManConfirmAction = mock(TwoManConfirmAction.class);
        eventRepository = mock(EventRepository.class);
        auditService = mock(AuditService.class);
        dlqHandler = mock(DlqHandler.class);
        controller = new ConfirmController(twoManConfirmAction, eventRepository, auditService, dlqHandler);

        // 默认让 findByEventId 返回 sample row
        when(eventRepository.findByEventId(EVENT_ID)).thenReturn(Optional.of(sampleRow()));
    }

    private EventRow sampleRow() {
        return new EventRow(
                EVENT_ID,        // eventId
                "ALG-X1",        // algorithmId
                "DEV-LIS-99",    // deviceMasterKey
                "lifecycle",     // changeType
                "{\"v\":1}",     // prevVersionParams
                "{\"v\":2}",     // newVersionParams
                "prev-hash-1",   // prevHash
                "fw-hash-1",     // firmwareHash
                null,            // trainingSetClaim
                "{\"scope\":1}", // applicableScope (JSON String, see EventRow)
                "OP-IT-001",     // pushedBy
                "2026-10-15T12:00:00Z",  // pushedAt
                "2026-10-15T12:00:01Z",  // enqueuedAt
                null,            // twoManConfirmedAt
                "transforming",  // status
                0.05,            // suspiciousScore
                null             // dlqReason
        );
    }

    private EventRow awaitingRow() {
        return new EventRow(
                EVENT_ID, "ALG-X1", "DEV-LIS-99", "lifecycle",
                "{\"v\":1}", "{\"v\":2}", "prev-hash-1", "fw-hash-1",
                null, "{\"scope\":1}", "OP-IT-001",
                "2026-10-15T12:00:00Z", "2026-10-15T12:00:01Z",
                null, "awaiting_two_man", 0.05, null);
    }

    private EventRow registeredRow() {
        return new EventRow(
                EVENT_ID, "ALG-X1", "DEV-LIS-99", "lifecycle",
                "{\"v\":1}", "{\"v\":2}", "prev-hash-1", "fw-hash-1",
                null, "{\"scope\":1}", "OP-IT-001",
                "2026-10-15T12:00:00Z", "2026-10-15T12:00:01Z",
                "2026-10-15T12:30:00Z", "registered", 0.05, null);
    }

    /**
     * 构造一个带 {@code device_registry_session} cookie 的 ServerHttpRequest。
     */
    private ServerHttpRequest requestWithCookie(String cookieValue) {
        return MockServerHttpRequest.post("/api/events/{event_id}/confirm", EVENT_ID)
                .cookie(new HttpCookie(SESSION_COOKIE_NAME, cookieValue))
                .build();
    }

    // ==================== Case 1: device_engineer 单点 → 200 / awaiting_two_man ====================

    @Test
    void confirm_deviceEngineer_singleClick_returns200_awaitingTwoMan() {
        when(twoManConfirmAction.execute(any(ConfirmContext.class), any(EventRow.class)))
                .thenReturn(ActionOutcome.AWAIT);
        // 二次查表拿到 awaiting 状态
        when(eventRepository.findByEventId(EVENT_ID))
                .thenReturn(Optional.of(sampleRow()))
                .thenReturn(Optional.of(awaitingRow()));

        ConfirmRequest body = new ConfirmRequest("OP-DEVICE-001", "device_engineer", SESSION_ID);
        ServerHttpRequest request = requestWithCookie(SESSION_ID);

        Mono<ResponseEntity<Map<String, Object>>> mono = controller.confirm(EVENT_ID, body, request);

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> respBody = resp.getBody();
                    assertNotNull(respBody);
                    assertEquals(EVENT_ID, respBody.get("event_id"));
                    assertEquals("awaiting_two_man", respBody.get("status"));
                    assertEquals("OP-DEVICE-001", respBody.get("operator_id"));
                    assertEquals("device_engineer", respBody.get("operator_role"));
                    assertEquals("AWAIT", respBody.get("outcome"));
                })
                .verifyComplete();

        // 调过 action 一次，且**没有**写 DLQ
        verify(twoManConfirmAction, times(1))
                .execute(any(ConfirmContext.class), any(EventRow.class));
        verify(dlqHandler, never()).appendToDlq(any(EventRow.class), anyString(), anyString(), anyString());
    }

    // ==================== Case 2: it_engineer 二次点击 → 200 / registered ====================

    @Test
    void confirm_itEngineer_secondClick_returns200_registered() {
        when(twoManConfirmAction.execute(any(ConfirmContext.class), any(EventRow.class)))
                .thenReturn(ActionOutcome.PROCEED);
        when(eventRepository.findByEventId(EVENT_ID))
                .thenReturn(Optional.of(sampleRow()))
                .thenReturn(Optional.of(registeredRow()));

        ConfirmRequest body = new ConfirmRequest("OP-IT-001", "it_engineer", SESSION_ID);
        ServerHttpRequest request = requestWithCookie(SESSION_ID);

        StepVerifier.create(controller.confirm(EVENT_ID, body, request))
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> respBody = resp.getBody();
                    assertNotNull(respBody);
                    assertEquals("registered", respBody.get("status"));
                    assertEquals("OP-IT-001", respBody.get("operator_id"));
                    assertEquals("it_engineer", respBody.get("operator_role"));
                    assertEquals("PROCEED", respBody.get("outcome"));
                    assertEquals("2026-10-15T12:30:00Z", respBody.get("two_man_confirmed_at"));
                })
                .verifyComplete();

        verify(twoManConfirmAction, times(1))
                .execute(any(ConfirmContext.class), any(EventRow.class));
    }

    // ==================== Case 3: 同 operator_id 重复点 → 409 duplicate_confirm（不走 DLQ） ====================

    @Test
    void confirm_duplicateOperatorId_returns409_noDlq() {
        when(twoManConfirmAction.execute(any(ConfirmContext.class), any(EventRow.class)))
                .thenThrow(new DuplicateConfirmException(EVENT_ID, "OP-DEVICE-001",
                        "device_engineer", SESSION_ID));

        ConfirmRequest body = new ConfirmRequest("OP-DEVICE-001", "device_engineer", SESSION_ID);
        ServerHttpRequest request = requestWithCookie(SESSION_ID);

        StepVerifier.create(controller.confirm(EVENT_ID, body, request))
                .assertNext(resp -> {
                    assertEquals(409, resp.getStatusCode().value());
                    Map<String, Object> respBody = resp.getBody();
                    assertNotNull(respBody);
                    assertEquals("duplicate_confirm", respBody.get("error"));
                    assertEquals(EVENT_ID, respBody.get("event_id"));
                    assertEquals("OP-DEVICE-001", respBody.get("operator_id"));
                    assertEquals("device_engineer", respBody.get("operator_role"));
                    assertEquals("同角色已确认过；本次点击视为重放", respBody.get("message"));
                })
                .verifyComplete();

        // DuplicateConfirm 走 409 路径，**不**写 DLQ
        verify(dlqHandler, never()).appendToDlq(any(EventRow.class), anyString(), anyString(), anyString());
    }

    // ==================== Case 4: 缺失 cookie → 401 unauthorized ====================

    @Test
    void confirm_missingCookie_returns401() {
        // 显式无 cookie 的请求
        ServerHttpRequest request = MockServerHttpRequest
                .post("/api/events/{event_id}/confirm", EVENT_ID)
                .build();

        ConfirmRequest body = new ConfirmRequest("OP-DEVICE-001", "device_engineer", SESSION_ID);

        StepVerifier.create(controller.confirm(EVENT_ID, body, request))
                .assertNext(resp -> {
                    assertEquals(401, resp.getStatusCode().value());
                    Map<String, Object> respBody = resp.getBody();
                    assertNotNull(respBody);
                    assertEquals("unauthorized", respBody.get("error"));
                    String message = String.valueOf(respBody.get("message"));
                    assertTrue(message.contains(SESSION_COOKIE_NAME),
                            "401 消息应包含 cookie 名，实际：" + message);
                    assertEquals("OP-DEVICE-001", respBody.get("operator_id"));
                    assertEquals("device_engineer", respBody.get("operator_role"));
                })
                .verifyComplete();

        // 401 路径不调 action
        verify(twoManConfirmAction, never())
                .execute(any(ConfirmContext.class), any(EventRow.class));
    }

    // ==================== Case 5: cookie 与 body session_id 不一致 → 401 ====================

    @Test
    void confirm_cookieSessionMismatch_returns401() {
        ServerHttpRequest request = requestWithCookie("different-session-id");

        ConfirmRequest body = new ConfirmRequest("OP-DEVICE-001", "device_engineer", SESSION_ID);

        StepVerifier.create(controller.confirm(EVENT_ID, body, request))
                .assertNext(resp -> {
                    assertEquals(401, resp.getStatusCode().value());
                    Map<String, Object> respBody = resp.getBody();
                    assertNotNull(respBody);
                    assertEquals("unauthorized", respBody.get("error"));
                    assertEquals("cookie 与 body session_id 不一致", respBody.get("message"));
                })
                .verifyComplete();

        verify(twoManConfirmAction, never())
                .execute(any(ConfirmContext.class), any(EventRow.class));
    }

    // ==================== Case 6: 请求体字段缺失 → 400 ====================

    @Test
    void confirm_missingBodyFields_returns400() {
        // body.operatorRole == null
        ConfirmRequest badBody = new ConfirmRequest("OP-DEVICE-001", null, SESSION_ID);
        ServerHttpRequest request = requestWithCookie(SESSION_ID);

        StepVerifier.create(controller.confirm(EVENT_ID, badBody, request))
                .assertNext(resp -> {
                    assertEquals(400, resp.getStatusCode().value());
                    Map<String, Object> respBody = resp.getBody();
                    assertNotNull(respBody);
                    assertEquals("bad_request", respBody.get("error"));
                })
                .verifyComplete();

        verify(twoManConfirmAction, never())
                .execute(any(ConfirmContext.class), any(EventRow.class));
    }

    // ==================== Case 7: 事件不存在 → 404 ====================

    @Test
    void confirm_eventNotFound_returns404() {
        when(eventRepository.findByEventId("EVT-NOT-EXIST")).thenReturn(Optional.empty());

        ConfirmRequest body = new ConfirmRequest("OP-DEVICE-001", "device_engineer", SESSION_ID);
        ServerHttpRequest request = requestWithCookie(SESSION_ID);

        StepVerifier.create(controller.confirm("EVT-NOT-EXIST", body, request))
                .assertNext(resp -> {
                    assertEquals(404, resp.getStatusCode().value());
                    Map<String, Object> respBody = resp.getBody();
                    assertNotNull(respBody);
                    assertEquals("event_not_found", respBody.get("error"));
                })
                .verifyComplete();

        verify(twoManConfirmAction, never())
                .execute(any(ConfirmContext.class), any(EventRow.class));
    }
}
