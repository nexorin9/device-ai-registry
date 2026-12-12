package com.cf.deviceairegistry.lineage;

import com.cf.deviceairegistry.api.PipelineEventBus;
import com.cf.deviceairegistry.event.EventRepository;
import com.cf.deviceairegistry.event.EventRepository.EventRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * TraceController 单测 —— 5 个核心用例（plain Mockito + StepVerifier 模式，
 * 匹配 {@code ConfirmControllerTest} 的测试约定 —— 不用 {@code @WebMvcTest}，
 * 直接 {@code new TraceController(...)} 调业务方法）。
 *
 * <ol>
 *   <li>POST /api/trace/run + 合法 event_id → 200 + trace_id + status=queued</li>
 *   <li>POST /api/trace/run + event_id 在 events 表不存在 → 404</li>
 *   <li>POST /api/trace/run + 缺 event_id → 400 bad_request</li>
 *   <li>@Async 跑通：dagBuilder + reportGenerator 走完后 trace_requests.status=done + publishTraceDone 触发</li>
 *   <li>@Async 失败：dagBuilder 抛异常 → trace_requests.status=failed + error_message 有内容</li>
 * </ol>
 *
 * <p>本项目为 WebFlux 形态（无 {@code jakarta.servlet} 类路径），故**不**使用
 * {@code @WebMvcTest} / {@code MockMvc}；直接 {@code new TraceController(...)}
 * 调业务方法，{@link Mono} 用 {@link StepVerifier} 验证。</p>
 */
class TraceControllerTest {

    private static final String EVENT_ID = "EVT-20261015-100";
    private static final String TRACE_ID_PREFIX = "trace-";

    private JdbcTemplate jdbc;
    private EventRepository eventRepository;
    private LineageDagBuilder dagBuilder;
    private ImpactReportGenerator reportGenerator;
    private PipelineEventBus eventBus;
    private TraceController controller;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        eventRepository = mock(EventRepository.class);
        dagBuilder = mock(LineageDagBuilder.class);
        reportGenerator = mock(ImpactReportGenerator.class);
        eventBus = new PipelineEventBus();
        controller = new TraceController(jdbc, eventRepository, dagBuilder, reportGenerator, eventBus);

