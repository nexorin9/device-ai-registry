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
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PacsAdapter 替身测试 —— Phase 4 M10 lineage 适配器验收。
 *
 * <p>用 WireMock 3.5.4 模拟 PACS QIDO-RS 接口，验证三件：
 * <ol>
 *   <li><strong>200 OK</strong>：返 2 条脱敏 Study → DICOMweb 字段映射正确</li>
 *   <li><strong>5xx / 超时</strong>：返 504 → 适配器降级为空列表、不抛异常</li>
 *   <li><strong>不可达</strong>：mock 关闭后调 → 适配器仍降级为空列表、不抛异常</li>
 * </ol>
 *
 * <p>生产环境 PACS_BASE_URL 应指向真实 PACS 内网（凭据从环境变量读取）。</p>
 */
class PacsAdapterTest {

    private static final int MOCK_PORT = 18181;
    private WireMockServer wireMock;
    private PacsAdapter adapter;

    @BeforeEach
    void setUp() {
        wireMock = new WireMockServer(MOCK_PORT);
        wireMock.start();

        ApplicationProperties props = new ApplicationProperties();
        ApplicationProperties.Pacs pacs = new ApplicationProperties.Pacs();
        pacs.setBaseUrl("http://127.0.0.1:" + MOCK_PORT);
        pacs.setToken("test-pacs-token");
        pacs.setTimeoutMs(2000);
        props.setPacs(pacs);

        adapter = new PacsAdapter(props, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        if (wireMock != null) {
            wireMock.stop();
        }
    }

    @Test
    @DisplayName("用例 1 — 200 OK 返 2 条脱敏 Study，study_uid/device_master_key 映射正确")
    void testFetchStudies_200OK_returnsDesensitizedRecords() {
        wireMock.stubFor(get(urlPathEqualTo("/api/study/list"))
                .withQueryParam("algorithm_id", equalTo("algo-ct-lung-nodule-v2"))
                .withHeader("Authorization", equalTo("Bearer test-pacs-token"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(PACS_OK_BODY)));

        List<PacsAdapter.Study> studies = adapter.fetchStudies(
                "algo-ct-lung-nodule-v2",
                LocalDate.of(2026, 9, 1),
                LocalDate.of(2026, 9, 30));

        assertAll("200 OK 返 2 条脱敏 Study",
                () -> assertNotNull(studies, "不应返回 null"),
                () -> assertEquals(2, studies.size(), "应只返 lung 算法的 2 条"),
                () -> assertEquals("st-ct-lung-2026-0001", studies.get(0).getStudy_id()),
                () -> assertEquals("1.2.826.0.1.3680043.10.2026.0001", studies.get(0).getStudy_uid()),
                () -> assertEquals("CT-CT01-A100", studies.get(0).getDevice_master_key()),
                () -> assertNotNull(studies.get(0).getPerformed_at())
        );

        wireMock.verify(1, getRequestedFor(urlPathEqualTo("/api/study/list"))
                .withHeader("Authorization", equalTo("Bearer test-pacs-token")));
    }

    @Test
    @DisplayName("用例 2 — 5xx 504 降级为空列表，不抛异常")
    void testFetchStudies_5xx_returnsEmpty() {
        wireMock.stubFor(get(urlPathEqualTo("/api/study/list"))
                .willReturn(aResponse()
                        .withStatus(504)
                        .withBody("Gateway Timeout")));

        List<PacsAdapter.Study> studies = adapter.fetchStudies(
                "algo-ct-lung-nodule-v2", null, null);

        assertAll("5xx 504 降级为空列表",
                () -> assertNotNull(studies),
                () -> assertTrue(studies.isEmpty(), "5xx 应返空列表")
        );
    }

    @Test
    @DisplayName("用例 3 — 不可达（mock 关闭）降级为空列表，不抛异常")
    void testFetchStudies_unreachable_returnsEmpty() {
        wireMock.stop();
        List<PacsAdapter.Study> studies = adapter.fetchStudies(
                "algo-ct-lung-nodule-v2", null, null);
        assertAll("不可达降级为空列表",
                () -> assertNotNull(studies),
                () -> assertTrue(studies.isEmpty(), "连接失败应返空列表")
        );
    }

    private static final String PACS_OK_BODY =
            "[\n" +
            "  {\"study_id\":\"st-ct-lung-2026-0001\",\n" +
            "   \"study_uid\":\"1.2.826.0.1.3680043.10.2026.0001\",\n" +
            "   \"device_master_key\":\"CT-CT01-A100\",\n" +
            "   \"performed_at\":\"2026-09-25T08:32:11+08:00\"},\n" +
            "  {\"study_id\":\"st-ct-lung-2026-0002\",\n" +
            "   \"study_uid\":\"1.2.826.0.1.3680043.10.2026.0002\",\n" +
            "   \"device_master_key\":\"CT-CT01-A100\",\n" +
            "   \"performed_at\":\"2026-09-26T10:14:50+08:00\"}\n" +
            "]";
}
