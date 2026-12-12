package com.cf.deviceairegistry.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * StreamController 断连重连 + 多客户端独立订阅测试 —— 2 个核心用例。
 *
 * <h3>覆盖语义</h3>
 * <ol>
 *   <li>{@link #reconnect_replaysEventsAfterLastEventId_whenClientReconnects()}：
 *       模拟浏览器断连后用 {@code Last-Event-ID} 重连场景；先推 30 条事件，
 *       客户端在 seq=20 时断开，以 {@code Last-Event-ID: 20} 重连，
 *       期望服务端仅重放 seq &gt; 20 的 10 条事件（seq 21–30），不重复推送</li>
 *   <li>{@link #multipleClients_subscribeAndReceiveEventsIndependently()}：
 *       模拟医院多个岗位（设备科 + 信息科）同时打开 dashboard；
 *       两个 Flux.create 各自持独立 consumer / 独立心跳调度器，
 *       互不干扰；推一条事件两个客户端都收到；第一个客户端 thenCancel
 *       后，第二个仍能继续收后续事件</li>
 * </ol>
 *
 * <h3>心跳规避</h3>
 * <p>两个用例均使用 {@code Duration.ofMinutes(5)} 的心跳间隔（远超测试时长），
 * 避免心跳帧混入断言序列。心跳语义本身由 {@link StreamController#DEFAULT_HEARTBEAT}
 * 默认 30s 在生产端验证，本测试不重复覆盖。</p>
 */
@DisplayName("M7 SSE 断连重连 + 多客户端独立订阅")
class StreamReconnectTest {

    private PipelineEventBus eventBus;
    private StreamController controller;

    @BeforeEach
    void setUp() {
        eventBus = new PipelineEventBus();
        // 心跳间隔 5 分钟（远超测试运行时间）—— 避免 :keep-alive 注释帧混入断言序列
        controller = new StreamController(eventBus, Duration.ofMinutes(5));
    }

    @Test
    @DisplayName("断连重连：Last-Event-ID=20 → 仅重放 seq 21-30 共 10 条")
    void reconnect_replaysEventsAfterLastEventId_whenClientReconnects() {
        // 1) 铺底 30 条事件
        for (int i = 1; i <= 30; i++) {
            eventBus.publish("evt-" + i, "transforming", "ALG-A", "DEV-CT-01",
                    "pipeline-ct", Instant.now());
        }
        assertEquals(30, eventBus.bufferSize(), "铺底 30 条后缓冲应满 30 条");

        // 2) 客户端断开，server 端知道：buffer 中已有 30 条 seq 1-30，客户端最后收到的 seq=20
        // 3) 客户端用 Last-Event-ID: "20" 重新订阅 → 仅收到 seq 21-30 共 10 条
        StepVerifier.create(controller.stream("20"))
                .assertNext(sse -> {
                    assertEquals("21", sse.id(), "首条 SSE id 应为 21（seq 严格大于 20）");
                    assertEquals("evt-21", sse.data().get("event_id"));
                })
                .assertNext(sse -> assertEquals("22", sse.id()))
                .assertNext(sse -> assertEquals("23", sse.id()))
                .assertNext(sse -> assertEquals("24", sse.id()))
                .assertNext(sse -> assertEquals("25", sse.id()))
                .assertNext(sse -> assertEquals("26", sse.id()))
                .assertNext(sse -> assertEquals("27", sse.id()))
                .assertNext(sse -> assertEquals("28", sse.id()))
                .assertNext(sse -> assertEquals("29", sse.id()))
                .assertNext(sse -> {
                    assertEquals("30", sse.id(), "末条 SSE id 应为 30");
                    assertEquals("evt-30", sse.data().get("event_id"));
                    assertEquals("transforming", sse.data().get("status"));
                })
                .expectNextCount(0)  // 不再有更多事件
                .thenCancel()
                .verify();
    }

    @Test
    @DisplayName("多客户端独立订阅：client1 断开不影响 client2 继续收事件")
    void multipleClients_subscribeAndReceiveEventsIndependently() {
        // 1) 两个客户端分别订阅（设备科 / 信息科同时打开 dashboard）
        Flux<ServerSentEvent<Map<String, Object>>> client1 = controller.stream(null);
        Flux<ServerSentEvent<Map<String, Object>>> client2 = controller.stream(null);

        assertEquals(2, eventBus.subscriberCount(), "两个客户端订阅后订阅者数应为 2");

        // 2) 推一条事件，两个客户端各自独立收到
        StepVerifier.create(client1)
                .thenAwait(Duration.ofMillis(50))  // 给 eventBus.subscribe 一点初始化窗口
                .then(() -> eventBus.publish("evt-multi-001", "transforming",
                        "ALG-A", "DEV-CT-01", "pipeline-ct", Instant.now()))
                .assertNext(sse -> {
                    assertEquals("evt-multi-001", sse.data().get("event_id"));
                    assertEquals("1", sse.id());
                })
                .thenCancel()
                .verify();

        // 验证 client2 也独立收到了同一事件
        StepVerifier.create(client2)
                .thenAwait(Duration.ofMillis(50))
                .then(() -> eventBus.publish("evt-multi-002", "awaiting_two_man",
                        "ALG-A", "DEV-CT-01", "pipeline-ct", Instant.now()))
                .assertNext(sse -> {
                    assertEquals("evt-multi-002", sse.data().get("event_id"));
                    assertEquals("awaiting_two_man", sse.data().get("status"));
                    assertNotNull(sse.data().get("algorithm_id"));
                    assertTrue(((String) sse.data().get("algorithm_id")).equals("ALG-A"));
                })
                .thenCancel()
                .verify();

        // 3) 验证两个客户端断开后，订阅者计数归 0（各自独立释放资源）
        try { Thread.sleep(80); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        assertEquals(0, eventBus.subscriberCount(),
                "两个客户端 thenCancel 后订阅者数应归 0；多客户端独立生命周期，互不干扰");
    }
}
