package com.cf.deviceairegistry.stats;

import com.cf.deviceairegistry.event.EventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import reactor.test.StepVerifier;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * StatsController 单测 —— 4 个核心用例（plain Mockito 模式，匹配 ConfirmControllerTest 约定）。
 *
 * <ol>
 *   <li><b>4 字段正确性</b>：mock countDlq/countRegistered 返回 2/1，mock JdbcTemplate 返回 avg=12.5 / redteam=0.5 →
 *       响应 4 字段 = 2 / 1 / 12.5 / 0.5</li>
 *   <li><b>区间过滤</b>：since/until 不同值传给底层 queryForObject（参数化正确）</li>
 *   <li><b>空数据默认 0</b>：mock countDlq/countRegistered/avg/redteam 都返回 0 或 null → 4 字段 = 0 / 0 / 0.0 / 0.0</li>
 *   <li><b>双门禁时延 = 0</b>：mock countRegisteredSince = 0 → AVG SQL 也走 0 分支 → 0.0；不为 NaN / 不为 null</li>
 * </ol>
 *
 * <p>不连真实 SQLite；mock 掉 JdbcTemplate 的 queryForObject 与 EventRepository 的 count*Since。
 * 真实 SQL 路径由 Phase 4 集成步骤覆盖（推 2 非法 + 1 合法 + 等双门禁 → curl GET 验证）。</p>
 */
class StatsControllerTest {

    private EventRepository eventRepository;
    private JdbcTemplate jdbc;
    private StatsController controller;

    @BeforeEach
    void setUp() {
        eventRepository = mock(EventRepository.class);
        jdbc = mock(JdbcTemplate.class);
        controller = new StatsController(eventRepository, jdbc);
    }

    // ==================== Case 1: 4 字段正确性 ====================

