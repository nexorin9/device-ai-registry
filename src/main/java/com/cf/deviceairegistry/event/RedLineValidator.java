package com.cf.deviceairegistry.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.ArrayList;
import java.util.List;

/**
 * 字段红线校验器 —— 拦截一切含患者个人信息的入站事件。
 *
 * <p>本系统只管理"设备侧 AI 算法的元数据 / 行为变化"，**绝对不**承载任何患者身份信息。
 * 厂商推过来的算法更新包若是带患者字段（即使是测试数据），一律视为脏数据：
 * 拒收入库 + 写 logs/failed_events.log 一行 JSON，便于事后排查谁在什么时刻推了不该推的字段。</p>
 *
 * <p>扫描深度：仅看顶层字段名 + 直接子节点键名两层（避免 5MB prev_version_params 内的偏门位置
 * 拖垮入库性能；带病字段若埋在更深层，由人工抽样审计兜底）。</p>
 */
@Component
public class RedLineValidator {

    private static final Logger log = LoggerFactory.getLogger(RedLineValidator.class);

    /** 红线字段名清单（小写匹配，厂商写法不一时也能命中） */
    public static final List<String> RED_LINE_FIELDS = List.of(
            "patient_name",
            "id_card",
            "phone",
            "inpatient_no",
            "outpatient_no"
    );

    private final ObjectMapper mapper = new ObjectMapper();

    private final Path dlqPath;

    public RedLineValidator(@Value("${app.dlq.path:logs/failed_events.log}") String dlqPathStr) {
        this.dlqPath = Paths.get(dlqPathStr).toAbsolutePath();
    }

    /**
     * 对推过来的原始 JSON 字符串做红线扫描。
     *
     * @param rawJson 厂商推送的原始 JSON（含 Event 12 字段）
     * @throws RedLineViolationException 含至少一项红线字段时抛出
     */
    public void validate(String rawJson) throws RedLineViolationException {
        JsonNode root;
        try {
            root = mapper.readTree(rawJson);
        } catch (IOException e) {
            // JSON 解析失败按红线处理（不交给上游 EventController 兜底，避免 500 泄漏内部栈）
            log.warn("RedLineValidator: JSON 解析失败，按红线拒收：{}", e.getMessage());
            throw new RedLineViolationException(List.of("__unparseable_json__"));
        }

        List<String> hits = new ArrayList<>();
        scanNode(root, hits, 0);
        if (!hits.isEmpty()) {
            throw new RedLineViolationException(hits);
        }
    }

    /**
     * 递归扫描节点键名；上限深度 2 层，防止性能失控。
     */
    private void scanNode(JsonNode node, List<String> hits, int depth) {
        if (depth > 2 || node == null) {
            return;
        }
        if (node.isObject()) {
            node.fieldNames().forEachRemaining(fieldName -> {
                String lower = fieldName.toLowerCase();
                for (String red : RED_LINE_FIELDS) {
                    if (lower.contains(red)) {
                        hits.add(fieldName);
                        break;
                    }
                }
                // 递归一层子节点（这里限制深度，避免 prev_version_params JSON 内 5MB 字段全树扫描）
                JsonNode child = node.get(fieldName);
                if (child != null && child.isContainerNode()) {
                    scanNode(child, hits, depth + 1);
                }
            });
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                scanNode(child, hits, depth + 1);
            }
        }
    }

    /**
     * 写 DLQ 日志 —— 一行 JSON，含 worker / dlq_reason / event_id / 算法 / 设备 / 命中字段。
     * 由 {@link com.cf.deviceairegistry.event.EventController} 在 RedLineViolationException 时调用。
     */
    public void appendDlqLine(String rawJson, List<String> violatedFields, String eventIdOrSynthetic) {
        try {
            Path parent = dlqPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            StringBuilder sb = new StringBuilder(256);
            sb.append('{');
            sb.append("\"timestamp\":\"").append(Instant.now().toString()).append("\",");
            sb.append("\"worker\":\"red_line_validator\",");
            sb.append("\"dlq_reason\":\"RED_LINE_VIOLATION\",");
            sb.append("\"event_id\":\"").append(escape(eventIdOrSynthetic)).append("\",");
            sb.append("\"violated_fields\":[");
            for (int i = 0; i < violatedFields.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(escape(violatedFields.get(i))).append('"');
            }
            sb.append("],");
            sb.append("\"raw_json_snippet\":\"").append(escape(truncate(rawJson, 256))).append("\"");
            sb.append("}\n");

            try (BufferedWriter w = Files.newBufferedWriter(dlqPath, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                w.write(sb.toString());
            }
        } catch (IOException e) {
            log.error("RedLineValidator: DLQ 写入失败 path={} reason={}", dlqPath, e.getMessage());
        }
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        if (s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "...[truncated]";
    }
}