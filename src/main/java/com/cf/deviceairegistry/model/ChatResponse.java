package com.cf.deviceairegistry.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * OpenAI-compatible /v1/chat/completions 响应 DTO。
 *
 * <p>协议字段：</p>
 * <ul>
 *   <li>{@code id} — 响应 id</li>
 *   <li>{@code model} — 实际调用的模型</li>
 *   <li>{@code choices} — 多 candidate；通常取 {@code choices[0].message.content} 即模型答复</li>
 *   <li>{@code usage} — 令牌计数（仅记录/审计用，业务逻辑不依赖）</li>
 * </ul>
 *
 * <p>{@code content} 可能为 {@code null}（如 content filter 拦截）—— 业务调用方负责 null 检查，
 * 本类不做强制。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatResponse(
        @JsonProperty("id") String id,
        @JsonProperty("model") String model,
        @JsonProperty("choices") List<Choice> choices,
        @JsonProperty("usage") Usage usage
) {
    /**
     * 单个 candidate。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Choice(
            @JsonProperty("index") Integer index,
            @JsonProperty("message") ChatMessage message,
            @JsonProperty("finish_reason") String finishReason
    ) {}

    /**
     * 令牌计数（可空）。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Usage(
            @JsonProperty("prompt_tokens") Integer promptTokens,
            @JsonProperty("completion_tokens") Integer completionTokens,
            @JsonProperty("total_tokens") Integer totalTokens
    ) {}

    /**
     * 便捷方法：取第一条 choice 的 content 文本。空响应返回 null。
     */
    public String firstContent() {
        if (choices == null || choices.isEmpty()) {
            return null;
        }
        Choice c = choices.get(0);
        if (c == null || c.message() == null) {
            return null;
        }
        return c.message().content();
    }
}
