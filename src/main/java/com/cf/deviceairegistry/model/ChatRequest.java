package com.cf.deviceairegistry.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * OpenAI-compatible /v1/chat/completions 请求 DTO。
 *
 * <p>协议字段：</p>
 * <ul>
 *   <li>{@code model} — 模型名（如 {@code gpt-3.5-turbo}、本地 llama.cpp 服务等 OpenAI-compatible 端）</li>
 *   <li>{@code messages} — 多轮对话（system + user）</li>
 *   <li>{@code temperature} — 0.0–1.0，0 偏确定性，1 偏发散</li>
 *   <li>{@code response_format} — 强制结构化 JSON 输出，避免模型自由文本导致下游解析失败</li>
 * </ul>
 *
 * <p>本轮 M3 固定传 {@code response_format={"type": "json_object"}} 以让模型保证返回可被 Jackson 解析。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatRequest(
        @JsonProperty("model") String model,
        @JsonProperty("messages") List<ChatMessage> messages,
        @JsonProperty("temperature") Double temperature,
        @JsonProperty("response_format") ResponseFormat responseFormat
) {
    /**
     * 结构化输出约束。OpenAI-compatible 协议字段为 {@code {"type": "json_object"}}。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ResponseFormat(
            @JsonProperty("type") String type
    ) {
        public static ResponseFormat jsonObject() {
            return new ResponseFormat("json_object");
        }
    }

    public static ChatRequest of(String model, List<ChatMessage> messages, double temperature) {
        return new ChatRequest(model, messages, temperature, ResponseFormat.jsonObject());
    }
}
