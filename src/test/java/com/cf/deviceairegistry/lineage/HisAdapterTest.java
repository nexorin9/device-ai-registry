package com.cf.deviceairegistry.lineage;

import com.cf.deviceairegistry.config.ApplicationProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HisAdapter 替身测试 —— Phase 4 M10 lineage 适配器验收。
 *
 * <p>用 WireMock 3.5.4（{@code pom.xml} 已引入）模拟 HIS EMR 内部网，验证三件：
 * <ol>
 *   <li><strong>200 OK</strong>：返 3 条脱敏 Exam → 全部字段映射正确、Authorization 头已附</li>
 *   <li><strong>5xx / 超时</strong>：返 503 → 适配器降级为空列表、不抛异常</li>
 *   <li><strong>不可达</strong>：mock 关闭后调 → 适配器仍降级为空列表、不抛异常</li>
 * </ol>
 *
 * <p>替身契约：与 {@code scripts/his-mock.py}（Flask mock）一致；WireMock 用来
 * mvn test 自动化，Flask mock 用来开发者本地端到端集成（{@code scripts/run-lineage-demo.sh}）。</p>
 */
class HisAdapterTest {

    private static final int MOCK_PORT = 18180;
    private WireMockServer wireMock;
    private HisAdapter adapter;

    @BeforeEach
    void setUp() {
        wireMock = new WireMockServer(MOCK_PORT);
        wireMock.start();

        ApplicationProperties props = new ApplicationProperties();
        ApplicationProperties.His his = new ApplicationProperties.His();
        his.setBaseUrl("http://127.0.0.1:" + MOCK_PORT);
        his.setToken("test-his-token");
        his.setTimeoutMs(2000);  // 测试用 2s 超时（默认 5s 太长）
        props.setHis(his);

        adapter = new HisAdapter(props, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        if (wireMock != null) {
            wireMock.stop();
        }
    }

    @Test
    @DisplayName("用例 1 — 200 OK 返 3 条脱敏 Exam，字段映射正确，Authorization 头已附")
    void testFetchExams_200OK_returnsDesensitizedRecords() {
        wireMock.stubFor(get(urlPathEqualTo("/api/emr/exam/list"))
                .withQueryParam("algorithm_id", equalTo("algo-ct-lung-nodule-v2"))
                .withHeader("Authorization", equalTo("Bearer test-his-token"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(HIS_OK_BODY)));

        List<HisAdapter.Exam> exams = adapter.fetchExams(
                "algo-ct-lung-nodule-v2", null, null);

        assertAll("200 OK 返 3 条脱敏 Exam",
                () -> assertNotNull(exams, "不应返回 null（应降级为空列表）"),
                () -> assertEquals(2, exams.size(), "应只返 algorithm_id=lung 的 2 条"),
                () -> assertEquals("exam-ct-lung-2026-0001", exams.get(0).getExam_id()),
                () -> assertEquals("CT-CT01-A100", exams.get(0).getDevice_master_key()),
                () -> assertEquals(Boolean.TRUE, exams.get(0).getAi_reconstruct_flag()),
                () -> assertNotNull(exams.get(0).getPerformed_at(), "performed_at 必填")
        );

        wireMock.verify(1, getRequestedFor(urlPathEqualTo("/api/emr/exam/list"))
                .withHeader("Authorization", equalTo("Bearer test-his-token")));
    }

    @Test
    @DisplayName("用例 2 — 5xx 503 降级为空列表，不抛异常")
    void testFetchExams_5xx_returnsEmpty() {
        wireMock.stubFor(get(urlPathEqualTo("/api/emr/exam/list"))
                .willReturn(aResponse()
                        .withStatus(503)
                        .withBody("{\"error\":\"upstream busy\"}")));

        List<HisAdapter.Exam> exams = adapter.fetchExams(
                "algo-ct-lung-nodule-v2", null, null);

        assertAll("5xx 503 降级为空列表",
                () -> assertNotNull(exams, "5xx 不应抛 NPE"),
                () -> assertTrue(exams.isEmpty(), "5xx 应返空列表")
        );
    }

    @Test
    @DisplayName("用例 3 — 不可达（mock 关闭）降级为空列表，不抛异常")
    void testFetchExams_unreachable_returnsEmpty() {
        // tearDown 之前关掉 wireMock → adapter.fetchExams 必然不可达
        wireMock.stop();
        List<HisAdapter.Exam> exams = adapter.fetchExams(
                "algo-ct-lung-nodule-v2",
                LocalDate.of(2026, 9, 1),
                LocalDate.of(2026, 9, 30));
        assertAll("不可达降级为空列表",
                () -> assertNotNull(exams),
                () -> assertTrue(exams.isEmpty(), "连接失败应返空列表")
        );
    }

    private static final String HIS_OK_BODY =
            "[\n" +
            "  {\"exam_id\":\"exam-ct-lung-2026-0001\",\"report_id\":\"rep-ct-lung-2026-0001\",\n" +
            "   \"device_master_key\":\"CT-CT01-A100\",\"performed_at\":\"2026-09-25T08:32:11+08:00\",\n" +
            "   \"ai_reconstruct_flag\":true},\n" +
            "  {\"exam_id\":\"exam-ct-lung-2026-0002\",\"report_id\":\"rep-ct-lung-2026-0002\",\n" +
            "   \"device_master_key\":\"CT-CT01-A100\",\"performed_at\":\"2026-09-26T10:14:50+08:00\",\n" +
            "   \"ai_reconstruct_flag\":true},\n" +
            "  {\"exam_id\":\"exam-ct-coronary-2026-0007\",\"report_id\":\"rep-ct-coronary-2026-0007\",\n" +
            "   \"device_master_key\":\"CT-CT02-A200\",\"performed_at\":\"2026-09-28T15:01:22+08:00\",\n" +
            "   \"ai_reconstruct_flag\":false}\n" +
            "]";
}
