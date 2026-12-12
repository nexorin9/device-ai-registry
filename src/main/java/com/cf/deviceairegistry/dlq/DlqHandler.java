package com.cf.deviceairegistry.dlq;

import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.event.EventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 死信队列写入器 —— 把不可恢复 / 状态异常的事件落到 logs/failed_events.log 一行 JSON，
 * 供事后人工排查 / 告警。
 *
 * <p>与 {@link com.cf.deviceairegistry.event.RedLineValidator#appendDlqLine} 共用同一条
 * DLQ 日志路径（app.dlq.path），但 worker 字段不同：
 * <ul>
 *   <li>red_line_validator —— RedLineValidator 拦截的脏数据</li>
 *   <li>two_man_confirm —— 双门禁失败（状态非法 / 角色非法 / 异常路径）</li>
 *   <li>action_reject —— Action 节点返回 REJECT 状态（保留扩展位）</li>
 * </ul>
 * </p>
 *
 * <p>写盘失败**不**抛异常（DLQ 自身不能成为主路径阻塞点）；只 log error。</p>
 */
@Component
public class DlqHandler {

    private static final Logger log = LoggerFactory.getLogger(DlqHandler.class);

    /** worker 标识 —— 双门禁失败 */
    public static final String WORKER_TWO_MAN_CONFIRM = "two_man_confirm";
    /** worker 标识 —— Action REJECT */
    public static final String WORKER_ACTION_REJECT = "action_reject";

    private final Path dlqPath;
    private final ObjectMapper mapper = new ObjectMapper();

    public DlqHandler(@Value("${app.dlq.path:logs/failed_events.log}") String dlqPathStr) {
        this.dlqPath = Paths.get(dlqPathStr).toAbsolutePath();
    }

    /**
     * 写一行 DLQ —— 给定 Event + worker + 原因码 + 自由字段。
     */
    public void appendToDlq(Event event, String worker, String reasonCode, String reasonMessage) {
        appendToDlq(event, worker, reasonCode, reasonMessage, null);
    }

    /**
     * 写一行 DLQ —— 给定 EventRow（仅用于在事务回滚后补写）。
     */
    public void appendToDlq(EventRepository.EventRow row, String worker, String reasonCode, String reasonMessage) {
        Map<String, Object> extra = new LinkedHashMap<>();
        if (row != null) {
            extra.put("status", row.status());
            extra.put("suspicious_score", row.suspiciousScore());
            if (row.dlqReason() != null) {
                extra.put("dlq_reason", row.dlqReason());
            }
        }
        appendToDlqCore(worker, reasonCode, reasonMessage,
                row == null ? null : row.eventId(),
                row == null ? null : row.algorithmId(),
                row == null ? null : row.deviceMasterKey(),
                extra);
    }

    /**
     * 写一行 DLQ —— 给定 Event + 自由 extra 字段。
     */
    public void appendToDlq(Event event, String worker, String reasonCode, String reasonMessage,
                            Map<String, Object> extra) {
        appendToDlqCore(worker, reasonCode, reasonMessage,
                event == null ? null : event.eventId(),
                event == null ? null : event.algorithmId(),
                event == null ? null : event.deviceMasterKey(),
                extra);
    }

    private void appendToDlqCore(String worker, String reasonCode, String reasonMessage,
                                 String eventId, String algorithmId, String deviceMasterKey,
                                 Map<String, Object> extra) {
        try {
            Path parent = dlqPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            ObjectNode node = mapper.createObjectNode();
            node.put("timestamp", Instant.now().toString());
            node.put("worker", worker == null ? "<unknown>" : worker);
            node.put("dlq_reason", reasonCode == null ? "UNKNOWN" : reasonCode);
            if (reasonMessage != null) {
                node.put("reason_message", reasonMessage);
            }
            if (eventId != null) {
                node.put("event_id", eventId);
            }
            if (algorithmId != null) {
                node.put("algorithm_id", algorithmId);
            }
            if (deviceMasterKey != null) {
                node.put("device_master_key", deviceMasterKey);
            }
            if (extra != null) {
                extra.forEach((k, v) -> node.putPOJO(k, v));
            }
            String line = mapper.writeValueAsString(node) + "\n";

            try (BufferedWriter w = Files.newBufferedWriter(dlqPath, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                w.write(line);
            }
        } catch (IOException e) {
            log.error("DlqHandler: 写 DLQ 失败 path={} event_id={} reason={}", dlqPath, eventId, e.getMessage());
        }
    }

    /**
     * 当前 DLQ 路径（诊断用）。
     */
    public Path getDlqPath() {
        return dlqPath;
    }
}
