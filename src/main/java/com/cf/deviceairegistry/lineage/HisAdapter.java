package com.cf.deviceairegistry.lineage;

import com.cf.deviceairegistry.config.ApplicationProperties;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.handler.timeout.ReadTimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeoutException;

/**
 * M10 lineage —— HIS EMR 检查清单适配器（读 lineage 源数据）。
 *
 * <p>本类从医院 HIS EMR 系统的检查清单接口拉取由 AI 算法参与的检查（exam）记录，
 * 作为 M10 lineage 报告"实际使用过这个算法版本的设备/检查"的真实证据。
 * 路径上每行（{@link Exam}）最终在 M10 lineage DAG 里作为"算法版本 → 设备 →
 * 检查"链的下游端点，参与联通分量与影响面分析。</p>
 *
 * <h3>接口契约</h3>
 * <ul>
 *   <li>HTTP 方法：GET</li>
 *   <li>URL：{@code {baseUrl}/api/emr/exam/list?algorithm_id=&since=&until=}</li>
 *   <li>认证：Header {@code Authorization: Bearer {HIS_TOKEN}}</li>
 *   <li>超时：{@code ${app.his.timeout-ms}}（默认 5000ms），通过 WebClient builder responseTimeout
 *       强制生效；超时不影响其它流程（{@link #fetchExams} 返回 {@link Collections#emptyList()}，
 *       调用方可继续推进 / 标 partial lineage）</li>
 *   <li>返回：{@code [{"exam_id","report_id","device_master_key","performed_at","ai_reconstruct_flag"}]}
 *       —— 本类用 {@link ObjectMapper} 反序列化成 {@code List<Exam>}</li>
 * </ul>
 *
 * <h3>替身（Phase 4 本地集成）</h3>
 * <ul>
 *   <li>{@code HIS_BASE_URL=http://127.0.0.1:5000}：{@code scripts/his-mock.py}（Flask mock，返 3 条脱敏 Exam）</li>
 *   <li>生产环境：将 {@code HIS_BASE_URL} 与 {@code HIS_TOKEN} 设为真实 HIS 内网地址 + 凭据
 *       （<strong>凭据从环境变量读取，本类代码中不出现任何默认凭据</strong>）</li>
 * </ul>
 *
 * <h3>失败语义</h3>
 * <ul>
 *   <li>4xx / 5xx：{@link WebClientResponseException} → 记 WARN，返回空列表（不抛），
 *       lineage 构建器降级为"该算法无 HIS 检查证据"，仍可继续走 PACS 检查路径</li>
 *   <li>超时（{@link ReadTimeoutException} / {@link TimeoutException}）：记 WARN，返回空列表</li>
 *   <li>不可达（connect refused / 解析异常）：记 WARN，返回空列表</li>
 *   <li>返回体不是 JSON 数组：记 WARN，返回空列表（不抛）</li>
 * </ul>
 *
 * <h3>线程安全</h3>
 * <p>{@link WebClient} 本身线程安全；本类无状态，Spring 单例即可。</p>
 */
@Component
public class HisAdapter {

    private static final Logger log = LoggerFactory.getLogger(HisAdapter.class);

    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final Duration timeout;
    private final String baseUrl;
    private final String token;

    public HisAdapter(ApplicationProperties props, ObjectMapper objectMapper) {
        ApplicationProperties.His cfg = props.getHis();
        this.baseUrl = cfg.getBaseUrl();
        this.token = cfg.getToken();
        this.timeout = Duration.ofMillis(cfg.getTimeoutMs());
        this.objectMapper = objectMapper;
        this.webClient = WebClient.builder()
                .baseUrl(baseUrl)
                .build();
        log.info("HisAdapter 初始化完成：baseUrl={} timeoutMs={}", baseUrl, cfg.getTimeoutMs());
    }

