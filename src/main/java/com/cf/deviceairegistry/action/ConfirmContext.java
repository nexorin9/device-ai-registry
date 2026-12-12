package com.cf.deviceairegistry.action;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/**
 * 双门禁确认上下文（前端 / ConfirmController 提交一次点击时构造一个）。
 *
 * <p>字段语义：</p>
 * <ul>
 *   <li>{@code operatorId} —— 人员工号 / SSO 主体（设备科：device_engineer；
 *       信息科：it_engineer）</li>
 *   <li>{@code operatorRole} —— "device_engineer" / "it_engineer"（与白名单严格匹配）</li>
 *   <li>{@code sessionId} —— 前端 SSE 拉流会话 ID（保证同一确认点击的请求级幂等；
 *       服务端按 (event_id, operator_role, session_id) UNIQUE 兜底）</li>
 *   <li>{@code confirmedAt} —— 客户端时间戳（服务端以 receivedAt 落库，不依赖客户端时间）</li>
 * </ul>
 *
 * <p>不写患者姓名 / 身份证 / 联系方式（红线字段）。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ConfirmContext(
        @JsonProperty("operator_id") String operatorId,
        @JsonProperty("operator_role") String operatorRole,
        @JsonProperty("session_id") String sessionId,
        @JsonProperty("confirmed_at") String confirmedAt
) {
    /**
     * 角色白名单：仅 device_engineer / it_engineer；其余任何字符串一律拒收。
     */
    public static final String ROLE_DEVICE_ENGINEER = "device_engineer";
    public static final String ROLE_IT_ENGINEER = "it_engineer";

    public boolean isValidRole() {
        return ROLE_DEVICE_ENGINEER.equals(operatorRole) || ROLE_IT_ENGINEER.equals(operatorRole);
    }

    public boolean isDeviceEngineer() {
        return ROLE_DEVICE_ENGINEER.equals(operatorRole);
    }

    public boolean isItEngineer() {
        return ROLE_IT_ENGINEER.equals(operatorRole);
    }

    public Instant receivedAt() {
        return Instant.now();
    }
}
