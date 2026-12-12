package com.cf.deviceairegistry.lineage;

import com.cf.deviceairegistry.config.ApplicationProperties;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;

/**
 * M10 lineage —— PACS 检查（study）适配器（读 lineage 源数据）。
 *
 * <p>本类从医院 PACS 系统的 DICOMweb QIDO-RS 接口拉取由 AI 算法辅助的检查记录，
 * 作为 M10 lineage 报告"实际使用过这个算法版本的设备/检查"的另一条真实证据
 * （影像类与 HIS EMR 类互为补充：CT/MR 多走 PACS，DR/钼靶/超声多走 HIS）。</p>
 *
 * <h3>接口契约</h3>
 * <ul>
 *   <li>HTTP 方法：GET（DICOMweb QIDO-RS 风格）</li>
 *   <li>URL：{@code {baseUrl}/api/study/list?algorithm_id=&since=&until=}
 *       （注：本接口为简化定制版，<strong>不是</strong> 完整 DICOMweb；完整
 *       DICOMweb 会用 {@code /studies?00100010=...}，但医院内部网通常用简化
 *       形式方便防火墙过审；本类按简化契约对接）</li>
 *   <li>认证：Header {@code Authorization: Bearer {PACS_TOKEN}}</li>
 *   <li>超时：{@code ${app.pacs.timeout-ms}}（默认 5000ms），同 HIS adapter</li>
 *   <li>返回：{@code [{"study_id","study_uid","device_master_key","performed_at"}]}
 *       —— 本类反序列化成 {@code List<Study>}</li>
 * </ul>
 *
 * <h3>替身（Phase 4 本地集成）</h3>
 * <ul>
 *   <li>{@code PACS_BASE_URL=http://127.0.0.1:8081}：WireMock（{@code PacsAdapterTest} 起本地服务器返脱敏 Study）</li>
 *   <li>生产环境：将 {@code PACS_BASE_URL} 与 {@code PACS_TOKEN} 设为真实 PACS 内网地址 + 凭据
 *       （凭据从环境变量读取）</li>
 * </ul>
 *
 * <h3>失败语义</h3>
 * <p>同 {@link HisAdapter}：所有失败路径返回空列表 + WARN，lineage 构建器降级为
 * "该算法无 PACS 证据"，仍可继续走 HIS / ai_meta 路径；<strong>不抛异常</strong>。</p>
 */
@Component
public class PacsAdapter {

    private static final Logger log = LoggerFactory.getLogger(PacsAdapter.class);

    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final Duration timeout;
    private final String baseUrl;
    private final String token;

    public PacsAdapter(ApplicationProperties props, ObjectMapper objectMapper) {
        ApplicationProperties.Pacs cfg = props.getPacs();
        this.baseUrl = cfg.getBaseUrl();
        this.token = cfg.getToken();
        this.timeout = Duration.ofMillis(cfg.getTimeoutMs());
        this.objectMapper = objectMapper;
        this.webClient = WebClient.builder()
                .baseUrl(baseUrl)
                .build();
        log.info("PacsAdapter 初始化完成：baseUrl={} timeoutMs={}", baseUrl, cfg.getTimeoutMs());
    }

    /**
     * 按算法 ID 与时间窗拉取 PACS study 清单。
     *
     * @param algorithmId 算法 ID（{@code null} 或空串视作未指定 → 全量）
     * @param since       起始日期（{@code null} 视作不限）
     * @param until       截止日期（{@code null} 视作不限）
     * @return 脱敏 study 清单；任何失败均返回空列表
     */
    public List<Study> fetchStudies(String algorithmId, LocalDate since, LocalDate until) {
        if (baseUrl == null || baseUrl.isBlank()) {
            log.warn("PacsAdapter 未配置 baseUrl，跳过 fetchStudies（algorithmId={}）", algorithmId);
            return Collections.emptyList();
        }
        try {
            String json = webClient.get()
                    .uri(uriBuilder -> {
                        uriBuilder.path("/api/study/list");
                        if (algorithmId != null && !algorithmId.isBlank()) {
                            uriBuilder.queryParam("algorithm_id", algorithmId);
                        }
                        if (since != null) {
                            uriBuilder.queryParam("since", since.toString());
                        }
                        if (until != null) {
                            uriBuilder.queryParam("until", until.toString());
                        }
                        return uriBuilder.build();
                    })
                    .header("Authorization", "Bearer " + token)
                    .retrieve()
                    .bodyToMono(String.class)
                    .timeout(timeout)
                    .onErrorResume(err -> {
                        log.warn("PacsAdapter fetchStudies 失败（algorithmId={}）：{} — 返回空列表",
                                algorithmId, err.toString());
                        return reactor.core.publisher.Mono.just("[]");
                    })
                    .block(timeout.plusSeconds(2));
            return parseStudies(json);
        } catch (WebClientResponseException wcre) {
            log.warn("PacsAdapter fetchStudies HTTP 异常（algorithmId={} status={}）：{}",
                    algorithmId, wcre.getStatusCode(), wcre.getMessage());
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("PacsAdapter fetchStudies 调用层异常（algorithmId={}）：{} — 返回空列表",
                    algorithmId, e.toString());
            return Collections.emptyList();
        }
    }

    private List<Study> parseStudies(String json) {
        if (json == null || json.isBlank() || "[]".equals(json.trim())) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<Study>>() {});
        } catch (Exception e) {
            log.warn("PacsAdapter 解析 study 列表失败：{} — 返回空列表（json 前 80 字符={}）",
                    e.toString(), json.length() > 80 ? json.substring(0, 80) + "..." : json);
            return Collections.emptyList();
        }
    }

    /** DICOMweb study 脱敏记录。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Study {
        private String study_id;
        private String study_uid;
        private String device_master_key;
        private String performed_at;

        public Study() {}

        public String getStudy_id() { return study_id; }
        public void setStudy_id(String study_id) { this.study_id = study_id; }
        public String getStudy_uid() { return study_uid; }
        public void setStudy_uid(String study_uid) { this.study_uid = study_uid; }
        public String getDevice_master_key() { return device_master_key; }
        public void setDevice_master_key(String device_master_key) { this.device_master_key = device_master_key; }
        public String getPerformed_at() { return performed_at; }
        public void setPerformed_at(String performed_at) { this.performed_at = performed_at; }
    }

    /** 暴露给测试 / 调试。 */
    public String currentBaseUrl() { return baseUrl; }
    /** 暴露给测试 / 调试。 */
    public Duration currentTimeout() { return timeout; }
}
