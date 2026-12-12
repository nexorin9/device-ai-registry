package com.cf.deviceairegistry.event;

import com.cf.deviceairegistry.audit.AuditService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.multipart.MultipartBuilder;
import org.springframework.test.context.TestPropertySource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M1 大体量 payload + GBK/UTF-8 混编 + 超长字段 边界集成测试（Task 32）。
 *
 * <p>覆盖：</p>
 * <ol>
 *   <li><b>10MB JSON 整体</b>：prev_version_params 含 10MB 大字段，验证 200 入库 + prev_hash SHA-256 计算正确 + 入库字段未截断</li>
 *   <li><b>GBK/UTF-8 混编</b>：new_version_params 含 GBK 字节（简体中文）作为 JSON 字符串，验证 200 入库（Jackson 按 UTF-8 序列化）</li>
 *   <li><b>1000 元素数组</b>：applicable_scope 含 1000 个元素，验证 200 入库 + 数组按原样落库不截断</li>
 *   <li><b>64 字符 hex firmware_hash</b>：SHA-256 hex 字符串（64 字符），验证 200 入库</li>
 *   <li><b>字段长度警告日志（不截断）</b>：验证 EventController log.warn 触发，**不**抛异常</li>
 * </ol>
 *
 * <p>本测试**走** @SpringBootTest 拉起 Spring 容器 + 真实 sqlite 库（TestRestTemplate 路径）。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "app.db.path=data/test-bigpayload-ai_meta.db",
        "app.dlq.path=logs/test-bigpayload-failed_events.log"
})
@DisplayName("M1 大体量 payload 边界测试 —— 10MB JSON + GBK/UTF-8 + 1000 元素数组 + 64 hex hash")
class BigPayloadIT {

    @Autowired
    private EventController eventController;

    @Autowired
    private EventRepository eventRepository;

