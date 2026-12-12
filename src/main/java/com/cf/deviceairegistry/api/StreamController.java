package com.cf.deviceairegistry.api;

import com.cf.deviceairegistry.api.PipelineEventBus.PipelineEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 实时事件流 SSE 端点 —— {@code GET /api/events/stream}，{@code text/event-stream}。
 *
 * <h3>职责</h3>
 * <ul>
 *   <li>接收浏览器 / 监控脚本的 EventSource 订阅</li>
 *   <li>首次订阅时按 {@code Last-Event-ID} 重放环形缓冲（≤ 50 条历史事件）</li>
 *   <li>订阅 {@link PipelineEventBus}，将后续 publish 的事件以
 *       {@link ServerSentEvent} 推送给客户端</li>
 *   <li><strong>30s 心跳 keep-alive</strong>：定时发 {@code :keep-alive} 注释帧，
 *       防止反向代理（nginx 等）超时切断长连接</li>
 *   <li>客户端断连（onCancel / onDispose）时退订 bus、停止心跳、回收线程</li>
 *   <li>多客户端独立订阅：每个连接注册独立的 consumer 与独立心跳调度器，互不干扰</li>
 * </ul>
 *
 * <h3>WebFlux 形态</h3>
 * <p>本项目无 servlet 类路径（pom 仅含 {@code spring-boot-starter-webflux}），故
 * <strong>不</strong>使用 Spring MVC 的 {@code SseEmitter}；用
 * {@link Flux#create(FluxSink)} 桥接到 {@link ServerSentEvent} 列表，Spring 自动
 * 序列化为 {@code text/event-stream}。</p>
 *
 * <h3>SSE 帧格式</h3>
 * <pre>
 * id: 42
 * event: pipeline-state
 * data: {"event_id":"evt-1","status":"awaiting_two_man","algorithm_id":"ALG-X1","device_master_key":"DEV-CT-01","worker":"pipeline-ct","occurred_at":"2026-10-15T15:30:00Z"}
 *
 * :keep-alive
 * </pre>
 *
 * <h3>断连重连语义</h3>
 * <p>浏览器 EventSource 在断连时带 {@code Last-Event-ID} 头重连，{@code Last-Event-ID}
 * 的值是最后收到的 {@code id: <seq>}。本端点解析后调 {@link PipelineEventBus#replay}
 * 仅重放 seq &gt; lastEventId 的事件，避免重复推送；找不到（缓冲已轮转）时重放全部以
 * 防静默丢事件。</p>
 *
 * <h3>心跳与并发</h3>
 * <p>每个连接分配一个单线程 {@link ScheduledExecutorService}（daemon 线程），按
 * {@link #heartbeatInterval} 周期发 {@code :keep-alive} 注释帧。onCancel 触发时
 * cancel 心跳任务 + shutdownNow 线程池，避免连接关闭后线程泄漏。{@link FluxSink}
 * 默认 {@code BUFFER} 溢出策略，跨线程 emit 安全（心跳线程与 reactor 线程并发
 * 调用 {@code sink.next}）。</p>
 */
@RestController
public class StreamController {

    private static final Logger log = LoggerFactory.getLogger(StreamController.class);

    /** 默认心跳间隔 —— 30s。Spring 注册时通过单参构造器使用此值；测试可注入更短 Duration。 */
    public static final Duration DEFAULT_HEARTBEAT = Duration.ofSeconds(30);

    private final PipelineEventBus eventBus;
    private final Duration heartbeatInterval;

    public StreamController(PipelineEventBus eventBus) {
        this(eventBus, DEFAULT_HEARTBEAT);
    }

    /**
     * 测试 / 定制用构造器：允许覆盖心跳间隔。
     *
     * @param heartbeatInterval 心跳间隔；null 兜底为 {@link #DEFAULT_HEARTBEAT}
     */
    public StreamController(PipelineEventBus eventBus, Duration heartbeatInterval) {
        this.eventBus = eventBus;
        this.heartbeatInterval = heartbeatInterval == null
                || heartbeatInterval.isNegative()
                || heartbeatInterval.isZero()
                ? DEFAULT_HEARTBEAT
                : heartbeatInterval;
    }

    /**
     * 订阅 pipeline 实时事件流。
     *
     * @param lastEventId 浏览器在断连重连时随 {@code Last-Event-ID} 头回传的最后一个事件 id
     *                    （即 {@link PipelineEvent#sseId()} 序列号）；为空表示首次订阅，重放全部
     */
    @GetMapping(path = "/api/events/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String, Object>>> stream(
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        return Flux.create(sink -> {
            // 多客户端独立订阅：每个连接注册独立的 consumer（与心跳 scheduler 一一对应）
            Consumer<PipelineEvent> consumer = event -> {
                if (sink.isCancelled()) {
                    return;
                }
                try {
                    sink.next(toServerSentEvent(event));
                } catch (Exception emitEx) {
                    log.warn("StreamController 推事件抛异常（不阻断连接）: {}", emitEx.getMessage());
                }
            };
            eventBus.subscribe(consumer);
            try {
                int replayed = eventBus.replay(consumer, lastEventId);
                log.info("StreamController 客户端订阅：replayed={} lastEventId={} totalSubscribers={}",
                        replayed, lastEventId, eventBus.subscriberCount());
            } catch (Exception replayEx) {
                log.warn("StreamController replay 失败（不影响新事件订阅）: {}", replayEx.getMessage());
            }

            // 心跳 keep-alive：单线程 daemon scheduler，按 heartbeatInterval 周期发 :keep-alive 注释帧
            AtomicBoolean schedulerShutdown = new AtomicBoolean(false);
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread t = new Thread(runnable, "stream-heartbeat");
                t.setDaemon(true);  // 守护线程，不阻塞 JVM 退出
                return t;
            });
            ScheduledFuture<?> heartbeatTask = scheduler.scheduleAtFixedRate(() -> {
                if (sink.isCancelled()) {
                    // 连接已断开，调度器自我回收（兜底：onCancel 可能因 reactor 调度延迟未触发）
                    if (schedulerShutdown.compareAndSet(false, true)) {
                        scheduler.shutdownNow();
                    }
                    return;
                }
                try {
                    sink.next(ServerSentEvent.<Map<String, Object>>builder()
                            .comment("keep-alive")
                            .build());
                } catch (Exception heartbeatEx) {
                    log.warn("StreamController 心跳发送失败（不阻断连接）: {}", heartbeatEx.getMessage());
                }
            }, heartbeatInterval.toMillis(), heartbeatInterval.toMillis(), TimeUnit.MILLISECONDS);

            // onCancel：客户端主动断开（SSE connection closed）—— 取消心跳 + 退订 bus
            sink.onCancel(() -> {
                if (schedulerShutdown.compareAndSet(false, true)) {
                    heartbeatTask.cancel(false);
                    scheduler.shutdownNow();
                }
                eventBus.unsubscribe(consumer);
                log.info("StreamController 客户端断连 onCancel：已退订，剩余订阅者数={}",
                        eventBus.subscriberCount());
            });
            // onDispose：Flux 被终结（onCancel 失败时的兜底）—— 同样回收资源
            sink.onDispose(() -> {
                if (schedulerShutdown.compareAndSet(false, true)) {
                    heartbeatTask.cancel(false);
                    scheduler.shutdownNow();
                }
                eventBus.unsubscribe(consumer);
            });
        });
    }

    /**
     * 把 {@link PipelineEvent} 序列化为 SSE 帧。
     * SSE id 字段 = seq 字符串；客户端断连时回传到 Last-Event-ID 头。
     * SSE event 字段 = event.type()（默认 pipeline-state；M10 lineage 报告完成时为 trace_done）。
     */
    private static ServerSentEvent<Map<String, Object>> toServerSentEvent(PipelineEvent event) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("seq", event.seq());
        data.put("event_id", event.eventId());
        data.put("status", event.status());
        data.put("algorithm_id", event.algorithmId());
        data.put("device_master_key", event.deviceMasterKey());
        data.put("worker", event.worker());
        data.put("type", event.sseEvent());
        data.put("occurred_at", event.occurredAt() == null
                ? Instant.now().toString()
                : event.occurredAt().toString());
        return ServerSentEvent.<Map<String, Object>>builder()
                .id(event.sseId())
                .event(event.sseEvent())
                .data(data)
                .build();
    }
}
