package com.cf.deviceairegistry.event;

import com.cf.deviceairegistry.audit.AuditService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.http.codec.multipart.Part;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 事件入站控制器 —— multipart/form-data 单文件上传。
 *
 * <p>对接面：</p>
 * <ul>
 *   <li>协议：HTTP POST multipart/form-data</li>
 *   <li>请求：表单字段 {@code event} 携带厂商推送的事件 JSON 字符串</li>
 *   <li>响应：{@code {event_id, status}} 或 400 含 {@code {error, reason}}</li>
 *   <li>重复推送语义：返回已有 event_id（HTTP 200）+ status，**不**写新 events 行</li>
 *   <li>字段红线：含患者字段 → 400 + 写 logs/failed_events.log</li>
 * </ul>
 *
 * <p>事件入站后状态 = queued；后续由 {@code PipelineThread}（T4）从 events 表轮询转 transforming/...</p>
 */
@RestController
@RequestMapping("/api/events")
public class EventController {

    private static final Logger log = LoggerFactory.getLogger(EventController.class);

    private final EventRepository repository;
    private final RedLineValidator redLineValidator;
    private final AuditService auditService;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Validator beanValidator;

    /** 默认 worker 名（与 PipelineThread.threadName 风格对齐，便于 audit_log 追溯责任组件） */
    private static final String WORKER_EVENT_CONTROLLER = "EventController";

    public EventController(EventRepository repository,
                           RedLineValidator redLineValidator,
                           AuditService auditService,
                           Validator beanValidator) {
        this.repository = repository;
        this.redLineValidator = redLineValidator;
        this.auditService = auditService;
        this.beanValidator = beanValidator;
    }

