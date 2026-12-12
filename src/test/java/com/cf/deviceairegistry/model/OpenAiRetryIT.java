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
import org.junit.jupiter.api.DisplayName;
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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.exactly;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M3 ModelGateway 重试覆盖集成测试（Task 33）—— WireMock 序列响应 + 真实 audit_log 验证。
 *
 * <p>覆盖：</p>
 * <ol>
 *   <li><b>5xx→200 重试成功</b>：第 1 次返回 503，第 2 次返回合法 200 → chatOnce 经 2 次尝试后成功；
 *       HttpModelGateway.explainDiff 返回 source=MODEL；audit_log 中 model_unreachable 行数=0
 *       （未触发降级）。WireMock verify 端点被调用 2 次。</li>
 *   <li><b>3 次连续 5xx 降级</b>：3 次都返回 503 → 1 次首发 + 2 次重试都用完，最后抛
 *       ModelGatewayException ErrorType=UNAVAILABLE；HttpModelGateway.explainDiff catch 后
 *       返回 source=FALLBACK_RULE 的降级实例；audit_log 中 model_unreachable=true 行=1。
 *       WireMock verify 端点被调用 3 次。</li>
 * </ol>
 *
 * <p>本测试**不**走 {@code @SpringBootTest}，避免 Bootstrap 启动期对占位凭据的 fail-fast 检查；
 * 改用直接构造 + WireMock dynamic port + {@code @TempDir} SQLite + 手动建表（audit_log）。</p>
 *
 * <p>重试参数：1s/2s 指数退避（{@code BASE_BACKOFF_MS << (attempt-1)}）。Case A 整体约 1s；
 * Case B 整体约 1s + 2s = 3s（重试 sleep 在主线程上同步阻塞）。</p>
 */
@DisplayName("M3 OpenAiClient 重试覆盖 —— 5xx→200 重试成功 / 3x 5xx 降级")
class OpenAiRetryIT {

    private static WireMockServer wireMockServer;
    private static int wireMockPort;
    /** 客户端超时：与生产配置对齐 1500ms，但留够 WireMock 200 响应解析时间。 */
    private static final long CLIENT_TIMEOUT_MS = 1500L;

    @TempDir
    Path tempDir;

    private ObjectMapper objectMapper;
    private OpenAiClient openAiClient;
    private JdbcTemplate jdbc;
    private HttpModelGateway gateway;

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
    void setUp() throws Exception {
        wireMockServer.resetAll();
        objectMapper = new ObjectMapper();
        openAiClient = new OpenAiClient(
                "http://localhost:" + wireMockPort,
                "test-openai-retry-key",
                "gpt-retry-test-model",
                CLIENT_TIMEOUT_MS,
                objectMapper);
        jdbc = buildJdbcForTempDir();
        ModelGatewayAudit audit = new ModelGatewayAudit(jdbc, objectMapper);
        gateway = new HttpModelGateway(openAiClient, objectMapper, audit);
    }

    // ===================================================================
    // Case A: 5xx→200 重试成功
    // ===================================================================

