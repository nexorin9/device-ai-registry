package com.cf.deviceairegistry.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

/**
 * OpenAI-compatible /v1/chat/completions 协议封装（仅 HTTP 客户端，不带业务语义）。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>组装 {@link ChatRequest} → POST {baseUrl}/v1/chat/completions</li>
 *   <li>加 {@code Authorization: Bearer ${OPENAI_API_KEY}} 头</li>
 *   <li>读取超时由 WebClient builder 的 responseTimeout 控制（值来自 {@code ${OPENAI_TIMEOUT}}）</li>
 *   <li>HTTP 错误 → 按状态码分类：
 *     <ul>
 *       <li>2xx → 反序列化为 {@link ChatResponse}；缺字段 → 抛 {@link ModelGatewayException} UNPARSEABLE</li>
 *       <li>5xx / 网络异常 → UNAVAILABLE</li>
 *       <li>timeout → TIMEOUT</li>
 *     </ul>
 *   </li>
 *   <li>返回的 {@link ChatResponse} 由业务层（{@code HttpModelGateway}）解析 content → {@link DiffExplanation}</li>
 * </ul>
 *
 * <p>本类**不**依赖 OpenAI 官方 SDK，**不**绑定任何特定厂商；只要服务端是 OpenAI-compatible
 * 协议（OpenAI / Azure OpenAI / vLLM / llama.cpp server / LocalAI 等）即可对接。</p>
 *
 * <p>凭据一律从环境变量读取（{@code OPENAI_BASE_URL} / {@code OPENAI_API_KEY}），
 * 启动时若 {@code ${OPENAI_API_KEY}} 为空，{@code webClient} 的请求会返回 401，
 * 业务层按 UNAVAILABLE 走降级 —— 不会因缺失凭据在启动期崩溃。</p>
 */
