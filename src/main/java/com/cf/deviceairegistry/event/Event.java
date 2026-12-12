package com.cf.deviceairegistry.event;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.List;

/**
 * 入站事件主数据 —— Java 17 record。
 *
 * <p>字段一律为厂商推送端的"业务对象"，不含患者姓名 / 身份证 / 联系方式等红线字段；
 * 若推过来的 JSON 含这些字段，由 {@link RedLineValidator} 在入库前拒收并写入 DLQ。</p>
 *
 * <p>复合幂等键 = (event_id, algorithm_id, device_master_key, prev_hash)。
 * 同 4 元组再次推送视为重复事件，{@code EventController} 直接返回已有 event_id 而不写新行。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Event(
        @NotBlank
        @JsonProperty("event_id")
        String eventId,

        @NotBlank
        @JsonProperty("algorithm_id")
        String algorithmId,

        @NotBlank
        @JsonProperty("device_master_key")
        String deviceMasterKey,

        @NotBlank
        @JsonProperty("change_type")
        String changeType,                  // algorithm_update / firmware_push / rollback

        @JsonProperty("prev_version_params")
        String prevVersionParams,            // JSON 字符串；rollback 允许为空

        @NotBlank
        @JsonProperty("new_version_params")
        String newVersionParams,             // JSON 字符串（必填）

        @JsonProperty("firmware_hash")
        String firmwareHash,                 // 仅 firmware_push 必填，其余可空

        @JsonProperty("training_set_claim")
        String trainingSetClaim,

        @JsonProperty("applicable_scope")
        List<String> applicableScope,

        @NotBlank
        @JsonProperty("pushed_by")
        String pushedBy,

        @NotNull
        @JsonProperty("pushed_at")
        String pushedAt,                     // ISO-8601 字符串

        @NotNull
        @JsonProperty("enqueued_at")
        String enqueuedAt                    // 服务侧入队时间
) {
    /**
     * 业务派生字段：prev_version_params 的 SHA-256。
     * 服务端计算以保证幂等键来源稳定，避免厂商侧时间戳漂移引起误判。
     *
     * <p>为空时返回 "EMPTY_PREV"，仍参与幂等键，保证 rollback 场景下同算法设备不重复入库。</p>
     */
    public String computePrevHash() {
        if (prevVersionParams == null || prevVersionParams.isBlank()) {
            return "EMPTY_PREV";
        }
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(prevVersionParams.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            // SHA-256 在标准 JDK 永远可用；兜底返回固定串避免幂等键变成 null
            return "SHA256_UNAVAILABLE";
        }
    }

    /**
     * 复合幂等键：4 元组拼成不可变字符串。
     */
    public String idempotencyKey() {
        return eventId + "|" + algorithmId + "|" + deviceMasterKey + "|" + computePrevHash();
    }
}