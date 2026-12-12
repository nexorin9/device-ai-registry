package com.cf.deviceairegistry.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 进程内 pipeline 事件发布订阅总线 —— 为 M7 SSE 实时推送（{@link StreamController}）提供事件源。
 *
 * <h3>职责</h3>
 * <ul>
 *   <li>状态迁移时由 {@code PipelineThread} 在 queued → transforming / transforming → action_triggering /
 *       action_triggering → awaiting_two_man / dlq 4 个时点调 {@link #publish(PipelineEvent)}</li>
 *   <li>保留最近 {@value #RING_BUFFER_CAPACITY} 条事件的环形缓冲，供客户端断连重连时按
 *       {@code Last-Event-ID} 重放（也用于首次订阅拉历史）</li>
 *   <li>每个 SSE 客户端 subscribe 时拿到 {@link Consumer} 引用；客户端断连 onCancel 时 unsubscribe</li>
 * </ul>
 *
 * <h3>并发安全</h3>
 * <ul>
 *   <li>订阅者列表 {@link CopyOnWriteArrayList} —— 写少读多，遍历期间允许增删</li>
 *   <li>环形缓冲 {@link Deque} + 显式 synchronized —— 容量 50 写入频次低，简单锁即可</li>
 *   <li>序列号 {@link AtomicLong} —— 跨线程单调递增，作为 SSE {@code id} 字段的值
 *       （与 Last-Event-ID 语义对齐）</li>
 * </ul>
 *
 * <h3>不变量</h3>
 * <ol>
 *   <li>同一事件的 seq 严格单调递增；订阅者侧按 {@code eventBus.subscribe} 调用顺序收到事件</li>
 *   <li>缓冲容量 ≤ 50；超出时从队首弹出最旧事件</li>
 *   <li>订阅者回调抛异常时只记日志，不影响其他订阅者与总线后续 publish</li>
 *   <li>replay 期间若 Last-Event-ID 找不到（缓冲已轮转），重放全部 50 条以避免静默丢事件</li>
 * </ol>
 */
@Component
public class PipelineEventBus {

    private static final Logger log = LoggerFactory.getLogger(PipelineEventBus.class);

    /** 环形缓冲容量：超过 50 条时从队首弹出最旧事件。 */
    public static final int RING_BUFFER_CAPACITY = 50;

    /** 默认 SSE 事件名：pipeline 主流程状态迁移。 */
    public static final String TYPE_PIPELINE_STATE = "pipeline-state";
    /** SSE 事件名：lineage trace_done —— M10 lineage 报告生成完成。 */
    public static final String TYPE_TRACE_DONE = "trace_done";

    /**
     * pipeline 事件记录。
     *
     * <p>{@code seq} 由 {@link #publish} 注入（不是调用方传入），保证全局单调递增；
     * SSE 客户端收到的 {@code id} 字段就是 seq 的字符串形式，用于断连重连的
     * {@code Last-Event-ID} 头匹配。</p>
     *
     * <p>{@code type} 是 SSE {@code event:} 字段的值；{@code null} 视为
     * {@value #TYPE_PIPELINE_STATE}（向后兼容老调用方）。新事件类型
     * （{@value #TYPE_TRACE_DONE}）由 {@link #publishTraceDone} 注入。</p>
     */
    public record PipelineEvent(
            long seq,
            String eventId,
            String status,
            String algorithmId,
            String deviceMasterKey,
            String worker,
            Instant occurredAt,
            String type
    ) {
        /** 构造器重载：type 默认 {@code pipeline-state}（向后兼容旧调用方）。 */
        public PipelineEvent(long seq,
                             String eventId,
                             String status,
                             String algorithmId,
                             String deviceMasterKey,
                             String worker,
                             Instant occurredAt) {
            this(seq, eventId, status, algorithmId, deviceMasterKey, worker,
                    occurredAt, TYPE_PIPELINE_STATE);
        }

        public String sseId() {
            return String.valueOf(seq);
        }

        /** SSE event 字段的值（null 兜底为 pipeline-state）。 */
        public String sseEvent() {
            return type == null || type.isBlank() ? TYPE_PIPELINE_STATE : type;
        }
    }

    private final CopyOnWriteArrayList<Consumer<PipelineEvent>> subscribers = new CopyOnWriteArrayList<>();
    private final Deque<PipelineEvent> ringBuffer = new ArrayDeque<>(RING_BUFFER_CAPACITY);
    private final Object bufferLock = new Object();
    private final AtomicLong sequence = new AtomicLong(0L);

    /**
     * 发布一条事件：先写环形缓冲（截断到 50），再通知所有订阅者。
     * 订阅者回调抛异常仅记日志，不影响其他订阅者。
     */
    public PipelineEvent publish(String eventId,
                                String status,
                                String algorithmId,
                                String deviceMasterKey,
                                String worker,
                                Instant occurredAt) {
        long seq = sequence.incrementAndGet();
        PipelineEvent event = new PipelineEvent(
                seq, eventId, status, algorithmId, deviceMasterKey, worker,
                occurredAt == null ? Instant.now() : occurredAt);
        synchronized (bufferLock) {
            while (ringBuffer.size() >= RING_BUFFER_CAPACITY) {
                ringBuffer.pollFirst();
            }
            ringBuffer.addLast(event);
        }
        int delivered = 0;
        for (Consumer<PipelineEvent> sub : subscribers) {
            try {
                sub.accept(event);
                delivered++;
            } catch (Exception e) {
                log.warn("PipelineEventBus 订阅者回调抛异常（不影响其他订阅者）: {}", e.getMessage());
            }
        }
        log.debug("PipelineEventBus.publish seq={} eventId={} status={} deliveredTo={}",
                seq, eventId, status, delivered);
        return event;
    }

    /**
     * 发布 trace_done 事件（M10 lineage 报告生成完成）。
     *
     * <p>与 {@link #publish} 的差异：</p>
     * <ul>
     *   <li>SSE {@code event:} 字段为 {@value #TYPE_TRACE_DONE}，浏览器
     *       {@code app.js} 的 lineage tab 通过 {@code addEventListener('trace_done', ...)}
     *       收到通知并刷新 SVG</li>
     *   <li>status 字段固定为 {@code trace_done}，便于审计检索</li>
     *   <li>{@code algorithmId} / {@code deviceMasterKey} 由调用方从源头事件透传，
     *       不做查表（lineage 报告里已经有完整图，不重复送数据）</li>
     * </ul>
     *
     * @param traceId       本次追溯的 trace_id
     * @param algorithmId   关联算法的 ID（来自 trace 的根事件）
     * @param deviceMasterKey 关联设备的 master key（来自 trace 的根事件）
     */
    public PipelineEvent publishTraceDone(String traceId,
                                          String algorithmId,
                                          String deviceMasterKey) {
        return publishWithType(traceId, "trace_done", algorithmId, deviceMasterKey,
                "trace-worker", Instant.now(), TYPE_TRACE_DONE);
    }

    /**
     * 通用带 type 的发布入口（{@link #publish} 固定 type= pipeline-state，
     * 其它事件类型走此方法）。
     */
    private PipelineEvent publishWithType(String eventId,
                                           String status,
                                           String algorithmId,
                                           String deviceMasterKey,
                                           String worker,
                                           Instant occurredAt,
                                           String type) {
        long seq = sequence.incrementAndGet();
        PipelineEvent event = new PipelineEvent(
                seq, eventId, status, algorithmId, deviceMasterKey, worker,
                occurredAt == null ? Instant.now() : occurredAt, type);
        synchronized (bufferLock) {
            while (ringBuffer.size() >= RING_BUFFER_CAPACITY) {
                ringBuffer.pollFirst();
            }
            ringBuffer.addLast(event);
        }
        int delivered = 0;
        for (Consumer<PipelineEvent> sub : subscribers) {
            try {
                sub.accept(event);
                delivered++;
            } catch (Exception e) {
                log.warn("PipelineEventBus 订阅者回调抛异常（不影响其他订阅者）: {}", e.getMessage());
            }
        }
        log.debug("PipelineEventBus.publishWithType seq={} eventId={} status={} type={} deliveredTo={}",
                seq, eventId, status, type, delivered);
        return event;
    }

    /** 便捷重载：传入已构造的 event 但不重置 seq（用于 publish 内部自递归或测试）。 */
    void publishRaw(PipelineEvent event) {
        if (event == null) {
            return;
        }
        synchronized (bufferLock) {
            while (ringBuffer.size() >= RING_BUFFER_CAPACITY) {
                ringBuffer.pollFirst();
            }
            ringBuffer.addLast(event);
        }
        for (Consumer<PipelineEvent> sub : subscribers) {
            try {
                sub.accept(event);
            } catch (Exception e) {
                log.warn("PipelineEventBus 订阅者回调抛异常（不影响其他订阅者）: {}", e.getMessage());
            }
        }
    }

    /**
     * 注册订阅者；幂等（同一引用重复注册不会被去重，需调用方自行避免）。
     * 订阅者回调可能在任意线程触发，调用方需自行保证线程安全。
     */
    public void subscribe(Consumer<PipelineEvent> consumer) {
        if (consumer == null) {
            return;
        }
        subscribers.add(consumer);
    }

    /**
     * 退订；若 consumer 不在列表中则 no-op。
     */
    public void unsubscribe(Consumer<PipelineEvent> consumer) {
        if (consumer == null) {
            return;
        }
        subscribers.remove(consumer);
    }

    /** 当前活跃订阅者数量（供测试 / 健康检查）。 */
    public int subscriberCount() {
        return subscribers.size();
    }

    /** 当前环形缓冲中的事件条数（≤ {@value #RING_BUFFER_CAPACITY}）。 */
    public int bufferSize() {
        synchronized (bufferLock) {
            return ringBuffer.size();
        }
    }

    /**
     * 读取环形缓冲中最近一条事件（{@code peekLast}），缓冲为空时返回 {@code null}。
     * 给单测 / 健康检查用，不在生产路径上被调用。
     */
    public PipelineEvent lastBuffered() {
        synchronized (bufferLock) {
            return ringBuffer.peekLast();
        }
    }

    /**
     * 重放环形缓冲中所有事件给 consumer。
     *
     * <p>语义：</p>
     * <ul>
     *   <li>若 {@code lastEventId} 为空 / 不可解析：重放全部缓冲</li>
     *   <li>若 {@code lastEventId} 可解析为 long：重放 seq &gt; lastEventId 的事件</li>
     *   <li>若 {@code lastEventId} 字符串但解析不到（说明缓冲已轮转或从未收到该事件）：
     *       重放全部缓冲以避免静默丢事件</li>
     * </ul>
     *
     * @return 本次重放的事件条数
     */
    public int replay(Consumer<PipelineEvent> consumer, String lastEventId) {
        if (consumer == null) {
            return 0;
        }
        List<PipelineEvent> snapshot;
        synchronized (bufferLock) {
            snapshot = new ArrayList<>(ringBuffer);
        }
        int startIdx = 0;
        if (lastEventId != null && !lastEventId.isBlank()) {
            // 先尝试作为 long（seq）解析
            Long lastSeq = parseLongOrNull(lastEventId.trim());
            if (lastSeq != null) {
                for (int i = 0; i < snapshot.size(); i++) {
                    if (snapshot.get(i).seq() > lastSeq) {
                        startIdx = i;
                        break;
                    }
                    startIdx = i + 1;  // 全部 ≤ lastSeq 时不重放
                }
            } else {
                // 解析不到 —— 缓冲可能已轮转，重放全部以避免静默丢
                log.warn("PipelineEventBus.replay: Last-Event-ID '{}' 不可解析为 seq，重放全部缓冲",
                        lastEventId);
                startIdx = 0;
            }
        }
        int replayed = 0;
        for (int i = startIdx; i < snapshot.size(); i++) {
            try {
                consumer.accept(snapshot.get(i));
                replayed++;
            } catch (Exception e) {
                log.warn("PipelineEventBus.replay 回调抛异常: {}", e.getMessage());
            }
        }
        return replayed;
    }

    private static Long parseLongOrNull(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
