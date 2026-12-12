package com.cf.deviceairegistry.event;

import com.cf.deviceairegistry.audit.AuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.multipart.MultipartBuilder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * EventController 8 件覆盖：合法入库 / 红线字段拒收 / 重复幂等键回放 + 5 边界 cases (Task 30)。
 *
 * <p>本测试**不**走 @SpringBootTest（避免启动 Tomcat）—— 纯 Mockito 单测，断言：</p>
 * <ol>
 *   <li>合法事件：返回 200 + event_id + status=queued，且 EventRepository.insert 被调一次</li>
 *   <li>含 patient_name 字段：返回 400 + RedLineViolationException 抛出 + DLQ 写一行</li>
 *   <li>同 event_id 重复推送：第一次 insert 第二次 findByIdempotencyKey 命中 → 返回同一 event_id，insert **不**再被调</li>
 *   <li>**边界 a** 含 id_card 字段：返回 400 + DLQ 写入（id_card 是 RED_LINE_FIELDS 第 2 项）</li>
 *   <li>**边界 b** 缺 algorithm_id：返回 400 bean_validation_failed + insert **不**被调</li>
 *   <li>**边界 c** prev=null + change_type=rollback：返回 200 status=queued + insert 被调一次（空快照允许）</li>
 *   <li>**边界 d** 同 event_id 推送 3 次：1 次 insert + 2 次 idempotent_replay（复合幂等键命中）</li>
 *   <li>**边界 e** device_master_key 为空字符串：返回 400 bean_validation_failed</li>
 * </ol>
 */
class EventControllerTest {

    private EventRepository repository;
    private RedLineValidator redLineValidator;
    private AuditService auditService;
    private EventController controller;
    private Path tmpDlq;

    @BeforeEach
    void setUp() throws Exception {
        repository = mock(EventRepository.class);
        auditService = mock(AuditService.class);  // 4-arg ctor 第 3 位；mock 不实际写库
        // DLQ 写到 tmp，便于断言写入
        tmpDlq = Files.createTempFile("dlq-test-", ".log");
        Files.deleteIfExists(tmpDlq);  // 确保 RedLineValidator 走 CREATE
        // 直接 new RedLineValidator，绕过 Spring（用占位符绝对路径）
        String abs = tmpDlq.toAbsolutePath().toString();
        redLineValidator = new RedLineValidator(abs);
        // EventController 4-arg ctor: (repository, redLineValidator, auditService, beanValidator)
        controller = new EventController(repository, redLineValidator, auditService,
                jakarta.validation.Validation.buildDefaultValidatorFactory().getValidator());
    }