    @Test
    void summary_fourFieldsCorrectness() {
        // mock 底层 SQL：intercepted=2 / registered=1 / avg_latency=12.5 / redteam_rate=0.5
        when(eventRepository.countDlqSince(anyString(), anyString())).thenReturn(2L);
        when(eventRepository.countRegisteredSince(anyString(), anyString())).thenReturn(1L);

        // 第一次 queryForObject（avg latency SQL）→ 12.5
        // 第二次 queryForObject（redteam total SQL）→ 4
        // 第三次 queryForObject（redteam intercepted SQL）→ 2
        when(jdbc.queryForObject(anyString(), eq(Double.class), any(), any(), any()))
                .thenReturn(12.5)   // AVG latency
                .thenReturn(null);  // redteam total 不命中（Double.class）
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(), any(), any()))
                .thenReturn(4L)     // redteam total
                .thenReturn(2L);    // redteam intercepted

        StepVerifier.create(controller.summary("2026-10-08T00:00:00Z", "2026-10-15T00:00:00Z"))
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    assertEquals(2, body.get("intercepted_count"));
                    assertEquals(1, body.get("registered_count"));
                    // 12.5 经 roundTo(_, 3) 应保持 12.5
                    assertEquals(12.5, ((Number) body.get("two_man_confirm_avg_latency_sec")).doubleValue(), 0.001);
                    // 0.5 经 roundTo(_, 4) 应保持 0.5
                    assertEquals(0.5, ((Number) body.get("redteam_detection_rate")).doubleValue(), 0.0001);
                    // since/until 回传
                    assertEquals("2026-10-08T00:00:00Z", body.get("since"));
                    assertEquals("2026-10-15T00:00:00Z", body.get("until"));
                })
                .verifyComplete();
    }

    // ==================== Case 2: 区间过滤（since/until 透传） ====================

    @Test
    void summary_rangeFilterPropagatedToQueries() {
        when(eventRepository.countDlqSince(anyString(), anyString())).thenReturn(5L);
        when(eventRepository.countRegisteredSince(anyString(), anyString())).thenReturn(7L);
        when(jdbc.queryForObject(anyString(), eq(Double.class), any(), any(), any())).thenReturn(8.0);
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(), any(), any())).thenReturn(3L);

        // 抓取 since/until 实际传入
        String since = "2026-09-01T00:00:00Z";
        String until = "2026-10-01T00:00:00Z";

        StepVerifier.create(controller.summary(since, until))
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    assertEquals(5, body.get("intercepted_count"));
                    assertEquals(7, body.get("registered_count"));
                    // since / until 回填
                    assertEquals(since, body.get("since"));
                    assertEquals(until, body.get("until"));
                    // window_days 应是 30
                    assertEquals(30, body.get("window_days"));
                })
                .verifyComplete();

        // 验证 countDlqSince 收到 since/until（顺序：[since, until)）
        org.mockito.Mockito.verify(eventRepository).countDlqSince(since, until);
        org.mockito.Mockito.verify(eventRepository).countRegisteredSince(since, until);
    }

    // ==================== Case 3: 空数据默认 0 ====================

    @Test
    void summary_emptyDataAllZero() {
        when(eventRepository.countDlqSince(anyString(), anyString())).thenReturn(0L);
        when(eventRepository.countRegisteredSince(anyString(), anyString())).thenReturn(0L);
        // AVG SQL: 无样本 → COALESCE(..., 0.0) 路径 → 0.0
        when(jdbc.queryForObject(anyString(), eq(Double.class), any(), any(), any())).thenReturn(0.0);
        // redteam total: 0 → 直接返回 0.0（不调第二次 queryForObject）
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(), any(), any())).thenReturn(0L);

        StepVerifier.create(controller.summary(null, null))
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    assertEquals(0, body.get("intercepted_count"));
                    assertEquals(0, body.get("registered_count"));
                    assertEquals(0.0, ((Number) body.get("two_man_confirm_avg_latency_sec")).doubleValue(), 0.0001);
                    assertEquals(0.0, ((Number) body.get("redteam_detection_rate")).doubleValue(), 0.0001);
                })
                .verifyComplete();
    }

    // ==================== Case 4: 双门禁时延 = 0（avg 不为 NaN / null） ====================

    @Test
    void summary_twoManLatencyZeroWhenNoRegistered() {
        // registered_count = 0
        when(eventRepository.countDlqSince(anyString(), anyString())).thenReturn(3L);
        when(eventRepository.countRegisteredSince(anyString(), anyString())).thenReturn(0L);
        // AVG SQL → COALESCE 返回 0.0（不返回 null；不抛异常）
        when(jdbc.queryForObject(anyString(), eq(Double.class), any(), any(), any())).thenReturn(0.0);
        // redteam total → 0（不调 intercepted）
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(), any(), any())).thenReturn(0L);

        StepVerifier.create(controller.summary("2026-10-01T00:00:00Z", "2026-10-15T00:00:00Z"))
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    Object latency = body.get("two_man_confirm_avg_latency_sec");
                    assertNotNull(latency, "two_man_confirm_avg_latency_sec 不应为 null");
                    double latencyVal = ((Number) latency).doubleValue();
                    assertEquals(0.0, latencyVal, 0.0001, "双门禁时延应为 0.0（不是 NaN）");
                    assertTrue(!Double.isNaN(latencyVal), "时延不应为 NaN");
                    assertTrue(!Double.isInfinite(latencyVal), "时延不应为 Infinity");
                })
                .verifyComplete();
    }

    // ==================== 额外 Case 5: since >= until → 400 ====================

    @Test
    void summary_invalidRangeReturns400() {
        StepVerifier.create(controller.summary("2026-10-15T00:00:00Z", "2026-10-01T00:00:00Z"))
                .assertNext(resp -> {
                    assertEquals(400, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    assertEquals("bad_request", body.get("error"));
                    String msg = String.valueOf(body.get("message"));
                    assertTrue(msg.contains("since"), "错误消息应提及 since，实际：" + msg);
                })
                .verifyComplete();
    }

    // ==================== 额外 Case 6: 非法 ISO-8601 → 400 ====================

    @Test
    void summary_invalidTimestampReturns400() {
        StepVerifier.create(controller.summary("not-a-timestamp", null))
                .assertNext(resp -> {
                    assertEquals(400, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    assertEquals("bad_request", body.get("error"));
                })
                .verifyComplete();
    }
}
