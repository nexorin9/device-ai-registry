package com.cf.deviceairegistry.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * StreamController 单测 —— 5 个核心用例（plain StepVerifier + Flux.create 模式，匹配
 * {@code ConfirmControllerTest} 的测试约定 —— 不用 {@code @WebMvcTest}，直接
 * {@code new StreamController(eventBus)} 调业务方法）。
 *
 * <ol>
 *   <li>首次订阅（无 Last-Event-ID）→ 重放全部缓冲事件</li>
 *   <li>首次订阅（Last-Event-ID: "1"）→ 仅重放 seq &gt; 1 的事件</li>
 *   <li>订阅期间实时收到 eventBus.publish 推送的新事件</li>
 *   <li>客户端断连（thenCancel）→ eventBus.subscriberCount 减 1（onCancel 退订）</li>
 *   <li>不可解析的 Last-Event-ID（如 "garbage"）→ 重放全部缓冲（防静默丢事件）</li>
 * </ol>
 */
class StreamControllerTest {

    private PipelineEventBus eventBus;
    private StreamController controller;

    @BeforeEach
    void setUp() {
        eventBus = new PipelineEventBus();
        controller = new StreamController(eventBus);
    }

    @Test
    void stream_replaysAllBufferedEventsWhenNoLastEventId() {
        eventBus.publish("evt-1", "transforming", "ALG-A", "DEV-CT-01", "pipeline-ct", Instant.now());
        eventBus.publish("evt-2", "transforming", "ALG-A", "DEV-CT-01", "pipeline-ct", Instant.now());
        eventBus.publish("evt-3", "awaiting_two_man", "ALG-A", "DEV-CT-01", "pipeline-ct", Instant.now());

        StepVerifier.create(controller.stream(null))
                .assertNext(sse -> assertEquals("evt-1", sse.data().get("event_id")))
                .assertNext(sse -> assertEquals("evt-2", sse.data().get("event_id")))
                .assertNext(sse -> {
                    assertEquals("evt-3", sse.data().get("event_id"));
                    assertEquals("awaiting_two_man", sse.data().get("status"));
                    assertEquals("pipeline-state", sse.event());
                    assertEquals("3", sse.id());
                })
                .thenCancel()
                .verify();
    }

    @Test
    void stream_replaysOnlyEventsAfterLastEventId() {
        eventBus.publish("evt-1", "transforming", "ALG-A", "DEV-CT-01", "pipeline-ct", Instant.now());
        eventBus.publish("evt-2", "transforming", "ALG-A", "DEV-CT-01", "pipeline-ct", Instant.now());
        eventBus.publish("evt-3", "awaiting_two_man", "ALG-A", "DEV-CT-01", "pipeline-ct", Instant.now());

        // Last-Event-ID: "1" → 仅重放 seq > 1 的事件（seq 2 + seq 3）
        StepVerifier.create(controller.stream("1"))
                .assertNext(sse -> assertEquals("evt-2", sse.data().get("event_id")))
                .assertNext(sse -> assertEquals("evt-3", sse.data().get("event_id")))
                .thenCancel()
                .verify();
    }

    @Test
    void stream_receivesLiveEventPublishedAfterSubscription() {
        Flux<ServerSentEvent<Map<String, Object>>> stream = controller.stream(null);

        StepVerifier.create(stream)
                // 先消费掉初始 replay（空缓冲 → 0 条）
                .thenAwait(Duration.ofMillis(50))
                .then(() -> eventBus.publish("evt-live-001", "transforming", "ALG-Z",
                        "DEV-MR-09", "pipeline-mr", Instant.now()))
                .assertNext(sse -> {
                    assertEquals("evt-live-001", sse.data().get("event_id"));
                    assertEquals("transforming", sse.data().get("status"));
                    assertEquals("ALG-Z", sse.data().get("algorithm_id"));
                    assertEquals("DEV-MR-09", sse.data().get("device_master_key"));
                    assertEquals("pipeline-mr", sse.data().get("worker"));
                    assertEquals("1", sse.id());
                })
                .thenCancel()
                .verify();
    }

    @Test
    void stream_clientCancelUnsubscribesFromBus() {
        assertEquals(0, eventBus.subscriberCount(), "订阅前订阅者应为 0");

        // 用 .thenCancel() 触发 sink.onCancel → eventBus.unsubscribe
        StepVerifier.create(controller.stream(null))
                .thenCancel()
                .verify();

        // 给 onCancel 一个微小执行窗口（onCancel 同步触发，但 reactor 调度可能有微小延迟）
        try { Thread.sleep(50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        assertEquals(0, eventBus.subscriberCount(), "客户端断连后订阅者应为 0");
    }

    @Test
    void stream_unparseableLastEventIdReplaysAllBufferedEvents() {
        eventBus.publish("evt-1", "transforming", "ALG-A", "DEV-CT-01", "pipeline-ct", Instant.now());
        eventBus.publish("evt-2", "transforming", "ALG-A", "DEV-CT-01", "pipeline-ct", Instant.now());

        // Last-Event-ID: "garbage" → 不可解析为 long → 重放全部缓冲（防静默丢）
        StepVerifier.create(controller.stream("garbage"))
                .assertNext(sse -> assertEquals("evt-1", sse.data().get("event_id")))
                .assertNext(sse -> assertEquals("evt-2", sse.data().get("event_id")))
                .thenCancel()
                .verify();
    }
}
