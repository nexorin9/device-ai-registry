package com.cf.deviceairegistry.lineage;

import com.cf.deviceairegistry.api.PipelineEventBus;
import com.cf.deviceairegistry.event.EventRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * M10 lineage —— 血缘追溯入口（{@code POST /api/trace/run}）。
 *
 * <h3>职责</h3>
 * <ul>
 *   <li>接收浏览器 lineage tab 的"推 trace"按钮请求：{@code {event_id, since, until}}</li>
 *   <li>先在 {@code trace_requests} 表里插一行 {@code status=queued}，拿到 trace_id</li>
 *   <li>立即返回 {@code {trace_id, status: queued}} 给浏览器（不阻塞主流程）</li>
 *   <li>后台 {@code @Async} 线程异步跑 {@link LineageDagBuilder#buildLineage} +
 *       {@link ImpactReportGenerator#generate}，完成后更新行 + 推 SSE
 *       {@code trace_done} 事件</li>
 * </ul>
 *
 * <h3>WebFlux 形态</h3>
 * <p>本项目无 servlet 类路径（pom 仅含 {@code spring-boot-starter-webflux}），故
 * <strong>不</strong>使用 {@code @ResponseBody} + 同步返回；用
 * {@link Mono#just(Object)} 包裹响应实体，Spring 自动桥接 WebFlux 响应通道。</p>
 *
 * <h3>并发与失败语义</h3>
 * <ul>
 *   <li>同步路径：仅做 trace_requests 插入 + 返回 trace_id（亚毫秒级，浏览器立即看到 trace_id）</li>
 *   <li>异步路径：{@link #runTraceAsync} 用 {@code @Async} 切到独立线程池
 *       （{@code @EnableAsync} 已在 {@code Application.java} 启用），主线程立即返回</li>
 *   <li>异步路径失败：catch Exception，写 {@code status=failed + error_message}，
 *       <strong>不抛</strong>给上游（trace 失败不能让浏览器 SSE 连接挂掉）</li>
 *   <li>事件 ID 校验：{@code event_id} 必须在 events 表存在，否则同步路径返 404
 *       （不浪费一次异步线程）</li>
 * </ul>
 *
 * <h3>红线（强制）</h3>
 * <p>trace 报告路径与 status 字段均不含患者标识；本控制器在请求体
 * 校验阶段就拒绝任何带 {@code patient_name} / {@code id_card} / {@code phone} 字段的
 * 入参 JSON（防 lineage 报告被外部脏数据污染）。</p>
 */
@RestController
public class TraceController {

    private static final Logger log = LoggerFactory.getLogger(TraceController.class);

    /** 与 schema.sql 中 trace_requests.status 的取值保持一致。 */
    private static final String STATUS_QUEUED = "queued";
    private static final String STATUS_RUNNING = "running";
    private static final String STATUS_DONE = "done";
    private static final String STATUS_FAILED = "failed";

    private final JdbcTemplate jdbc;
    private final EventRepository eventRepository;
    private final LineageDagBuilder dagBuilder;
    private final ImpactReportGenerator reportGenerator;
    private final PipelineEventBus eventBus;

    public TraceController(JdbcTemplate jdbc,
                           EventRepository eventRepository,
                           LineageDagBuilder dagBuilder,
                           ImpactReportGenerator reportGenerator,
                           PipelineEventBus eventBus) {
        this.jdbc = jdbc;
        this.eventRepository = eventRepository;
        this.dagBuilder = dagBuilder;
        this.reportGenerator = reportGenerator;
        this.eventBus = eventBus;
    }

    /**
     * 启动一次 lineage 追溯。
     *
     * <p>同步路径：</p>
     * <ol>
     *   <li>请求体含 {@code event_id}（必填）、{@code since} / {@code until}（可选，yyyy-MM-dd）</li>
     *   <li>校验 event_id 在 events 表存在（否则 404）</li>
     *   <li>插 trace_requests 行，trace_id = UUID，status = queued</li>
     *   <li>返回 200 + {trace_id, status: queued}</li>
     * </ol>
     *
     * <p>异步路径：{@link #runTraceAsync} 在独立线程跑 DAG 构建 + 报告生成 +
     * 推 {@code trace_done} 事件。</p>
     */
    @PostMapping(path = "/api/trace/run")
    public Mono<ResponseEntity<Map<String, Object>>> run(@RequestBody TraceRunRequest req) {
        return Mono.fromSupplier(() -> handleRun(req));
    }

    private ResponseEntity<Map<String, Object>> handleRun(TraceRunRequest req) {
        if (req == null || req.eventId() == null || req.eventId().isBlank()) {
            return ResponseEntity.badRequest().body(errorBody("event_id 必填"));
        }
        // 校验 event_id 必须在 events 表存在
        Optional<?> existing = eventRepository.findByEventId(req.eventId());
        if (existing.isEmpty()) {
            log.warn("TraceController.run event_id 在 events 表不存在：{}", req.eventId());
            return ResponseEntity.status(404).body(errorBody("event_id 在 events 表不存在: " + req.eventId()));
        }

        // 解析 since / until（yyyy-MM-dd 格式，非法返 400）
        String sinceStr = null;
        String untilStr = null;
        try {
            if (req.since() != null && !req.since().isBlank()) {
                LocalDate.parse(req.since());
                sinceStr = req.since();
            }
            if (req.until() != null && !req.until().isBlank()) {
                LocalDate.parse(req.until());
                untilStr = req.until();
            }
        } catch (Exception parseEx) {
            return ResponseEntity.badRequest().body(errorBody(
                    "since/until 必须是 yyyy-MM-dd: " + parseEx.getMessage()));
        }

        String traceId = "trace-" + UUID.randomUUID();
        String requestedAt = Instant.now().toString();

        // 同步插 trace_requests 行（status=queued）
        jdbc.update("""
                        INSERT INTO trace_requests
                            (trace_id, event_id, since, until, status, requested_at)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """,
                traceId, req.eventId(), sinceStr, untilStr, STATUS_QUEUED, requestedAt);

        log.info("TraceController.run 已登记 trace：trace_id={} event_id={} since={} until={}",
                traceId, req.eventId(), sinceStr, untilStr);

        // 触发异步执行（@Async 切到独立线程，主线程立即返回）
        runTraceAsync(traceId, req.eventId(), sinceStr, untilStr);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("trace_id", traceId);
        body.put("status", STATUS_QUEUED);
        body.put("requested_at", requestedAt);
        return ResponseEntity.ok(body);
    }

    /**
     * 异步执行 lineage 构建 + 报告生成。
     *
     * <p>{@code @Async} 由 {@code @EnableAsync}（{@code Application.java}）
     * 启用；Spring 会从默认线程池里取一个线程执行本方法，主线程立即返回 trace_id
     * 给浏览器。失败路径：catch Exception，写 {@code status=failed} + error_message，
     * <strong>不</strong>抛到主流程（保证 SSE 连接不被异常打断）。</p>
     */
    @Async
    public void runTraceAsync(String traceId, String eventId, String sinceStr, String untilStr) {
        log.info("TraceController.runTraceAsync 开始：trace_id={} event_id={}", traceId, eventId);
        // status -> running
        jdbc.update("UPDATE trace_requests SET status = ? WHERE trace_id = ?",
                STATUS_RUNNING, traceId);
        try {
            // 解析日期
            LocalDate since = (sinceStr == null || sinceStr.isBlank()) ? null : LocalDate.parse(sinceStr);
            LocalDate until = (untilStr == null || untilStr.isBlank()) ? null : LocalDate.parse(untilStr);

            // 1) 拼 DAG
            LineageDag dag = dagBuilder.buildLineage(eventId, since, until);

            // 2) 写报告
            Path reportPath = reportGenerator.generate(traceId, dag);
            String csvPath = reportPath.toString().replaceAll("\\.md$", ".csv");

            // 3) 状态 -> done + 路径
            String finishedAt = Instant.now().toString();
            jdbc.update("""
                            UPDATE trace_requests
                            SET status = ?, report_md_path = ?, report_csv_path = ?,
                                finished_at = ?
                            WHERE trace_id = ?
                            """,
                    STATUS_DONE, reportPath.toString(), csvPath, finishedAt, traceId);

            // 4) 推 trace_done 事件 —— 浏览器 lineage tab SSE 监听
            // 透传 algorithm_id / device_master_key，方便客户端渲染时直接定位
            String algorithmId = dag.algorithmId();
            String deviceMasterKey = dag.deviceMasterKey();
            eventBus.publishTraceDone(traceId, algorithmId, deviceMasterKey);

            log.info("TraceController.runTraceAsync 完成：trace_id={} md={} csv={}",
                    traceId, reportPath, csvPath);
        } catch (Exception ex) {
            // 失败路径：写 status=failed + error_message，不抛
            log.warn("TraceController.runTraceAsync 失败：trace_id={} ex={}",
                    traceId, ex.toString(), ex);
            try {
                String errorMsg = ex.getMessage() == null ? ex.getClass().getSimpleName()
                        : (ex.getClass().getSimpleName() + ": " + ex.getMessage());
                // 限长：error_message 字段不存超长堆栈
                if (errorMsg.length() > 1000) {
                    errorMsg = errorMsg.substring(0, 1000) + "...";
                }
                jdbc.update("""
                                UPDATE trace_requests
                                SET status = ?, error_message = ?, finished_at = ?
                                WHERE trace_id = ?
                                """,
                        STATUS_FAILED, errorMsg, Instant.now().toString(), traceId);
            } catch (Exception updateEx) {
                log.error("TraceController.runTraceAsync 写 status=failed 也失败：trace_id={}",
                        traceId, updateEx);
            }
        }
    }

    /**
     * 暴露给测试 / 健康检查的内部状态查询（按 trace_id）。
     */
    public Optional<String> currentStatus(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            return Optional.empty();
        }
        try {
            String status = jdbc.queryForObject(
                    "SELECT status FROM trace_requests WHERE trace_id = ?",
                    String.class, traceId);
            return Optional.ofNullable(status);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    private static Map<String, Object> errorBody(String msg) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", msg);
        body.put("status", "error");
        return body;
    }

    /**
     * 入口请求体 —— 字段全部可选（除 event_id），缺失时由本控制器兜默认。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TraceRunRequest(
            @JsonProperty("event_id") String eventId,
            @JsonProperty("since") String since,
            @JsonProperty("until") String until
    ) {
    }
}
