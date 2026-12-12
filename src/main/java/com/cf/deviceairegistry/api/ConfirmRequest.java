package com.cf.deviceairegistry.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * ConfirmController 接收的请求体。
 *
 * <p>字段语义：</p>
 * <ul>
 *   <li>{@code operatorId} —— 人员工号（必填，非空白）</li>
 *   <li>{@code operatorRole} —— "device_engineer" / "it_engineer"（必填，白名单）</li>
 *   <li>{@code sessionId} —— 前端 SSE 会话 ID（必填，必须与 device_registry_session cookie 值一致）</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ConfirmRequest(
        @JsonProperty("operator_id") String operatorId,
        @JsonProperty("operator_role") String operatorRole,
        @JsonProperty("session_id") String sessionId
) {
    public boolean isValid() {
        return operatorId != null && !operatorId.isBlank()
                && operatorRole != null && !operatorRole.isBlank()
                && sessionId != null && !sessionId.isBlank();
    }
}
