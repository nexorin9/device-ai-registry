package com.cf.deviceairegistry.model;

import com.cf.deviceairegistry.ai.HttpModelGateway;
import com.cf.deviceairegistry.audit.ModelGatewayAudit;
import com.cf.deviceairegistry.event.Event;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAiClient 协议兼容测试（WireMock 4 case）—— Task 11。
 *
 * <p>本测试覆盖 M3 ModelGateway 调用层（{@link OpenAiClient}）在 4 种服务端响应下
 * 的异常分类与成功路径：</p>
 *
 * <ol>
 *   <li><b>(a) 合法 200</b> — choices[0].message.content 是合法 JSON → {@code chatOnce()}
 *       正常返回 content；{@link DiffExplanation#fromJson} 解析出 why / improvement / suspicious_score
 *       三字段；走完整 {@link HttpModelGateway#explainDiff(Event)} 链路后 audit_log +1 行。</li>
 *   <li><b>(b) 不可达</b> — 服务端 5 秒延迟 + 客户端 1.5 秒超时 → 触发 Reactor TimeoutException
 *       → {@link ModelGatewayException} ErrorType.TIMEOUT。</li>
 *   <li><b>(c) 5xx</b> — 服务端返回 503 → {@link ModelGatewayException} ErrorType.UNAVAILABLE。</li>
 *   <li><b>(d) 200 但 body 不可解析</b> — 200 + 合法 JSON 但 choices[0].message.content 为空
 *       → {@code firstContent()} 返回 null → {@link ModelGatewayException} ErrorType.UNPARSEABLE。</li>
 * </ol>
 *
 * <p><b>只测异常分类</b>，降级行为（HttpModelGateway 在 catch 后返回 FALLBACK_RULE 实例）
 * 在 Task 12 中独立测。</p>
 *
 * <p>本测试**不**走 {@code @SpringBootTest}，避免 {@code Bootstrap} 启动期对占位凭据的
 * fail-fast 检查；改用直接构造 + WireMock dynamic port，与
 * {@code PipelineManagerTest} / {@code EventControllerTest} 的模式一致。</p>
 */
class OpenAiClientTest {

    private static WireMockServer wireMockServer;
    private static int wireMockPort;
    private static final long SHORT_TIMEOUT_MS = 1500L;

    @TempDir
    Path tempDir;

    private ObjectMapper objectMapper;
    private OpenAiClient openAiClient;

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
        openAiClient = new OpenAiClient(
                "http://localhost:" + wireMockPort,
                "test-openai-key-not-placeholder",
                "gpt-test-model",
                SHORT_TIMEOUT_MS,
                objectMapper);
    }

    // ===================================================================
    // (a) 合法 200 → ChatResponse 解析成功 + DiffExplanation 三字段 + audit_log +1
    // ===================================================================

    @Test
    void legal_200_response_parses_to_content_and_diff_explanation_with_audit_log_row() throws Exception {
        // WireMock 模拟 OpenAI-compatible 协议返回：model 返回合法 JSON 三字段
        String modelContent = "{\"why\":\"增加输入图像分辨率，减少误检\",\""
                + "\"improvement\":\"建议信息科复核推理延迟变化\",\""
                + "\"suspicious_score\":0.35}";
        String responseBody = "{\"id\":\"chatcmpl-test-001\","
                + "\"model\":\"gpt-test-model\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":"
                + objectMapper.writeValueAsString(modelContent)
                + "},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":42,\"completion_tokens\":18,\"total_tokens\":60}}";

        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(responseBody)));

        // (a1) chatOnce() 直接调用：合法 200 → 解析出 content 字符串，无异常
        String content = openAiClient.chatOnce("sys-prompt", "user-prompt");
        assertNotNull(content, "合法 200 应返回非空 content");
        assertFalse(content.isBlank(), "合法 200 返回的 content 不应为空白");
        assertEquals(modelContent, content, "返回的 content 应等于 stub 的 message.content");

        // (a2) 用 DiffExplanation.fromJson 解析 content，验证 why / improvement / suspicious_score 三字段
        DiffExplanation de = DiffExplanation.fromJson(content, objectMapper);
        assertAll("DiffExplanation 三字段齐全",
                () -> assertNotNull(de, "DiffExplanation 不应为 null"),
                () -> assertNotNull(de.why(), "why 字段不应为 null"),
                () -> assertFalse(de.why().isBlank(), "why 字段不应为空"),
                () -> assertNotNull(de.improvement(), "improvement 字段不应为 null"),
                () -> assertFalse(de.improvement().isBlank(), "improvement 字段不应为空"),
                () -> assertNotNull(de.suspiciousScore(), "suspiciousScore 字段不应为 null"),
                () -> assertEquals(0.35, de.suspiciousScore(), 1e-9, "suspiciousScore 应为 0.35"),
                () -> assertEquals(DiffExplanation.SOURCE_MODEL, de.source(), "source 应为 MODEL"),
                () -> assertFalse(de.isFallback(), "合法 200 不应是降级实例"));

        // (a3) 走完整 HttpModelGateway.explainDiff 链路：构造 JdbcTemplate 指向 @TempDir SQLite，
        //      手动建表（audit_log），调用后断言 audit_log +1 行
        long beforeCount = countAuditLogRows();
        HttpModelGateway gateway = buildHttpModelGateway();
        Event sample = sampleEvent();
        DiffExplanation explained = gateway.explainDiff(sample);

        assertNotNull(explained, "explainDiff 不应返回 null");
        assertEquals(DiffExplanation.SOURCE_MODEL, explained.source(),
                "合法 200 路径下 explainDiff 返回的实例 source=MODEL（未触发降级）");

        long afterCount = countAuditLogRows();
        assertEquals(beforeCount + 1, afterCount,
                "合法 200 调用后 audit_log 应新增 1 行（model_gateway_call 审计）");

        // (a4) 校验 audit_log 新增行的关键字段
        Map<String, Object> latestRow = latestAuditLogRow();
        assertAll("audit_log 新增行字段",
                () -> assertEquals("model_gateway_call", latestRow.get("step"),
                        "step 应为 model_gateway_call"),
                () -> assertEquals("model_gateway", latestRow.get("worker"),
                        "worker 应为 model_gateway"),
                () -> assertEquals(sample.eventId(), latestRow.get("event_id"),
                        "event_id 应等于传入 Event 的 eventId"),
                () -> assertEquals(sample.algorithmId(), latestRow.get("algorithm_id"),
                        "algorithm_id 应等于传入 Event 的 algorithmId"),
                () -> assertEquals("system", latestRow.get("operator_role"),
                        "operator_role 应为 system（系统调用）"));
    }

    // ===================================================================
    // (b) 不可达：WireMock 5s 延迟 + 客户端 1.5s 超时 → TIMEOUT
    // ===================================================================

    @Test
    void unreachable_endpoint_due_to_client_timeout_throws_TIMEOUT() {
        // 5 秒延迟 > 1.5 秒客户端超时 → 必然触发 TIMEOUT 路径
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"choices\":[]}")
                        .withFixedDelay(5000)));

        ModelGatewayException ex = assertThrows(ModelGatewayException.class,
                () -> openAiClient.chatOnce("sys", "user"),
                "客户端超时后 chatOnce 应抛 ModelGatewayException");

        assertAll("不可达 → TIMEOUT 异常分类",
                () -> assertEquals(ModelGatewayException.ErrorType.TIMEOUT, ex.getErrorType(),
                        "errorType 应为 TIMEOUT（不可达 + 客户端超时）"),
                () -> assertNotNull(ex.getMessage(), "异常 message 不应为 null"),
                () -> assertFalse(ex.getMessage().isBlank(), "异常 message 不应为空"));
    }

    // ===================================================================
    // (c) 5xx → UNAVAILABLE
    // ===================================================================

    @Test
    void server_5xx_throws_UNAVAILABLE() {
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(503)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"service unavailable\"}")));

        ModelGatewayException ex = assertThrows(ModelGatewayException.class,
                () -> openAiClient.chatOnce("sys", "user"),
                "服务端 503 应抛 ModelGatewayException");

        assertAll("5xx → UNAVAILABLE 异常分类",
                () -> assertEquals(ModelGatewayException.ErrorType.UNAVAILABLE, ex.getErrorType(),
                        "errorType 应为 UNAVAILABLE（5xx 服务端错误）"),
                () -> assertNotNull(ex.getMessage(), "异常 message 不应为 null"),
                () -> assertTrue(ex.getMessage().contains("503"),
                        "异常 message 应包含 HTTP 状态码 503"));
    }

    @Test
    void server_500_throws_UNAVAILABLE() {
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(500)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"internal server error\"}")));

        ModelGatewayException ex = assertThrows(ModelGatewayException.class,
                () -> openAiClient.chatOnce("sys", "user"));

        assertEquals(ModelGatewayException.ErrorType.UNAVAILABLE, ex.getErrorType(),
                "500 Internal Server Error 应分类为 UNAVAILABLE");
    }

    // ===================================================================
    // (d) 200 但 body 不可解析：choices[0].message.content 为空 → UNPARSEABLE
    // ===================================================================

    @Test
    void response_200_with_empty_message_content_throws_UNPARSEABLE() {
        // 合法 JSON，但 choices[0].message.content 缺失 → firstContent() 返回 null
        // → chatOnce() 显式抛 UNPARSEABLE（不是依赖反序列化失败）
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"id\":\"chatcmpl-test-002\","
                                + "\"model\":\"gpt-test-model\","
                                + "\"choices\":[{\"index\":0,\"message\":{}}],"
                                + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":0,\"total_tokens\":1}}")));

        ModelGatewayException ex = assertThrows(ModelGatewayException.class,
                () -> openAiClient.chatOnce("sys", "user"),
                "200 + 缺 content 字段应抛 ModelGatewayException");

        assertAll("200 缺 content → UNPARSEABLE 异常分类",
                () -> assertEquals(ModelGatewayException.ErrorType.UNPARSEABLE, ex.getErrorType(),
                        "errorType 应为 UNPARSEABLE（content 缺失）"),
                () -> assertNotNull(ex.getMessage(), "异常 message 不应为 null"),
                () -> assertTrue(ex.getMessage().contains("content") || ex.getMessage().contains("为空"),
                        "异常 message 应说明 content 字段为空或缺失"));
    }

    @Test
    void response_200_with_empty_choices_array_throws_UNPARSEABLE() {
        // 合法 JSON，但 choices 为空数组 → firstContent() 返回 null → UNPARSEABLE
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"id\":\"chatcmpl-test-003\","
                                + "\"model\":\"gpt-test-model\","
                                + "\"choices\":[],"
                                + "\"usage\":{}}")));

        ModelGatewayException ex = assertThrows(ModelGatewayException.class,
                () -> openAiClient.chatOnce("sys", "user"));

        assertEquals(ModelGatewayException.ErrorType.UNPARSEABLE, ex.getErrorType(),
                "choices 为空数组应分类为 UNPARSEABLE");
    }

    // ===================================================================
    // helpers
    // ===================================================================

    /**
     * 构造 {@link HttpModelGateway} + 真实 {@link JdbcTemplate}（指向 {@code @TempDir} SQLite），
     * 用于合法 200 用例的 audit_log +1 断言。手动执行 schema.sql 建表，避免依赖 @SpringBootTest。
     */
    private HttpModelGateway buildHttpModelGateway() throws Exception {
        Path dbPath = tempDir.resolve("test-audit.db");
        Path schemaPath = locateSchemaSql();
        try (Connection conn = openSqliteConnection(dbPath);
             Statement st = conn.createStatement()) {
            String schema = Files.readString(schemaPath);
            // schema 含多条 CREATE TABLE / INDEX 语句；SQLite 一次只能执行一条，需拆分
            for (String stmt : schema.split(";")) {
                String trimmed = stmt.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("--")) continue;
                st.execute(trimmed);
            }
        }
        DataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + dbPath.toString());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        ModelGatewayAudit audit = new ModelGatewayAudit(jdbc, objectMapper);
        return new HttpModelGateway(openAiClient, objectMapper, audit);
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
        try {
            Connection conn = openSqliteConnection(tempDir.resolve("test-audit.db"));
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> latestAuditLogRow() {
        try {
            Connection conn = openSqliteConnection(tempDir.resolve("test-audit.db"));
            try (Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery(
                         "SELECT step, worker, event_id, algorithm_id, operator_role, occurred_at "
                                 + "FROM audit_log ORDER BY id DESC LIMIT 1")) {
                assertTrue(rs.next(), "audit_log 应至少有一行");
                java.util.LinkedHashMap<String, Object> row = new java.util.LinkedHashMap<>();
                row.put("step", rs.getString("step"));
                row.put("worker", rs.getString("worker"));
                row.put("event_id", rs.getString("event_id"));
                row.put("algorithm_id", rs.getString("algorithm_id"));
                row.put("operator_role", rs.getString("operator_role"));
                row.put("occurred_at", rs.getString("occurred_at"));
                return row;
            } finally {
                conn.close();
            }
        } catch (Exception e) {
            throw new IllegalStateException("查询最新 audit_log 行失败：" + e.getMessage(), e);
        }
    }

    private Event sampleEvent() {
        return new Event(
                "evt-test-001",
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