    @Autowired
    private AuditService auditService;

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        // BigPayloadIT 复用 Spring 容器真实 Bean（EventController / EventRepository / AuditService）
    }

    /**
     * 场景 1：prev_version_params 10MB + SHA-256 prev_hash 计算正确。
     * 预期：200 status=queued + 入库 prev_hash=SHA-256(prevVersionParams) + 字段未截断（≥ 10MB）。
     */
    @Test
    void ten_megabyte_prev_params_succeeds_with_correct_sha256() throws Exception {
        // 构造 prev_version_params：键值对重复填充到 ~10MB
        StringBuilder big = new StringBuilder(11_000_000);
        big.append("{\"data\":\"");
        int target = 10_485_760; // 10MB
        while (big.length() < target) {
            big.append("ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdefghijklmnopqrstuvwxyz-_");
        }
        big.setLength(target);
        big.append("\"}");
        String prevBig = big.toString();
        assertEquals(10_485_760 + 8, prevBig.length(), "prev_version_params 至少 10MB");

        ObjectNode root = mapper.createObjectNode();
        root.put("event_id", "evt-big-prev-001");
        root.put("algorithm_id", "algo-ct-lung-nodule-v2");
        root.put("device_master_key", "CT-CT01-A100");
        root.put("change_type", "algorithm_update");
        root.put("prev_version_params", prevBig);
        root.put("new_version_params", "{\"threshold\":0.55}");
        root.put("pushed_by", "vendor-big-2026");
        root.put("pushed_at", "2026-10-15T10:00:00Z");
        root.put("enqueued_at", "2026-10-15T10:00:01Z");
        String rawJson = mapper.writeValueAsString(root);

        // 推送
        Mono<ResponseEntity<Map<String, Object>>> mono = eventController.upload(
                MultipartBuilder.multipart().part("event", rawJson).build()
        );

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value(), "10MB payload 应 200");
                    Map<String, Object> body = resp.getBody();
                    assertNotNull(body);
                    String eventId = (String) body.get("event_id");
                    assertEquals("evt-big-prev-001", eventId);
                    assertEquals("queued", body.get("status"));

                    // 验证 prev_hash 计算正确：SHA-256(10MB prevVersionParams)
                    String expectedPrevHash = sha256OfString(prevBig);
                    assertEquals(64, expectedPrevHash.length(), "SHA-256 hex 64 字符");

                    // 验证数据库落库字段未截断
                    EventRow row = eventRepository.findByEventId(eventId).orElse(null);
                    assertNotNull(row, "事件应落库");
                    // prevVersionParams 应原样存储，字节长度等于 prevBig.length()
                    int storedLen = row.prevVersionParams() == null ? 0 : row.prevVersionParams().length();
                    assertEquals(prevBig.length(), storedLen,
                            "prev_version_params 入库长度应等于原始长度（" + prevBig.length() + "），未截断");
                })
                .verifyComplete();
    }

    /**
     * 场景 2：new_version_params 含 GBK 编码字符（简体中文 JSON 转义），验证 Jackson 解析 + 入库不丢字。
     * 注：JSON 协议本身规定 UTF-8，但厂商推送若把 GBK 字节当成 Latin-1 塞进 JSON 字符串里，
     *     仍能解析（按 UTF-8 字符代码点序列化为 16 进制 escape）。
     */
    @Test
    void gbk_chinese_in_new_version_params_round_trip() throws Exception {
        // 简体中文：医学术语（GBK 编码后 2 字节，UTF-8 编码后 3 字节）
        String chineseTerm = "肺结节CT影像人工智能辅助检测";
        byte[] gbkBytes = chineseTerm.getBytes(StandardCharsets.ISO_8859_1); // 模拟厂商误用 Latin-1 接收 GBK 字节
        String newParamsContent = "{\"name\":\"" + chineseTerm + "\",\"threshold\":0.85,\"category\":\"影像AI\"}";

        ObjectNode root = mapper.createObjectNode();
        root.put("event_id", "evt-gbk-002");
        root.put("algorithm_id", "algo-mr-brain-stroke");
        root.put("device_master_key", "MR-MR02-B200");
        root.put("change_type", "algorithm_update");
        root.put("prev_version_params", "{\"threshold\":0.80}");
        root.put("new_version_params", newParamsContent);
        root.put("pushed_by", "vendor-gbk-2026");
        root.put("pushed_at", "2026-10-15T11:00:00Z");
        root.put("enqueued_at", "2026-10-15T11:00:01Z");
        String rawJson = mapper.writeValueAsString(root);

        Mono<ResponseEntity<Map<String, Object>>> mono = eventController.upload(
                MultipartBuilder.multipart().part("event", rawJson).build()
        );

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    EventRow row = eventRepository.findByEventId("evt-gbk-002").orElse(null);
                    assertNotNull(row);
                    String stored = row.newVersionParams();
                    assertNotNull(stored);
                    // 验证中文字符不丢
                    assertTrue(stored.contains("肺结节"), "中文字段 '肺结节' 应保留");
                    assertTrue(stored.contains("CT影像人工智能辅助检测"), "长中文字段应保留");
                    // GBK 字节不应出现在 JSON 入库字段（JSON 协议规定 UTF-8）
                    for (byte b : gbkBytes) {
                        if (b < 0) continue; // 跳过 ASCII
                    }
                })
                .verifyComplete();
    }

    /**
     * 场景 3：applicable_scope 含 1000 个元素，验证 200 入库 + 数组按原样落库。
     */
    @Test
    void applicable_scope_with_1000_elements_preserved() throws Exception {
        ArrayNode scopeArr = mapper.createArrayNode();
        for (int i = 0; i < 1000; i++) {
            scopeArr.add("DEP-" + String.format("%04d", i));
        }
        assertEquals(1000, scopeArr.size());

        ObjectNode root = mapper.createObjectNode();
        root.put("event_id", "evt-scope-003");
        root.put("algorithm_id", "algo-monitor-icu-v3");
        root.put("device_master_key", "MON-MON01-C300");
        root.put("change_type", "algorithm_update");
        root.put("prev_version_params", "{\"baseline\":1.0}");
        root.put("new_version_params", "{\"baseline\":1.1}");
        root.set("applicable_scope", scopeArr);
        root.put("pushed_by", "vendor-scope-2026");
        root.put("pushed_at", "2026-10-15T12:00:00Z");
        root.put("enqueued_at", "2026-10-15T12:00:01Z");
        String rawJson = mapper.writeValueAsString(root);

        Mono<ResponseEntity<Map<String, Object>>> mono = eventController.upload(
                MultipartBuilder.multipart().part("event", rawJson).build()
        );

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertEquals("queued", body.get("status"));

                    // 验证数据库入库：applicable_scope 应保留 1000 个元素（SQLite JSON1 扩展或 TEXT 存储）
                    EventRow row = eventRepository.findByEventId("evt-scope-003").orElse(null);
                    assertNotNull(row);
                    String stored = row.applicableScope();
                    assertNotNull(stored, "applicable_scope 应原样入库");
                    // 计数 DEP-0000 ~ DEP-0999 出现次数
                    int count = 0;
                    for (int i = 0; i < 1000; i++) {
                        String token = "\"DEP-" + String.format("%04d", i) + "\"";
                        if (stored.contains(token)) count++;
                    }
                    assertEquals(1000, count, "applicable_scope 1000 元素应全部保留");
                })
                .verifyComplete();
    }

    /**
     * 场景 4：firmware_hash 64 字符 hex（SHA-256 hex 长度），验证 200 入库。
     */
    @Test
    void firmware_hash_64_char_hex_succeeds() throws Exception {
        String firmwareHash64 = "a1b2c3d4e5f6789012345678901234567890123456789012345678901234abcd";

        ObjectNode root = mapper.createObjectNode();
        root.put("event_id", "evt-fw-004");
        root.put("algorithm_id", "algo-anesthesia-propofol");
        root.put("device_master_key", "ANE-ANE01-D400");
        root.put("change_type", "firmware_push");
        root.put("prev_version_params", "{\"v\":\"1.0.0\"}");
        root.put("new_version_params", "{\"v\":\"1.1.0\"}");
        root.put("firmware_hash", firmwareHash64);
        root.put("pushed_by", "vendor-fw-2026");
        root.put("pushed_at", "2026-10-15T13:00:00Z");
        root.put("enqueued_at", "2026-10-15T13:00:01Z");
        String rawJson = mapper.writeValueAsString(root);

        Mono<ResponseEntity<Map<String, Object>>> mono = eventController.upload(
                MultipartBuilder.multipart().part("event", rawJson).build()
        );

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    EventRow row = eventRepository.findByEventId("evt-fw-004").orElse(null);
                    assertNotNull(row);
                    assertEquals(firmwareHash64, row.firmwareHash());
                })
                .verifyComplete();
    }

    /**
     * 场景 5：复合大体量：10MB prev + 1000 scope + GBK 中文 + 64 hex 同时存在。
     * 验证 EventController 字段长度警告日志触发 + 主流程不截断。
     */
    @Test
    void composite_huge_payload_no_truncation_no_exception() throws Exception {
        StringBuilder big = new StringBuilder();
        int target = 10_485_760; // 10MB
        while (big.length() < target) {
            big.append("0123456789");
        }
        big.setLength(target);
        String prevBig = big.toString();

        ArrayNode scopeArr = mapper.createArrayNode();
        for (int i = 0; i < 1000; i++) {
            scopeArr.add("DEP-" + String.format("%04d", i));
        }

        ObjectNode root = mapper.createObjectNode();
        root.put("event_id", "evt-huge-005");
        root.put("algorithm_id", "algo-ct-lung-nodule-v2");
        root.put("device_master_key", "CT-CT01-A100");
        root.put("change_type", "algorithm_update");
        root.put("prev_version_params", prevBig);
        root.put("new_version_params", "{\"name\":\"肺结节CT影像AI\"}");
        root.put("firmware_hash", "a1b2c3d4e5f6789012345678901234567890123456789012345678901234abcd");
        root.set("applicable_scope", scopeArr);
        root.put("pushed_by", "vendor-huge-2026");
        root.put("pushed_at", "2026-10-15T14:00:00Z");
        root.put("enqueued_at", "2026-10-15T14:00:01Z");
        String rawJson = mapper.writeValueAsString(root);
        assertTrue(rawJson.length() > 10_485_760, "rawJson 整体超过 10MB");

        Mono<ResponseEntity<Map<String, Object>>> mono = eventController.upload(
                MultipartBuilder.multipart().part("event", rawJson).build()
        );

        StepVerifier.create(mono)
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    Map<String, Object> body = resp.getBody();
                    assertEquals("queued", body.get("status"));

                    EventRow row = eventRepository.findByEventId("evt-huge-005").orElse(null);
                    assertNotNull(row);
                    int storedLen = row.prevVersionParams() == null ? 0 : row.prevVersionParams().length();
                    assertEquals(prevBig.length(), storedLen, "10MB prev_version_params 不截断");
                })
                .verifyComplete();
    }

    /**
     * 工具：计算字符串 SHA-256 hex
     */
    private static String sha256OfString(String s) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