    @Test
    void retry_succeeds_after_first_503_then_200() throws Exception {
        // 序列：第 1 次 503 → 第 2 次合法 200
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("retry-success")
                .whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
                .willReturn(aResponse()
                        .withStatus(503)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"upstream temporarily unavailable\"}"))
                .willSetStateTo("second-call"));
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("retry-success")
                .whenScenarioStateIs("second-call")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(legalChatResponseBody(
                                "{\"why\":\"增加输入图像分辨率，减少误检\",\""
                                        + "\"improvement\":\"建议信息科复核推理延迟变化\",\""
                                        + "\"suspicious_score\":0.35}"))));

        // 调用前：audit_log 应为空
        long modelUnreachableBefore = countModelUnreachableRows();

        // 1) 直接调 OpenAiClient：重试后应成功
        String content = openAiClient.chatOnce("sys", "user");
        assertNotNull(content, "重试成功后 chatOnce 应返回非空 content");
        assertFalse(content.isBlank(), "重试成功后 chatOnce 返回的 content 不应为空白");

        // 2) 走完整 HttpModelGateway.explainDiff：source 应为 MODEL（未触发降级）
        Event sample = sampleEvent();
        DiffExplanation explained = gateway.explainDiff(sample);
        assertNotNull(explained);
        assertEquals(DiffExplanation.SOURCE_MODEL, explained.source(),
                "重试成功路径下 explainDiff 返回的实例 source=MODEL（未触发降级）");
        assertFalse(explained.isFallback(), "重试成功路径下 explainDiff 不应是降级实例");

        // 3) audit_log 断言：model_unreachable 行数应保持 0（未走降级路径）
        long modelUnreachableAfter = countModelUnreachableRows();
        assertEquals(modelUnreachableBefore, modelUnreachableAfter,
                "重试成功后 audit_log 中 model_unreachable 行数应保持不变（未触发降级）");

        // 4) WireMock 验证：端点共被调用 2 次（首发 + 1 次重试）
        wireMockServer.verify(exactly(2), postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    // ===================================================================
    // Case B: 3 次连续 5xx → 用完重试 → 降级
    // ===================================================================

    @Test
    void three_consecutive_5xx_exhausts_retry_and_degrades() throws Exception {
        // 3 次都返 503：用场景机制依次 503→503→503
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("retry-exhaust")
                .whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
                .willReturn(aResponse()
                        .withStatus(503)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"upstream-1\"}"))
                .willSetStateTo("second-call"));
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("retry-exhaust")
                .whenScenarioStateIs("second-call")
                .willReturn(aResponse()
                        .withStatus(503)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"upstream-2\"}"))
                .willSetStateTo("third-call"));
        wireMockServer.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .inScenario("retry-exhaust")
                .whenScenarioStateIs("third-call")
                .willReturn(aResponse()
                        .withStatus(503)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":\"upstream-3\"}")));

        // 调用前：audit_log 应为空
        long modelUnreachableBefore = countModelUnreachableRows();

        // 1) 直接调 OpenAiClient：3 次 5xx 后应抛 UNAVAILABLE
        ModelGatewayException ex = assertThrows(ModelGatewayException.class,
                () -> openAiClient.chatOnce("sys", "user"),
                "3 次连续 5xx 后 chatOnce 应抛 ModelGatewayException");
        assertAll("3 次 5xx 后异常分类",
                () -> assertEquals(ModelGatewayException.ErrorType.UNAVAILABLE, ex.getErrorType(),
                        "errorType 应为 UNAVAILABLE（3 次 5xx 后重试耗尽）"),
                () -> assertNotNull(ex.getMessage()),
                () -> assertTrue(ex.getMessage().contains("503"),
                        "异常 message 应包含最后一次的 HTTP 状态码 503"));

        // 2) 走完整 HttpModelGateway.explainDiff：catch 后应返回 FALLBACK_RULE 降级实例
        Event sample = sampleEvent();
        DiffExplanation explained = gateway.explainDiff(sample);
        assertNotNull(explained, "降级路径下 explainDiff 不应返回 null");
        assertTrue(explained.isFallback(), "3 次 5xx 后 explainDiff 应返回降级实例");
        assertEquals(DiffExplanation.SOURCE_FALLBACK_RULE, explained.source(),
                "降级路径下 explainDiff 返回的实例 source=FALLBACK_RULE");

        // 3) audit_log 断言：model_unreachable=true 行应新增 1
        long modelUnreachableAfter = countModelUnreachableRows();
        assertEquals(modelUnreachableBefore + 1, modelUnreachableAfter,
                "降级后 audit_log 中 model_unreachable=true 行数应 +1");

        // 4) WireMock 验证：端点共被调用 3 次（首发 + 2 次重试）
        wireMockServer.verify(exactly(3), postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    // ===================================================================
    // helpers
    // ===================================================================

    /**
     * 构造 WireMock OpenAI-compatible /v1/chat/completions 合法响应 body。
     */
    private String legalChatResponseBody(String modelContent) throws Exception {
        return "{\"id\":\"chatcmpl-retry-test\","
                + "\"model\":\"gpt-retry-test-model\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":"
                + objectMapper.writeValueAsString(modelContent)
                + "},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":42,\"completion_tokens\":18,\"total_tokens\":60}}";
    }

    /**
     * 构造 JdbcTemplate 指向 @TempDir SQLite + 手动执行 schema.sql 建表。
     * 与 OpenAiClientTest 模式一致。
     */
    private JdbcTemplate buildJdbcForTempDir() throws Exception {
        Path dbPath = tempDir.resolve("test-retry-audit.db");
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
        DataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + dbPath.toString());
        return new JdbcTemplate(ds);
    }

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

    /**
     * 统计 audit_log 中 step='model_unreachable' 的行数。降级路径每次 +1。
     */
    private long countModelUnreachableRows() {
        try {
            Connection conn = openSqliteConnection(tempDir.resolve("test-retry-audit.db"));
            try (Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery(
                         "SELECT COUNT(*) FROM audit_log WHERE step = 'model_unreachable'")) {
                return rs.next() ? rs.getLong(1) : 0L;
            } finally {
                conn.close();
            }
        } catch (Exception e) {
            throw new IllegalStateException("统计 model_unreachable 行数失败：" + e.getMessage(), e);
        }
    }

    private Event sampleEvent() {
        return new Event(
                "evt-retry-001",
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
