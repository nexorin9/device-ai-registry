package com.cf.deviceairegistry.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * OpenAI-compatible 协议单条 message DTO。
 *
 * <p>协议字段（与 /v1/chat/completions 一致）：
 * <ul>
 *   <li>{@code role} — {@code system} | {@code user} | {@code assistant}</li>
 *   <li>{@code content} — 文本载荷（system prompt / 用户提问 / 模型答复）</li>
 * </ul>
 *
 * <p>Java 17 record 不可变；Jackson 序列化时仅写非空字段（避免空字符串进协议体）。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatMessage(
        @JsonProperty("role") String role,
        @JsonProperty("content") String content
) {
    public static ChatMessage system(String content) {
        return new ChatMessage("system", content);
    }

    public static ChatMessage user(String content) {
        return new ChatMessage("user", content);
    }
}
