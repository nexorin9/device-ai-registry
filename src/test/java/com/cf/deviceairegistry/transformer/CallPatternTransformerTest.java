package com.cf.deviceairegistry.transformer;

import com.cf.deviceairegistry.calllog.CallLogRepository;
import com.cf.deviceairegistry.calllog.CallLogRepository.CallLogRow;
import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.transformer.TransformerResult.DlqReason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CallPatternTransformer 2 用例覆盖：
 *
 * <ol>
 *   <li>30 条次正常 + 第 31 条 5xx 拦截 → passed=false，dlqReason=CALL_PATTERN_ANOMALY
 *       （基线失败率 0、当前失败 → z=999.0 → 远超 5σ 阈值）</li>
 *   <li>全 31 条次正常 → passed=true，suspiciousScore=0.0（z=0.0）</li>
 * </ol>
 *
 * <p>不启 Spring（直接 new + 手动设阈值），避免与 WhitelistTransformer / ParamDriftTransformer
 * 共享 @PostConstruct 时序。阈值设为 5.0 与 config/suspicious_thresholds.yaml 默认值一致，
 * 使测试与生产语义对齐。</p>
 */
class CallPatternTransformerTest {

    private CallLogRepository repo;
    private CallPatternTransformer transformer;

    @BeforeEach
    void setUp() {
        repo = mock(CallLogRepository.class);
        transformer = new CallPatternTransformer(repo, "config/suspicious_thresholds.yaml");
        // 直接反射设阈值，避免依赖 yaml 文件读路径与 surefire 工作目录
        try {
            java.lang.reflect.Field f = CallPatternTransformer.class.getDeclaredField("zscoreThreshold");
            f.setAccessible(true);
            f.setDouble(transformer, 5.0);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void baseline_clean_then_5xx_is_rejected() {
        // 30 条次正常（resultCode=0）+ 第 31 条 5xx（resultCode=500）作为"当前调用"
        List<CallLogRow> window = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            window.add(new CallLogRow(
                    100L + i,
                    "algo-ct-lung-nodule-v2",
                    "CT-CT01-A100",
                    0,    // 成功
                    120L,
                    String.format("2026-10-%02dT%02d:00:00Z", 1 + (i / 24), i % 24)
            ));
        }
        // newest = 第 31 条（5xx 失败）
        window.add(new CallLogRow(
                200L,
                "algo-ct-lung-nodule-v2",
                "CT-CT01-A100",
                500,  // 失败
                8000L,
                "2026-10-15T10:00:00Z"
        ));

        when(repo.findByAlgorithmAndDeviceAndSince(
                ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(),
                ArgumentMatchers.any(Instant.class)
        )).thenReturn(window);

        Event e = new Event(
                "evt-ct-callpattern-bad",
                "algo-ct-lung-nodule-v2",
                "CT-CT01-A100",
                "algorithm_update",
                "{\"threshold\":0.55,\"window\":5,\"min_size\":3,\"overlap\":0.2}",
                "{\"threshold\":0.55,\"window\":5,\"min_size\":3,\"overlap\":0.2}",
                null,
                null,
                List.of("chest"),
                "<EXAMPLE_VENDOR_CT>",
                "2026-10-15T10:00:00Z",
                "2026-10-15T10:00:01Z"
        );

        TransformerResult r = transformer.execute(e);

        assertFalse(r.passed(), "30 正常 + 1 失败 必须拒收，实际：" + r.reason());
        assertEquals(DlqReason.CALL_PATTERN_ANOMALY, r.dlqReason());
        assertNotNull(r.reason());
        assertTrue(r.reason().contains("调用模式异常")
                        && r.reason().contains("CT-CT01-A100"),
                "reason 应含'调用模式异常'与设备标识便于日志排查：" + r.reason());
    }

    @Test
    void all_normal_is_passed() {
        // 全 31 条次正常：基线 30 全部成功 + 当前调用也成功 → z=0.0 → 放行
        List<CallLogRow> window = new ArrayList<>();
        for (int i = 0; i < 31; i++) {
            window.add(new CallLogRow(
                    300L + i,
                    "algo-ct-lung-nodule-v2",
                    "CT-CT01-A100",
                    0,    // 全部成功
                    120L,
                    String.format("2026-10-%02dT%02d:00:00Z", 1 + (i / 24), i % 24)
            ));
        }

        when(repo.findByAlgorithmAndDeviceAndSince(
                ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(),
                ArgumentMatchers.any(Instant.class)
        )).thenReturn(window);

        Event e = new Event(
                "evt-ct-callpattern-ok",
                "algo-ct-lung-nodule-v2",
                "CT-CT01-A100",
                "algorithm_update",
                "{\"threshold\":0.55,\"window\":5,\"min_size\":3,\"overlap\":0.2}",
                "{\"threshold\":0.55,\"window\":5,\"min_size\":3,\"overlap\":0.2}",
                null,
                null,
                List.of("chest"),
                "<EXAMPLE_VENDOR_CT>",
                "2026-10-15T10:00:00Z",
                "2026-10-15T10:00:01Z"
        );

        TransformerResult r = transformer.execute(e);

        assertTrue(r.passed(), "全 31 正常 应放行，实际：" + r.reason());
        assertEquals(0.0, r.suspiciousScore(), 0.0001, "通过场景可疑分应 0.0");
        assertNull(r.dlqReason());
        assertNotNull(r.reason());
        assertTrue(r.reason().contains("阈值内"),
                "reason 应含'阈值内'便于日志排查：" + r.reason());
    }
}
