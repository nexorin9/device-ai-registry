package com.cf.deviceairegistry.model;

import com.cf.deviceairegistry.ai.HttpModelGateway;
import com.cf.deviceairegistry.audit.ModelGatewayAudit;
import com.cf.deviceairegistry.event.Event;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ModelGateway 错误降级测试（5 case）—— Task 12。
 *
 * <p>本测试覆盖 M3 ModelGateway（{@link HttpModelGateway#explainDiff(Event)}）在 4 类
 * ModelGatewayException 下的降级行为，验证"模型不可达**不**阻塞主流程，事件继续走到
 * awaiting_two_man 走双门禁人工确认"：</p>
 *
 * <ol>
 *   <li><b>UNAVAILABLE（5xx 服务端错误）</b> — WireMock stub 503 → catch UNAVAILABLE →
 *       返回 source=FALLBACK_RULE 的 DiffExplanation，audit_log 新增 step=model_unreachable 行</li>
 *   <li><b>TIMEOUT（客户端超时）</b> — WireMock 5s 延迟 + 1.5s 客户端超时 → catch TIMEOUT →
 *       同上降级路径</li>
 *   <li><b>UNPARSEABLE（响应缺 content 字段）</b> — WireMock 200 但 choices[0].message.content 为空
 *       → catch UNPARSEABLE → 同上降级路径</li>
 *   <li><b>VALIDATION_FAILED（业务字段越界）</b> — OpenAiClient 不会主动抛此异常；用
 *       匿名 OpenAiClient 子类强制抛 ModelGatewayException(VALIDATION_FAILED) → 同上降级路径。
 *       用于兜住"4 类错误都走同一降级路径"的不变式</li>
 *   <li><b>payload 字段核验</b> — 校验 model_unreachable=true / caller=M3_Action / error_type
 *       与 event_id / algorithm_id / device_master_key 三主键均正确写入 audit_log.payload</li>
 * </ol>
 *
 * <p>关键不变量：</p>
 * <ul>
 *   <li>explainDiff() 在 4 类错误下**不**抛异常，业务链继续推进</li>
 *   <li>返回的 DiffExplanation source=FALLBACK_RULE、isFallback()=true</li>
 *   <li>audit_log 新增行 step=model_unreachable、worker=model_gateway、suspicious_score=0.5</li>
 *   <li>payload 含 caller/error_type/model_unreachable=true 三个必填字段</li>
 * </ul>
 *
 * <p>本测试**不**走 {@code @SpringBootTest}；改用直接构造 + WireMock dynamic port + 手动
 * 建表的 SQLite，与 {@code OpenAiClientTest} / {@code PipelineManagerTest} 模式一致。</p>
 */
class ModelGatewayDegradationTest {

    private static WireMockServer wireMockServer;
    private static int wireMockPort;
    private static final long SHORT_TIMEOUT_MS = 1500L;

    @TempDir
    Path tempDir;

    private ObjectMapper objectMapper;

    @BeforeAll
    static void startWireMock() {
        wireMockServer = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wireMockServer.start();
        wireMockPort = wireMockServer.port();
    }

    @AfterAll
    static void stopWireMock() {
        if (wireMockServer != null) {
            wireMockServer.stop();
        }
    }

    @BeforeEach
    void setUp() {
        wireMockServer.resetAll();
        objectMapper = new ObjectMapper();
    }

    // ===================================================================
    // (1) 5xx → UNAVAILABLE → 降级 + audit_log model_unreachable 行
    // ===================================================================

    @Test
    void unavailable_5xx_returns_fallback_and_writes_model_unreachable_audit() throws Exception {
        // WireMock 模拟 503
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(503)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"service unavailable\"}")));

        long beforeCount = countAuditLogRows();
        HttpModelGateway gateway = buildHttpModelGateway();
        Event sample = sampleEvent();

        DiffExplanation result = gateway.explainDiff(sample);

        // (a) explainDiff 不抛异常 + 返回降级实例
        assertNotNull(result, "UNAVAILABLE 路径下 explainDiff 不应抛异常 / 返回 null");
        assertAll("UNAVAILABLE 降级 DiffExplanation 字段",
                () -> assertEquals(DiffExplanation.SOURCE_FALLBACK_RULE, result.source(),
                        "source 应为 FALLBACK_RULE（降级）"),
                () -> assertTrue(result.isFallback(), "isFallback() 应为 true"),
                () -> assertEquals(0.5, result.suspiciousScore(), 1e-9,
                        "suspiciousScore 应为 0.5（降级中等可疑分）"),
                () -> assertNotNull(result.why(), "why 不应为 null"),
                () -> assertTrue(result.why().contains("UNAVAILABLE"),
                        "why 应包含 errorType=UNAVAILABLE，便于人工快速识别降级原因"),
                () -> assertTrue(result.why().contains("人工复核")
                                || result.why().contains("人工"),
                        "why 应含'人工复核'提示，引导操作员走双门禁"),
                () -> assertNotNull(result.improvement(), "improvement 不应为 null"),
                () -> assertFalse(result.improvement().isBlank(),
                        "improvement 不应为空（应给人工操作指引）"));

        // (b) audit_log +2 行（model_gateway_call + model_unreachable）
        long afterCount = countAuditLogRows();
        assertEquals(beforeCount + 2, afterCount,
                "UNAVAILABLE 路径下 audit_log 应新增 2 行：model_gateway_call + model_unreachable");

        // (c) model_unreachable 行存在性
        Map<String, Object> unreachableRow = latestAuditLogByStep("model_unreachable");
        assertNotNull(unreachableRow, "UNAVAILABLE 路径下应存在 model_unreachable 行");
        assertAll("model_unreachable 行字段",
                () -> assertEquals("model_unreachable", unreachableRow.get("step")),
                () -> assertEquals("model_gateway", unreachableRow.get("worker")),
                () -> assertEquals(sample.eventId(), unreachableRow.get("event_id")),
                () -> assertEquals(sample.algorithmId(), unreachableRow.get("algorithm_id")),
                () -> assertEquals(sample.deviceMasterKey(), unreachableRow.get("device_master_key")),
                () -> assertEquals("system", unreachableRow.get("operator_role")),
                () -> assertEquals(0.5, ((Number) unreachableRow.get("suspicious_score")).doubleValue(), 1e-9));
    }

    // ===================================================================
    // (2) 超时 → TIMEOUT → 降级 + audit_log model_unreachable 行
    // ===================================================================

    @Test
    void timeout_returns_fallback_and_writes_model_unreachable_audit() throws Exception {
        // 5s 延迟 > 1.5s 客户端超时 → TIMEOUT
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"choices\":[]}")
                        .withFixedDelay(5000)));

        long beforeCount = countAuditLogRows();
        HttpModelGateway gateway = buildHttpModelGateway();
        Event sample = sampleEvent();

        DiffExplanation result = gateway.explainDiff(sample);

        // (a) 降级 + 含 TIMEOUT
        assertNotNull(result, "TIMEOUT 路径下 explainDiff 不应抛异常");
        assertAll("TIMEOUT 降级",
                () -> assertEquals(DiffExplanation.SOURCE_FALLBACK_RULE, result.source()),
                () -> assertTrue(result.isFallback()),
                () -> assertEquals(0.5, result.suspiciousScore(), 1e-9),
                () -> assertTrue(result.why().contains("TIMEOUT"),
                        "why 应包含 errorType=TIMEOUT"));

        // (b) audit_log +2 行 + model_unreachable 行存在
        long afterCount = countAuditLogRows();
        assertEquals(beforeCount + 2, afterCount, "TIMEOUT 路径下 audit_log 应新增 2 行");

        Map<String, Object> unreachableRow = latestAuditLogByStep("model_unreachable");
        assertNotNull(unreachableRow, "TIMEOUT 路径下应存在 model_unreachable 行");
        assertEquals("model_unreachable", unreachableRow.get("step"));
        assertEquals(sample.eventId(), unreachableRow.get("event_id"));
    }

    // ===================================================================
    // (3) 200 但 content 缺失 → UNPARSEABLE → 降级 + audit_log model_unreachable 行
    // ===================================================================

    @Test
    void unparseable_returns_fallback_and_writes_model_unreachable_audit() throws Exception {
        // 合法 JSON 但 choices[0].message.content 为空 → firstContent() 返回 null → UNPARSEABLE
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"id\":\"chatcmpl-test-deg-001\","
                                + "\"model\":\"gpt-test-model\","
                                + "\"choices\":[{\"index\":0,\"message\":{}}],"
                                + "\"usage\":{}}")));

        long beforeCount = countAuditLogRows();
        HttpModelGateway gateway = buildHttpModelGateway();
        Event sample = sampleEvent();

        DiffExplanation result = gateway.explainDiff(sample);

        // (a) 降级
        assertNotNull(result, "UNPARSEABLE 路径下 explainDiff 不应抛异常");
        assertAll("UNPARSEABLE 降级",
                () -> assertEquals(DiffExplanation.SOURCE_FALLBACK_RULE, result.source()),
                () -> assertTrue(result.isFallback()),
                () -> assertEquals(0.5, result.suspiciousScore(), 1e-9),
                () -> assertTrue(result.why().contains("UNPARSEABLE"),
                        "why 应包含 errorType=UNPARSEABLE"));

        // (b) audit_log +2 行
        long afterCount = countAuditLogRows();
        assertEquals(beforeCount + 2, afterCount, "UNPARSEABLE 路径下 audit_log 应新增 2 行");

        Map<String, Object> unreachableRow = latestAuditLogByStep("model_unreachable");
        assertNotNull(unreachableRow, "UNPARSEABLE 路径下应存在 model_unreachable 行");
    }

    // ===================================================================
    // (4) VALIDATION_FAILED：OpenAiClient 不会主动抛，用匿名子类强制抛 → 降级路径兜住
    // ===================================================================

    @Test
    void validation_failed_returns_fallback_and_writes_model_unreachable_audit() throws Exception {
        // 直接构造 HttpModelGateway 注入"始终抛 VALIDATION_FAILED"的 OpenAiClient 子类
        OpenAiClient throwingClient = new OpenAiClient(
                "http://localhost:1", "no-such-key", "gpt-test-model", SHORT_TIMEOUT_MS, objectMapper) {
            @Override
            public String chatOnce(String system, String user) {
                throw new ModelGatewayException(
                        ModelGatewayException.ErrorType.VALIDATION_FAILED,
                        "测试用例：强制抛 VALIDATION_FAILED 异常");
            }
        };

        Path dbPath = tempDir.resolve("test-validation.db");
        bootstrapSchema(dbPath);
        DataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + dbPath.toString());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        ModelGatewayAudit audit = new ModelGatewayAudit(jdbc, objectMapper);
        HttpModelGateway gateway = new HttpModelGateway(throwingClient, objectMapper, audit);
        Event sample = sampleEvent();

        long beforeCount = countAuditLogRows(dbPath);
        DiffExplanation result = gateway.explainDiff(sample);

        // (a) 降级 + 含 VALIDATION_FAILED
        assertNotNull(result, "VALIDATION_FAILED 路径下 explainDiff 不应抛异常");
        assertAll("VALIDATION_FAILED 降级",
                () -> assertEquals(DiffExplanation.SOURCE_FALLBACK_RULE, result.source()),
                () -> assertTrue(result.isFallback()),
                () -> assertEquals(0.5, result.suspiciousScore(), 1e-9),
                () -> assertTrue(result.why().contains("VALIDATION_FAILED"),
                        "why 应包含 errorType=VALIDATION_FAILED"));

        // (b) audit_log +2 行 + model_unreachable 行存在
        long afterCount = countAuditLogRows(dbPath);
        assertEquals(beforeCount + 2, afterCount, "VALIDATION_FAILED 路径下 audit_log 应新增 2 行");

        Map<String, Object> unreachableRow = latestAuditLogByStepFromPath("model_unreachable", dbPath);
        assertNotNull(unreachableRow, "VALIDATION_FAILED 路径下应存在 model_unreachable 行");
        assertEquals(sample.eventId(), unreachableRow.get("event_id"));
    }

    // ===================================================================
    // (5) payload 字段核验：model_unreachable=true + error_type + 事件三主键
    // ===================================================================

    @Test
    void model_unreachable_payload_contains_required_fields() throws Exception {
        // 用 UNAVAILABLE 触发，验证 payload 字段完整性
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(503)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"unavailable\"}")));

        HttpModelGateway gateway = buildHttpModelGateway();
        Event sample = sampleEvent();

        gateway.explainDiff(sample);

        Map<String, Object> unreachableRow = latestAuditLogByStep("model_unreachable");
        assertNotNull(unreachableRow, "应存在 model_unreachable 行");

        String payload = (String) unreachableRow.get("payload");
        assertNotNull(payload, "payload 不应为 null");
        assertFalse(payload.isBlank(), "payload 不应为空");

        // 解析 payload JSON 校验 4 必填字段
        JsonNode payloadNode = objectMapper.readTree(payload);
        assertAll("model_unreachable payload 必填字段",
                () -> assertEquals("M3_Action", payloadNode.path("caller").asText(),
                        "caller 应为 M3_Action"),
                () -> assertEquals("UNAVAILABLE", payloadNode.path("error_type").asText(),
                        "error_type 应为 UNAVAILABLE"),
                () -> assertTrue(payloadNode.path("model_unreachable").asBoolean(),
                        "model_unreachable 应为 true（关键标志位）"),
                () -> assertFalse(payloadNode.path("reason").asText().isBlank(),
                        "reason 不应为空（应说明降级原因）"),
                () -> assertTrue(payloadNode.path("reason").asText().contains("FALLBACK_RULE")
                                || payloadNode.path("reason").asText().contains("双门禁")
                                || payloadNode.path("reason").asText().contains("人工"),
                        "reason 应引导人工双门禁确认"));
    }

    // ===================================================================
    // helpers
    // ===================================================================

    /**
     * 构造 {@link HttpModelGateway} + 真实 {@link JdbcTemplate}（指向 {@code @TempDir} SQLite），
     * 用于 4 类降级用例。手动执行 schema.sql 建表，避免依赖 @SpringBootTest。
     */
    private HttpModelGateway buildHttpModelGateway() throws Exception {
        Path dbPath = tempDir.resolve("test-degrade.db");
        bootstrapSchema(dbPath);
        DataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + dbPath.toString());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        ModelGatewayAudit audit = new ModelGatewayAudit(jdbc, objectMapper);

        OpenAiClient client = new OpenAiClient(
                "http://localhost:" + wireMockPort,
                "test-openai-key-not-placeholder",
                "gpt-test-model",
                SHORT_TIMEOUT_MS,
                objectMapper);
        return new HttpModelGateway(client, objectMapper, audit);
    }

    private void bootstrapSchema(Path dbPath) throws Exception {
        Path schemaPath = locateSchemaSql();
        try (Connection conn = openSqliteConnection(dbPath);
             Statement st = conn.createStatement()) {
            String schema = Files.readString(schemaPath);
            for (String stmt : schema.split(";")) {
                String trimmed = stmt.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("--")) continue;
                st.execute(trimmed);
            }
        }
    }

    /**
     * 定位主资源 schema.sql 路径。Maven 约定 src/main/resources/db/schema.sql 在 classpath；
     * 单元测试从工作目录解析：device-ai-registry/src/main/resources/db/schema.sql。
     */
    private Path locateSchemaSql() {
        Path candidate = Path.of("src", "main", "resources", "db", "schema.sql");
        if (Files.exists(candidate)) return candidate;
        candidate = Path.of("device-ai-registry", "src", "main", "resources", "db", "schema.sql");
        if (Files.exists(candidate)) return candidate;
        throw new IllegalStateException("无法定位 schema.sql（期望 src/main/resources/db/schema.sql）");
    }

    private Connection openSqliteConnection(Path dbPath) throws Exception {
        java.sql.DriverManager.registerDriver(new org.sqlite.JDBC());
        return java.sql.DriverManager.getConnection("jdbc:sqlite:" + dbPath.toString());
    }

    private long countAuditLogRows() {
        return countAuditLogRows(tempDir.resolve("test-degrade.db"));
    }

    private long countAuditLogRows(Path dbPath) {
        try {
            Connection conn = openSqliteConnection(dbPath);
            try (Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM audit_log")) {
                return rs.next() ? rs.getLong(1) : 0L;
            } finally {
                conn.close();
            }
        } catch (Exception e) {
            throw new IllegalStateException("统计 audit_log 行数失败：" + e.getMessage(), e);
        }
    }

    /**
     * 查询最近一条 step=指定值 的 audit_log 行；找不到返回 null。
     */
    private Map<String, Object> latestAuditLogByStep(String step) {
        return latestAuditLogByStepFromPath(step, tempDir.resolve("test-degrade.db"));
    }

    private Map<String, Object> latestAuditLogByStepFromPath(String step, Path dbPath) {
        try {
            Connection conn = openSqliteConnection(dbPath);
            try (Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery(
                         "SELECT step, worker, event_id, algorithm_id, device_master_key, "
                                 + "suspicious_score, operator_role, payload, occurred_at "
                                 + "FROM audit_log WHERE step = ? ORDER BY id DESC LIMIT 1")) {
                st.setString(1, step);
                boolean has = rs.next();
                if (!has) {
                    // SQLite JDBC 不支持 prepared statement 复用，先关闭再 fallback
                }
            } finally {
                conn.close();
            }
        } catch (Exception ignored) {
            // 走 fallback 路径
        }
        // 用 Statement 字符串拼接做第二次查询（test-only，不接受外部输入）
        try {
            Connection conn = openSqliteConnection(dbPath);
            try (Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery(
                         "SELECT step, worker, event_id, algorithm_id, device_master_key, "
                                 + "suspicious_score, operator_role, payload, occurred_at "
                                 + "FROM audit_log WHERE step = '"
                                 + step.replace("'", "''")
                                 + "' ORDER BY id DESC LIMIT 1")) {
                if (!rs.next()) return null;
                java.util.LinkedHashMap<String, Object> row = new java.util.LinkedHashMap<>();
                row.put("step", rs.getString("step"));
                row.put("worker", rs.getString("worker"));
                row.put("event_id", rs.getString("event_id"));
                row.put("algorithm_id", rs.getString("algorithm_id"));
                row.put("device_master_key", rs.getString("device_master_key"));
                row.put("suspicious_score", rs.getObject("suspicious_score"));
                row.put("operator_role", rs.getString("operator_role"));
                row.put("payload", rs.getString("payload"));
                row.put("occurred_at", rs.getString("occurred_at"));
                return row;
            } finally {
                conn.close();
            }
        } catch (Exception e) {
            throw new IllegalStateException("查询 audit_log step=" + step + " 失败：" + e.getMessage(), e);
        }
    }

    private Event sampleEvent() {
        return new Event(
                "evt-degrade-test-001",
                "alg-CT-LungDetect-1.0",
                "CT-LUNG-001",
                "algorithm_update",
                "{\"version\":\"1.0\",\"threshold\":0.50}",
                "{\"version\":\"1.1\",\"threshold\":0.35}",
                "f7c8a9b1d2e3f4a5b6c7d8e9f0a1b2c3",
                "训练集：公开 LIDC 肺结节 + 院内 2024 年 1200 例",
                List.of("胸部 CT 平扫", "肺结节筛查"),
                "vendor-philips-ai-team",
                "2026-10-15T08:00:00Z",
                "2026-10-15T08:00:01Z");
    }
}