        // 默认让 findByEventId 返回 sample row（标识 event_id 存在）
        when(eventRepository.findByEventId(EVENT_ID)).thenReturn(Optional.of(sampleRow()));
    }

    private EventRow sampleRow() {
        return new EventRow(
                EVENT_ID,
                "ALG-CT-001",
                "DEV-CT-01",
                "algorithm_update",
                "{\"v\":1}",
                "{\"v\":2}",
                "prev-hash-1",
                null,
                "trainset-A",
                "{\"scope\":1}",
                "OP-IT-001",
                "2026-10-15T12:00:00Z",
                "2026-10-15T12:00:01Z",
                null,
                "registered",
                0.05,
                null);
    }

    private LineageDag sampleDag() {
        return new LineageDag(
                "ALG-CT-001",
                "DEV-CT-01",
                java.util.List.of(
                        new LineageDag.Node("ALG-CT-001", "algorithm", "肺结节 v2"),
                        new LineageDag.Node("DEV-CT-01", "device", "CT-01")),
                java.util.List.of(
                        new LineageDag.Edge("ALG-CT-001", "DEV-CT-01", "registered_for")),
                java.util.List.of(java.util.Set.of("ALG-CT-001", "DEV-CT-01")),
                java.util.List.of(
                        new LineageDag.ExamRow("EXAM-1", "RPT-1", Boolean.TRUE, "2026-10-15T08:00:00Z"),
                        new LineageDag.ExamRow("EXAM-2", "RPT-2", Boolean.FALSE, "2026-10-15T09:00:00Z")));
    }

    // ==================== Case 1: 合法 event_id → 200 + trace_id + status=queued ====================

    @Test
    void run_legalEventId_returns200_withTraceIdAndQueuedStatus() {
        TraceController.TraceRunRequest body = new TraceController.TraceRunRequest(
                EVENT_ID, null, null);

        Mono<ResponseEntity<Map<String, Object>>> mono = controller.run(body);

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> respBody = resp.getBody();
                    assertNotNull(respBody);
                    String traceId = (String) respBody.get("trace_id");
                    assertNotNull(traceId);
                    assertTrue(traceId.startsWith(TRACE_ID_PREFIX),
                            "trace_id 应以 'trace-' 开头，实际：" + traceId);
                    assertEquals("queued", respBody.get("status"));
                    assertNotNull(respBody.get("requested_at"));
                })
                .verifyComplete();

        // 同步路径：插了 trace_requests 行（status=queued）
        // 注：runTraceAsync 在单测里同步执行，所以一共会有 3 次 update（INSERT + running + done）
        verify(jdbc, times(1)).update(org.mockito.ArgumentMatchers.contains("INSERT INTO trace_requests"),
                org.mockito.ArgumentMatchers.<Object[]>any());
        // 总 update 次数 = INSERT + UPDATE running + UPDATE done = 3
        verify(jdbc, times(3)).update(anyString(), org.mockito.ArgumentMatchers.<Object[]>any());
    }

    // ==================== Case 2: event_id 在 events 表不存在 → 404 ====================

    @Test
    void run_eventIdNotInEventsTable_returns404() {
        when(eventRepository.findByEventId("EVT-NOT-EXIST")).thenReturn(Optional.empty());

        TraceController.TraceRunRequest body = new TraceController.TraceRunRequest(
                "EVT-NOT-EXIST", null, null);

        StepVerifier.create(controller.run(body))
                .assertNext(resp -> {
                    assertEquals(404, resp.getStatusCode().value());
                    Map<String, Object> respBody = resp.getBody();
                    assertNotNull(respBody);
                    String errorMsg = String.valueOf(respBody.get("error"));
                    assertTrue(errorMsg.contains("EVT-NOT-EXIST"),
                            "404 消息应包含 event_id，实际：" + errorMsg);
                })
                .verifyComplete();

        // 404 路径不写 trace_requests
        verify(jdbc, times(0)).update(anyString(), org.mockito.ArgumentMatchers.<Object[]>any());
    }

    // ==================== Case 3: 缺 event_id → 400 ====================

    @Test
    void run_missingEventId_returns400() {
        // 3a: 整个 body 为 null
        StepVerifier.create(controller.run(null))
                .assertNext(resp -> assertEquals(400, resp.getStatusCode().value()))
                .verifyComplete();

        // 3b: body.eventId 为 null
        TraceController.TraceRunRequest nullEventIdBody = new TraceController.TraceRunRequest(
                null, null, null);
        StepVerifier.create(controller.run(nullEventIdBody))
                .assertNext(resp -> {
                    assertEquals(400, resp.getStatusCode().value());
                    assertEquals("event_id 必填", resp.getBody().get("error"));
                })
                .verifyComplete();

        // 3c: body.eventId 为空字符串
        TraceController.TraceRunRequest blankEventIdBody = new TraceController.TraceRunRequest(
                "  ", null, null);
        StepVerifier.create(controller.run(blankEventIdBody))
                .assertNext(resp -> assertEquals(400, resp.getStatusCode().value()))
                .verifyComplete();

        // 缺 event_id 路径不写 trace_requests
        verify(jdbc, times(0)).update(anyString(), org.mockito.ArgumentMatchers.<Object[]>any());
    }

    // ==================== Case 4: @Async 跑通 → status=done + publishTraceDone 触发 ====================

    @Test
    void runTraceAsync_success_writesDoneStatusAndPublishesTraceDoneEvent() {
        // 准备：DAG 构建 + 报告生成 mock
        when(dagBuilder.buildLineage(eq(EVENT_ID), any(), any())).thenReturn(sampleDag());
        Path reportPath = Paths.get("reports", "lineage", "trace-xyz.md");
        when(reportGenerator.generate(anyString(), any(LineageDag.class))).thenReturn(reportPath);

        // 调 @Async 方法（测试里直接调，跳过 Spring 线程池切线程）
        controller.runTraceAsync("trace-xyz", EVENT_ID, null, null);

        // 断言：status -> running 一次，status -> done 一次，总共 2 次 update
        verify(jdbc, times(2)).update(anyString(), org.mockito.ArgumentMatchers.<Object[]>any());

        // 断言：reportGenerator.generate 被调过
        verify(reportGenerator, times(1)).generate(eq("trace-xyz"), any(LineageDag.class));
        verify(dagBuilder, times(1)).buildLineage(eq(EVENT_ID), any(), any());

        // 断言：eventBus 收到 trace_done 事件（type=trace_done）
        assertEquals(1, eventBus.bufferSize(), "trace_done 事件应入环形缓冲");
        PipelineEventBus.PipelineEvent published = eventBus.lastBuffered();
        assertNotNull(published);
        assertEquals("trace-xyz", published.eventId(), "trace_done.eventId 应等于 trace_id");
        assertEquals("trace_done", published.status());
        assertEquals("ALG-CT-001", published.algorithmId());
        assertEquals("DEV-CT-01", published.deviceMasterKey());
        assertEquals("trace_done", published.sseEvent(), "SSE event 字段应为 trace_done");
    }

    // ==================== Case 5: @Async 失败 → status=failed + error_message 有内容 ====================

    @Test
    void runTraceAsync_dagBuilderThrows_writesFailedStatus() {
        // dagBuilder 抛 RuntimeException（模拟 lineage 构建失败）
        when(dagBuilder.buildLineage(eq(EVENT_ID), any(), any()))
                .thenThrow(new RuntimeException("simulated DAG build failure"));

        // 调 @Async 方法
        controller.runTraceAsync("trace-fail-001", EVENT_ID, null, null);

        // 断言：reportGenerator.generate 没被调
        verify(reportGenerator, times(0)).generate(anyString(), any(LineageDag.class));
        // 断言：eventBus 没收到 trace_done 事件
        assertEquals(0, eventBus.bufferSize(), "失败路径不应推 trace_done 事件");

        // 断言：trace_requests 写了 status=failed + error_message
        // 总 update 次数 = UPDATE running + UPDATE failed = 2
        verify(jdbc, times(2)).update(anyString(), org.mockito.ArgumentMatchers.<Object[]>any());
    }

    // ==================== Case 6 (辅助): since/until 格式非法 → 400 ====================

    @Test
    void run_invalidSinceFormat_returns400() {
        TraceController.TraceRunRequest body = new TraceController.TraceRunRequest(
                EVENT_ID, "not-a-date", "2026-10-15");

        StepVerifier.create(controller.run(body))
                .assertNext(resp -> {
                    assertEquals(400, resp.getStatusCode().value());
                    String errorMsg = String.valueOf(resp.getBody().get("error"));
                    assertTrue(errorMsg.contains("yyyy-MM-dd"),
                            "400 消息应提示日期格式，实际：" + errorMsg);
                })
                .verifyComplete();
    }
}