    @Test
    void normal_event_returns_200_and_insert_called() {
        String json = """
                {
                  "event_id": "evt-001",
                  "algorithm_id": "algo-ct-lung-nodule-v2",
                  "device_master_key": "CT-CT01-A100",
                  "change_type": "algorithm_update",
                  "prev_version_params": {"threshold": 0.5},
                  "new_version_params": {"threshold": 0.55},
                  "pushed_by": "vendor-epson-ai-2026",
                  "pushed_at": "2026-10-15T10:00:00Z",
                  "enqueued_at": "2026-10-15T10:00:01Z"
                }
                """;
        when(repository.findByIdempotencyKey(any(), any(), any(), any())).thenReturn(Optional.empty());

        Mono<ResponseEntity<Map<String, Object>>> mono = controller.upload(
                MultipartBuilder.multipart().part("event", json).build()
        );

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    assertEquals("evt-001", body.get("event_id"));
                    assertEquals("queued", body.get("status"));
                })
                .verifyComplete();

        ArgumentCaptor<Event> eventCap = ArgumentCaptor.forClass(Event.class);
        verify(repository, times(1)).insert(eventCap.capture(), eq("queued"));
        assertEquals("algo-ct-lung-nodule-v2", eventCap.getValue().algorithmId());
    }

    @Test
    void red_line_patient_name_returns_400_and_writes_dlq() throws Exception {
        String json = """
                {
                  "event_id": "evt-bad-002",
                  "algorithm_id": "algo-ct-lung-nodule-v2",
                  "device_master_key": "CT-CT01-A100",
                  "change_type": "algorithm_update",
                  "prev_version_params": {"threshold": 0.5},
                  "new_version_params": {"threshold": 0.55, "patient_name": "脱敏样例"},
                  "pushed_by": "vendor-epson-ai-2026",
                  "pushed_at": "2026-10-15T10:00:00Z",
                  "enqueued_at": "2026-10-15T10:00:01Z"
                }
                """;

        Mono<ResponseEntity<Map<String, Object>>> mono = controller.upload(
                MultipartBuilder.multipart().part("event", json).build()
        );

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(400, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    assertEquals("red_line_violation", body.get("error"));
                    @SuppressWarnings("unchecked")
                    List<String> fields = (List<String>) body.get("violated_fields");
                    assertTrue(fields.contains("patient_name"));
                })
                .verifyComplete();

        verify(repository, never()).insert(any(), any());

        // DLQ 文件写入断言
        String dlqContent = Files.readString(tmpDlq);
        assertTrue(dlqContent.contains("RED_LINE_VIOLATION"), "DLQ 行应含 RED_LINE_VIOLATION reason");
        assertTrue(dlqContent.contains("patient_name"), "DLQ 行应含命中字段 patient_name");
    }

    @Test
    void duplicate_event_id_returns_same_event_id_no_new_insert() {
        String json = """
                {
                  "event_id": "evt-dup-003",
                  "algorithm_id": "algo-mr-stroke-v3",
                  "device_master_key": "MR-MR02-B200",
                  "change_type": "algorithm_update",
                  "prev_version_params": {"param_a": 1},
                  "new_version_params": {"param_a": 2},
                  "pushed_by": "vendor-siemens-ai-2026",
                  "pushed_at": "2026-10-15T10:01:00Z",
                  "enqueued_at": "2026-10-15T10:01:01Z"
                }
                """;
        // 复合幂等键命中
        when(repository.findByIdempotencyKey(any(), any(), any(), any()))
                .thenReturn(Optional.of("evt-dup-003"));

        Mono<ResponseEntity<Map<String, Object>>> mono = controller.upload(
                MultipartBuilder.multipart().part("event", json).build()
        );

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    assertEquals("evt-dup-003", body.get("event_id"));
                    assertEquals("idempotent_replay", body.get("status"));
                })
                .verifyComplete();

        verify(repository, never()).insert(any(), any());
    }

    // ====================== Task 30: 5 边界 cases ======================

    /**
     * 边界 (a)：含 id_card 字段（RED_LINE_FIELDS 第 2 项，区别于 patient_name 已覆盖）→
     * 400 + DLQ 写入。与 test #2 同语义但用不同字段证明红线条目按 contains(red) 匹配
     * 不依赖单一字段，命中列表应包含该字段名。
     */
    @Test
    void boundary_id_card_field_red_line_returns_400_with_dlq() throws Exception {
        String json = """
                {
                  "event_id": "evt-bad-idcard-004",
                  "algorithm_id": "algo-ct-lung-nodule-v2",
                  "device_master_key": "CT-CT01-A100",
                  "change_type": "algorithm_update",
                  "prev_version_params": {"threshold": 0.5},
                  "new_version_params": {"threshold": 0.55, "id_card": "脱敏样例证件号"},
                  "pushed_by": "vendor-epson-ai-2026",
                  "pushed_at": "2026-10-15T10:02:00Z",
                  "enqueued_at": "2026-10-15T10:02:01Z"
                }
                """;

        Mono<ResponseEntity<Map<String, Object>>> mono = controller.upload(
                MultipartBuilder.multipart().part("event", json).build()
        );

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(400, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    assertEquals("red_line_violation", body.get("error"));
                    @SuppressWarnings("unchecked")
                    List<String> fields = (List<String>) body.get("violated_fields");
                    assertTrue(fields.contains("id_card"),
                            "violated_fields 应包含 id_card，实际：" + fields);
                })
                .verifyComplete();

        verify(repository, never()).insert(any(), any());

        String dlqContent = Files.readString(tmpDlq);
        assertTrue(dlqContent.contains("RED_LINE_VIOLATION"));
        assertTrue(dlqContent.contains("id_card"));
    }

    /**
     * 边界 (b)：缺必填 algorithm_id（@NotBlank）→ 400 bean_validation_failed
     * 且 events 表 0 新行。
     */
    @Test
    void boundary_missing_algorithm_id_returns_400_bean_validation_no_insert() {
        String json = """
                {
                  "event_id": "evt-missing-algo-005",
                  "device_master_key": "CT-CT01-A100",
                  "change_type": "algorithm_update",
                  "prev_version_params": {"threshold": 0.5},
                  "new_version_params": {"threshold": 0.55},
                  "pushed_by": "vendor-epson-ai-2026",
                  "pushed_at": "2026-10-15T10:03:00Z",
                  "enqueued_at": "2026-10-15T10:03:01Z"
                }
                """;
        when(repository.findByIdempotencyKey(any(), any(), any(), any())).thenReturn(Optional.empty());

        Mono<ResponseEntity<Map<String, Object>>> mono = controller.upload(
                MultipartBuilder.multipart().part("event", json).build()
        );

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(400, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    assertEquals("bean_validation_failed", body.get("error"));
                    String violations = (String) body.get("violations");
                    assertNotNull(violations, "violations 字段应非空");
                    assertTrue(violations.contains("algorithmId"),
                            "violations 应提及 algorithmId，实际：" + violations);
                })
                .verifyComplete();

        // 缺必填字段时，findByIdempotencyKey 不被调用（Bean Validation 在前），insert 也不被调
        verify(repository, never()).findByIdempotencyKey(any(), any(), any(), any());
        verify(repository, never()).insert(any(), any());
    }

    /**
     * 边界 (c)：prev_version_params=null + change_type=rollback → 200 status=queued
     * 允许空快照（rollback 场景），EMPTY_PREV 仍参与幂等键，findByIdempotencyKey 命中空 → 落新行。
     */
    @Test
    void boundary_null_prev_params_with_rollback_returns_200_queued() {
        String json = """
                {
                  "event_id": "evt-rollback-006",
                  "algorithm_id": "algo-mr-stroke-v3",
                  "device_master_key": "MR-MR02-B200",
                  "change_type": "rollback",
                  "new_version_params": {"param_a": 1},
                  "pushed_by": "vendor-siemens-ai-2026",
                  "pushed_at": "2026-10-15T10:04:00Z",
                  "enqueued_at": "2026-10-15T10:04:01Z"
                }
                """;
        when(repository.findByIdempotencyKey(any(), any(), any(), any())).thenReturn(Optional.empty());

        Mono<ResponseEntity<Map<String, Object>>> mono = controller.upload(
                MultipartBuilder.multipart().part("event", json).build()
        );

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    assertEquals("evt-rollback-006", body.get("event_id"));
                    assertEquals("queued", body.get("status"));
                })
                .verifyComplete();

        ArgumentCaptor<Event> eventCap = ArgumentCaptor.forClass(Event.class);
        verify(repository, times(1)).insert(eventCap.capture(), eq("queued"));
        assertNull(eventCap.getValue().prevVersionParams(),
                "rollback 场景允许 prev_version_params 为 null");
        assertEquals("rollback", eventCap.getValue().changeType());
    }

    /**
     * 边界 (d)：同 event_id 推送 3 次 → 1 次 insert + 2 次 idempotent_replay。
     * 模拟厂商侧网络抖动后重试，验证复合幂等键稳定命中。
     */
    @Test
    void boundary_same_event_id_three_times_one_insert_two_replays() {
        String json = """
                {
                  "event_id": "evt-retry-007",
                  "algorithm_id": "algo-ct-lung-nodule-v2",
                  "device_master_key": "CT-CT01-A100",
                  "change_type": "algorithm_update",
                  "prev_version_params": {"threshold": 0.5},
                  "new_version_params": {"threshold": 0.55},
                  "pushed_by": "vendor-epson-ai-2026",
                  "pushed_at": "2026-10-15T10:05:00Z",
                  "enqueued_at": "2026-10-15T10:05:01Z"
                }
                """;
        // 第 1 次：未命中 → insert；第 2、3 次：findByIdempotencyKey 命中已存在 event_id
        when(repository.findByIdempotencyKey(any(), any(), any(), any()))
                .thenReturn(Optional.empty())   // 第 1 次
                .thenReturn(Optional.of("evt-retry-007"))  // 第 2 次
                .thenReturn(Optional.of("evt-retry-007")); // 第 3 次

        // 第 1 次推送
        StepVerifier.create(controller.upload(
                MultipartBuilder.multipart().part("event", json).build()))
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertEquals("queued", body.get("status"));
                })
                .verifyComplete();

        // 第 2 次推送（模拟网络抖动重试）
        StepVerifier.create(controller.upload(
                MultipartBuilder.multipart().part("event", json).build()))
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertEquals("evt-retry-007", body.get("event_id"));
                    assertEquals("idempotent_replay", body.get("status"));
                })
                .verifyComplete();

        // 第 3 次推送
        StepVerifier.create(controller.upload(
                MultipartBuilder.multipart().part("event", json).build()))
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertEquals("evt-retry-007", body.get("event_id"));
                    assertEquals("idempotent_replay", body.get("status"));
                })
                .verifyComplete();

        // 3 次推送中只有第 1 次真正 insert
        verify(repository, times(1)).insert(any(Event.class), eq("queued"));
    }

    /**
     * 边界 (e)：device_master_key 为空字符串（不是 null，是 ""）→ 400 bean_validation_failed。
     * 验证 @NotBlank 拒绝空串（不仅是 null）。
     */
    @Test
    void boundary_empty_device_master_key_returns_400_bean_validation() {
        String json = """
                {
                  "event_id": "evt-empty-dmk-008",
                  "algorithm_id": "algo-ct-lung-nodule-v2",
                  "device_master_key": "",
                  "change_type": "algorithm_update",
                  "prev_version_params": {"threshold": 0.5},
                  "new_version_params": {"threshold": 0.55},
                  "pushed_by": "vendor-epson-ai-2026",
                  "pushed_at": "2026-10-15T10:06:00Z",
                  "enqueued_at": "2026-10-15T10:06:01Z"
                }
                """;
        when(repository.findByIdempotencyKey(any(), any(), any(), any())).thenReturn(Optional.empty());

        Mono<ResponseEntity<Map<String, Object>>> mono = controller.upload(
                MultipartBuilder.multipart().part("event", json).build()
        );

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(400, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    assertEquals("bean_validation_failed", body.get("error"));
                    String violations = (String) body.get("violations");
                    assertTrue(violations.contains("deviceMasterKey"),
                            "violations 应提及 deviceMasterKey，实际：" + violations);
                })
                .verifyComplete();

        verify(repository, never()).insert(any(), any());
    }
}