    /**
     * 按算法 ID 与时间窗拉取 HIS EMR 检查清单。
     *
     * <p>本方法对所有失败路径<strong>不抛异常</strong>，统一返回空列表并记 WARN；
     * 失败详情由调用方从日志/审计侧查询。语义契约："不阻塞 lineage 构建"——HIS
     * 拉不到的部分由 PACS adapter 与 ai_meta 表覆盖，lineage 报告标 partial。</p>
     *
     * @param algorithmId 厂商推送的算法 ID（必传，传 {@code null} 或空串视作未指定 → 全量）
     * @param since       起始日期（{@code null} 视作不限）
     * @param until       截止日期（{@code null} 视作不限）
     * @return 脱敏检查清单；任何失败（超时 / 不可达 / 4xx / 5xx / 解析失败）均返回空列表
     */
    public List<Exam> fetchExams(String algorithmId, LocalDate since, LocalDate until) {
        if (baseUrl == null || baseUrl.isBlank()) {
            log.warn("HisAdapter 未配置 baseUrl，跳过 fetchExams（algorithmId={}）", algorithmId);
            return Collections.emptyList();
        }
        try {
            String json = webClient.get()
                    .uri(uriBuilder -> {
                        uriBuilder.path("/api/emr/exam/list");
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
                        log.warn("HisAdapter fetchExams 失败（algorithmId={}）：{} — 返回空列表",
                                algorithmId, err.toString());
                        return reactor.core.publisher.Mono.just("[]");
                    })
                    .block(timeout.plusSeconds(2));
            return parseExams(json);
        } catch (WebClientResponseException wcre) {
            log.warn("HisAdapter fetchExams HTTP 异常（algorithmId={} status={}）：{}",
                    algorithmId, wcre.getStatusCode(), wcre.getMessage());
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("HisAdapter fetchExams 调用层异常（algorithmId={}）：{} — 返回空列表",
                    algorithmId, e.toString());
            return Collections.emptyList();
        }
    }

    /**
     * 把原始 JSON 字符串反序列化成 {@code List<Exam>}。
     *
     * <p>对"不是 JSON 数组"或字段缺失的脏数据：记 WARN 并返回空列表，<strong>不抛</strong>。
     * 这一策略保证 lineage 构建器拿到的永远是 {@code List<Exam>}，避免上游一堆 try-catch。</p>
     */
    private List<Exam> parseExams(String json) {
        if (json == null || json.isBlank() || "[]".equals(json.trim())) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<Exam>>() {});
        } catch (Exception e) {
            log.warn("HisAdapter 解析 exam 列表失败：{} — 返回空列表（json 前 80 字符={}）",
                    e.toString(), json.length() > 80 ? json.substring(0, 80) + "..." : json);
            return Collections.emptyList();
        }
    }

    /** 检查脱敏记录（仅字段含义，不含任何真实患者标识）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Exam {
        private String exam_id;
        private String report_id;
        private String device_master_key;
        private String performed_at;
        private Boolean ai_reconstruct_flag;

        public Exam() {}

        public String getExam_id() { return exam_id; }
        public void setExam_id(String exam_id) { this.exam_id = exam_id; }
        public String getReport_id() { return report_id; }
        public void setReport_id(String report_id) { this.report_id = report_id; }
        public String getDevice_master_key() { return device_master_key; }
        public void setDevice_master_key(String device_master_key) { this.device_master_key = device_master_key; }
        public String getPerformed_at() { return performed_at; }
        public void setPerformed_at(String performed_at) { this.performed_at = performed_at; }
        public Boolean getAi_reconstruct_flag() { return ai_reconstruct_flag; }
        public void setAi_reconstruct_flag(Boolean ai_reconstruct_flag) { this.ai_reconstruct_flag = ai_reconstruct_flag; }
    }

    /** 暴露给测试 / 调试。 */
    public String currentBaseUrl() { return baseUrl; }
    /** 暴露给测试 / 调试。 */
    public Duration currentTimeout() { return timeout; }
}