    /**
     * multipart/form-data 单字段上传：event=@xxx.json
     *
     * <p>完整字段规格见 {@link Event} record；multipart body 限 16MB（application.yml）。</p>
     */
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String, Object>>> upload(@RequestPart("event") Mono<Part> eventPart) {
        return eventPart.flatMap(part -> {
            // FilePart 与 FormFieldPart 两种都支持，统一读字符串
            if (part instanceof FilePart fp) {
                return readFilePart(fp);
            }
            return part.content().map(buf -> {
                var data = buf.asByteBuffer();
                byte[] bytes = new byte[data.remaining()];
                data.get(bytes);
                return new String(bytes, StandardCharsets.UTF_8);
            }).collectList().map(list -> String.join("", list));
        }).flatMap(rawJson -> processRawJson(rawJson))
                .onErrorResume(e -> {
                    log.error("upload 兜底异常：{}", e.getMessage(), e);
                    Map<String, Object> body = new HashMap<>();
                    body.put("error", "internal_error");
                    body.put("reason", e.getMessage());
                    return Mono.just(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body));
                });
    }

    private Mono<String> readFilePart(FilePart fp) {
        return fp.content().map(buf -> {
            var data = buf.asByteBuffer();
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }).collectList().map(list -> String.join("", list));
    }

    /**
     * 核心处理：红线 → 解析 → 复合幂等键命中检查 → 入库。
     */
    private Mono<ResponseEntity<Map<String, Object>>> processRawJson(String rawJson) {
        // 1. 红线扫描（在解析前先扫一遍，避免 Bean Validation 给出错误误导）
        try {
            redLineValidator.validate(rawJson);
        } catch (RedLineViolationException red) {
            String synthetic = "synthetic-" + UUID.randomUUID();
            redLineValidator.appendDlqLine(rawJson, red.getViolatedFields(), synthetic);
            Map<String, Object> body = new HashMap<>();
            body.put("error", "red_line_violation");
            body.put("violated_fields", red.getViolatedFields());
            return Mono.just(ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body));
        }

        // 1b. 大体量 payload 警告：rawJson 超过 1MB 触发 INFO 日志（不截断字段入库）
        if (rawJson != null && rawJson.length() > 1_048_576) {
            log.warn("upload 大体量 payload 告警：raw_size_bytes={} bytes（multipart 限 16MB，Bean Validation 通过即按原样入库）",
                    rawJson.length());
        }

        // 2. JSON 解析 + 业务 record
        Event event;
        try {
            event = mapper.readValue(rawJson, Event.class);
        } catch (Exception parseErr) {
            Map<String, Object> body = new HashMap<>();
            body.put("error", "json_parse_failed");
            body.put("reason", parseErr.getMessage());
            return Mono.just(ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body));
        }

        // 2b. 字段长度警告（不截断，按原样入库）
        if (event.newVersionParams() != null && event.newVersionParams().length() > 65_536) {
            log.warn("upload new_version_params 字段长度超 64KB：bytes={}（按原样入库，不截断）",
                    event.newVersionParams().length());
        }
        if (event.prevVersionParams() != null && event.prevVersionParams().length() > 1_048_576) {
            log.warn("upload prev_version_params 字段长度超 1MB：bytes={}（按原样入库，不截断）",
                    event.prevVersionParams().length());
        }
        if (event.applicableScope() != null && event.applicableScope().size() > 500) {
            log.warn("upload applicable_scope 数组长度超 500：count={}（按原样入库，不截断）",
                    event.applicableScope().size());
        }
        if (event.firmwareHash() != null && event.firmwareHash().length() > 128) {
            log.warn("upload firmware_hash 字段长度超 128：len={}（按原样入库，不截断）",
                    event.firmwareHash().length());
        }

        // 3. Bean Validation（@NotBlank / @NotNull）
        Set<ConstraintViolation<Event>> violations = beanValidator.validate(event);
        if (!violations.isEmpty()) {
            String reasons = violations.stream()
                    .map(v -> v.getPropertyPath() + " " + v.getMessage())
                    .collect(Collectors.joining("; "));
            Map<String, Object> body = new HashMap<>();
            body.put("error", "bean_validation_failed");
            body.put("violations", reasons);
            return Mono.just(ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body));
        }

        // 4. 复合幂等键（event_id + algorithm_id + device_master_key + prev_hash）
        String prevHash = event.computePrevHash();
        String existingId = repository.findByIdempotencyKey(
                event.eventId(), event.algorithmId(), event.deviceMasterKey(), prevHash
        ).orElse(null);
        if (existingId != null) {
            // 重复推送：返回已有 event_id，**不**写新 events 行
            log.info("upload 命中复合幂等键：existing_event_id={} algorithm_id={} device={}",
                    existingId, event.algorithmId(), event.deviceMasterKey());
            Map<String, Object> body = new HashMap<>();
            body.put("event_id", existingId);
            body.put("status", "idempotent_replay");
            body.put("reason", "复合幂等键命中：未写入新行");
            return Mono.just(ResponseEntity.ok(body));
        }

        // 5. 入库 status=queued
        try {
            repository.insert(event, "queued");
        } catch (DuplicateKeyException dup) {
            // DB UNIQUE INDEX 兜底命中（与 findByIdempotencyKey 双重保险）
            Map<String, Object> body = new HashMap<>();
            body.put("event_id", event.eventId());
            body.put("status", "idempotent_replay_db_guard");
            return Mono.just(ResponseEntity.ok(body));
        }

        // 6. 写 audit_log step=uploaded —— M5 6 步结构化审计第 1 步（与 PipelineThread/TwoManConfirm 配套）
        try {
            auditService.recordUploaded(event, WORKER_EVENT_CONTROLLER);
        } catch (Exception auditEx) {
            // audit 写失败不阻断主流程（AuditService.recordAction 自身已 log error；这里再 log 一层防漏）
            log.warn("EventController.recordUploaded 失败（不阻断主流程）：event_id={} reason={}",
                    event.eventId(), auditEx.getMessage());
        }

        Map<String, Object> body = new HashMap<>();
        body.put("event_id", event.eventId());
        body.put("status", "queued");
        return Mono.just(ResponseEntity.ok(body));
    }
}