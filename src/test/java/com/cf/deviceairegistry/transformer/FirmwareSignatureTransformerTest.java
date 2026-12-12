package com.cf.deviceairegistry.transformer;

import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.transformer.TransformerResult.DlqReason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * FirmwareSignatureTransformer 3 用例覆盖：
 *
 * <ol>
 *   <li>change_type=algorithm_update（upgrade） → 直接放行，签名校验不触发</li>
 *   <li>change_type=firmware_push + 未登记 hash → passed=false，dlqReason=FIRMWARE_HASH_MISSING</li>
 *   <li>change_type=firmware_push + 已登记 hash → passed=true，reason 透传 approvedCount</li>
 * </ol>
 *
 * <p>不启 Spring（直接 new + 手动调 loadFirmwareHashes()），加载工作目录下的
 * config/firmware_hashes.json。运行命令：{@code mvn -q -Dtest=FirmwareSignatureTransformerTest test}。</p>
 */
class FirmwareSignatureTransformerTest {

    private FirmwareSignatureTransformer transformer;

    @BeforeEach
    void setUp() throws Exception {
        transformer = new FirmwareSignatureTransformer("config/firmware_hashes.json");
        transformer.loadFirmwareHashes();
    }

    @Test
    void algorithm_update_skips_signature_check() {
        // upgrade / algorithm_update 不触发本 transformer
        Event e = new Event(
                "evt-ct-upgrade-001",
                "algo-ct-lung-nodule-v2",
                "CT-CT01-A100",
                "algorithm_update",         // ← 关键
                "{\"threshold\":0.55}",
                "{\"threshold\":0.60}",
                null,                       // firmwareHash 空也无所谓
                null,
                List.of("chest"),
                "<EXAMPLE_VENDOR_CT>",
                "2026-10-15T10:00:00Z",
                "2026-10-15T10:00:01Z"
        );

        TransformerResult r = transformer.execute(e);

        assertTrue(r.passed(), "algorithm_update 应放行，实际：" + r.reason());
        assertEquals(0.0, r.suspiciousScore(), 0.0001);
        assertNull(r.dlqReason());
        assertNotNull(r.reason());
        assertTrue(r.reason().contains("algorithm_update") || r.reason().contains("跳过"),
                "reason 应说明跳过签名校验：" + r.reason());
    }

    @Test
    void firmware_push_with_unregistered_hash_is_rejected() {
        // 推送一个明显未登记的 hash
        Event e = new Event(
                "evt-ct-fw-rogue-002",
                "algo-ct-lung-nodule-v2",
                "CT-CT01-A100",
                "firmware_push",            // ← 关键
                null,
                null,
                "deadbeefcafebabe0000000000000000000000000000000000000000000000ff", // ← 未登记
                null,
                List.of("chest"),
                "<EXAMPLE_VENDOR_ROGUE>",
                "2026-10-15T11:00:00Z",
                "2026-10-15T11:00:01Z"
        );

        TransformerResult r = transformer.execute(e);

        assertFalse(r.passed(), "未登记的 firmware_hash 必须拒收，实际：" + r.reason());
        assertEquals(1.0, r.suspiciousScore(), 0.0001);
        assertEquals(DlqReason.FIRMWARE_HASH_MISSING, r.dlqReason());
        assertNotNull(r.reason());
        assertTrue(r.reason().contains("deadbeef") || r.reason().contains("未登记"),
                "reason 应点名未登记 hash：" + r.reason());
    }

    @Test
    void firmware_push_with_registered_hash_is_accepted() {
        // 用样例配置里登记的占位 hash
        Event e = new Event(
                "evt-ct-fw-ok-003",
                "algo-ct-lung-nodule-v2",
                "CT-CT01-A100",
                "firmware_push",            // ← 关键
                null,
                null,
                "<EXAMPLE_SHA256_FW_CT_2_4_1>",   // ← 已登记
                null,
                List.of("chest"),
                "<EXAMPLE_VENDOR_CT>",
                "2026-10-15T12:00:00Z",
                "2026-10-15T12:00:01Z"
        );

        TransformerResult r = transformer.execute(e);

        assertTrue(r.passed(), "已登记 hash 应放行，实际：" + r.reason());
        assertEquals(0.0, r.suspiciousScore(), 0.0001);
        assertNull(r.dlqReason());
        assertNotNull(r.reason());
        assertTrue(r.reason().contains("已登记") && r.reason().contains("approvedCount=2"),
                "reason 应透传已登记条目数=2：" + r.reason());
    }
}