@Component
public class OpenAiClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiClient.class);

    private final WebClient webClient;
    private final String model;
    private final Duration timeout;
    private final String baseUrl;
    private final ObjectMapper objectMapper;

    public OpenAiClient(
            @Value("${app.openai.base-url}") String baseUrl,
            @Value("${app.openai.api-key}") String apiKey,
            @Value("${app.openai.model}") String model,
            @Value("${app.openai.timeout-ms}") long timeoutMs,
            ObjectMapper objectMapper) {
        this.model = model;
        this.timeout = Duration.ofMillis(timeoutMs);
        this.baseUrl = baseUrl;
        this.objectMapper = objectMapper;
        this.webClient = WebClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + (apiKey == null ? "" : apiKey))
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .codecs(c -> c.defaultCodecs().maxInMemorySize(1024 * 1024))
                .build();
        log.info("OpenAiClient 初始化完成：baseUrl={} model={} timeoutMs={}",
                baseUrl, model, timeoutMs);
    }

    /**
     * 最大重试次数（不算首次调用）。例如 MAX_RETRIES=2 表示：1 次首发 + 最多 2 次重试 = 3 次总尝试。
     * 2 次重试配 1s / 2s 指数退避，整体最长等待 3s + 3 次调用的 latency。
     */
    private static final int MAX_RETRIES = 2;
    /** 退避基数（毫秒）；第 n 次重试前 sleep BASE_BACKOFF_MS << (n-1)（1000ms / 2000ms）。 */
    private static final long BASE_BACKOFF_MS = 1000L;

    /**
     * 同步阻塞地调用一次 chat completions。带重试：5xx / timeout 触发最多 2 次重试（指数退避 1s/2s），
     * UNPARSEABLE / VALIDATION_FAILED / 4xx 不重试。
     *
     * @param system 系统 prompt（角色约束 + 输出 schema 提示）
     * @param user 用户问题
     * @return 模型答复的 content 文本（非空）
     * @throws ModelGatewayException 4 类错误之一；2 次重试后仍失败则抛最后一次异常（业务层走降级）
     */
    public String chatOnce(String system, String user) {
        ChatRequest request = ChatRequest.of(model,
                List.of(ChatMessage.system(system), ChatMessage.user(user)),
                0.1);
        ModelGatewayException lastEx = null;
        int totalAttempts = MAX_RETRIES + 1;
        for (int attempt = 1; attempt <= totalAttempts; attempt++) {
            try {
                String content = callOnce(request);
                if (attempt > 1) {
                    log.info("OpenAiClient 重试成功：attempt={}/{} content_len={}",
                            attempt, totalAttempts, content.length());
                }
                return content;
            } catch (ModelGatewayException e) {
                lastEx = e;
                if (!isRetryable(e)) {
                    // 不可重试：UNPARSEABLE / VALIDATION_FAILED / 4xx 立即抛
                    throw e;
                }
                if (attempt < totalAttempts) {
                    long backoff = BASE_BACKOFF_MS << (attempt - 1); // 1s, 2s
                    log.warn("OpenAiClient 调用失败（attempt={}/{} errorType={}）→ {}ms 后重试：{}",
                            attempt, totalAttempts, e.getErrorType(), backoff, e.getMessage());
                    try {
                        Thread.sleep(backoff);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new ModelGatewayException(
                                ModelGatewayException.ErrorType.UNAVAILABLE,
                                "OpenAiClient 重试被中断：" + ie.getMessage(), ie);
                    }
                }
            }
        }
        // 已用完所有重试次数：抛最后一次异常，调用方（HttpModelGateway）按 errorType 走降级
        log.error("OpenAiClient 重试 {} 次后仍失败：errorType={} msg={}",
                MAX_RETRIES, lastEx.getErrorType(), lastEx.getMessage());
        throw lastEx;
    }

    /**
     * 判读 ModelGatewayException 是否可重试：
     * UNAVAILABLE（5xx / 网络不可达） + TIMEOUT 可重试；
     * UNPARSEABLE / VALIDATION_FAILED 不可重试（重试也不会变好，且浪费端点）。
     */
    private static boolean isRetryable(ModelGatewayException e) {
        return e.getErrorType() == ModelGatewayException.ErrorType.UNAVAILABLE
                || e.getErrorType() == ModelGatewayException.ErrorType.TIMEOUT;
    }

    /**
     * 单次调用：发出请求 + 解析响应 + 业务校验。失败统一抛 ModelGatewayException。
     */
    private String callOnce(ChatRequest request) {
        long start = System.currentTimeMillis();
        try {
            ChatResponse response = webClient.post()
                    .uri("/v1/chat/completions")
                    .bodyValue(request)
                    .retrieve()
                    .bodyToMono(ChatResponse.class)
                    .timeout(timeout)
                    .onErrorResume(this::classifyAndWrap)
                    .block(timeout.plusSeconds(2));
            long latency = System.currentTimeMillis() - start;
            if (response == null) {
                throw new ModelGatewayException(
                        ModelGatewayException.ErrorType.UNPARSEABLE,
                        "模型返回为空（latency=" + latency + "ms）");
            }
            String content = response.firstContent();
            if (content == null || content.isBlank()) {
                throw new ModelGatewayException(
                        ModelGatewayException.ErrorType.UNPARSEABLE,
                        "模型响应 choices[0].message.content 为空");
            }
            log.info("OpenAiClient 调用成功：latency={}ms content_len={}", latency, content.length());
            return content;
        } catch (ModelGatewayException e) {
            throw e;
        } catch (Exception e) {
            // block() 抛出的 Reactor 异常被 onErrorResume 包过；这里兜底
            throw new ModelGatewayException(
                    ModelGatewayException.ErrorType.UNAVAILABLE,
                    "OpenAiClient 调用失败：" + e.getClass().getSimpleName() + " " + e.getMessage(),
                    e);
        }
    }

    private Mono<ChatResponse> classifyAndWrap(Throwable t) {
        ModelGatewayException mapped;
        if (t instanceof java.util.concurrent.TimeoutException
                || (t.getCause() instanceof java.util.concurrent.TimeoutException)) {
            mapped = new ModelGatewayException(
                    ModelGatewayException.ErrorType.TIMEOUT,
                    "OpenAiClient 调用超时（" + timeout.toMillis() + "ms）", t);
        } else if (t instanceof WebClientResponseException wcre) {
            int status = wcre.getStatusCode().value();
            if (status >= 500) {
                mapped = new ModelGatewayException(
                        ModelGatewayException.ErrorType.UNAVAILABLE,
                        "OpenAI-compatible 端返回 " + status + "：" + safeBodyExcerpt(wcre), t);
            } else {
                // 4xx 一般是协议不匹配 / 凭据错误 / 限流 → 归 UNAVAILABLE 让业务层降级
                mapped = new ModelGatewayException(
                        ModelGatewayException.ErrorType.UNAVAILABLE,
                        "OpenAI-compatible 端返回 " + status + "：" + safeBodyExcerpt(wcre), t);
            }
        } else {
            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            // 区分 timeout（io.netty 抛 io.netty.handler.timeout.TimeoutException）
            if (msg.toLowerCase().contains("timeout")) {
                mapped = new ModelGatewayException(
                        ModelGatewayException.ErrorType.TIMEOUT,
                        "OpenAiClient 调用超时：" + msg, t);
            } else {
                mapped = new ModelGatewayException(
                        ModelGatewayException.ErrorType.UNAVAILABLE,
                        "OpenAiClient 通信失败：" + msg, t);
            }
        }
        log.warn("OpenAiClient 错误：errorType={} msg={}", mapped.getErrorType(), mapped.getMessage());
        return Mono.error(mapped);
    }

    private static String safeBodyExcerpt(WebClientResponseException wcre) {
        try {
            String body = wcre.getResponseBodyAsString(StandardCharsets.UTF_8);
            if (body == null) return "";
            return body.length() > 200 ? body.substring(0, 200) + "..." : body;
        } catch (Exception e) {
            return "<body 不可读>";
        }
    }

    /** 暴露给审计层做 request_hash。 */
    public String currentModel() {
        return model;
    }

    /** 暴露给审计层做 baseUrl 记录。 */
    public String currentBaseUrl() {
        return baseUrl;
    }

    /** 计算请求体的 SHA-256 摘要（用于审计可追溯）。 */
    public String requestHash(String requestBody) {
        return sha256(requestBody);
    }

    /** 计算响应体的 SHA-256 摘要（用于审计可追溯）。 */
    public String responseHash(String responseBody) {
        return sha256(responseBody);
    }

    private static String sha256(String s) {
        if (s == null) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return "<hash-err>";
        }
    }
}
