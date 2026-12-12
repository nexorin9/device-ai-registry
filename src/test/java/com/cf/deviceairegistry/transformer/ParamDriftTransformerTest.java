package com.cf.deviceairegistry.transformer;

import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.event.EventRepository;
import com.cf.deviceairegistry.transformer.TransformerResult.DlqReason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ParamDriftTransformer 2 用例覆盖：
 *
 * <ol>
 *   <li>差 30% 内 → passed=true，suspiciousScore=0.0（4 个 key 仅 1 个值不同 = 25%）</li>
 *   <li>差 50%   → passed=false，suspiciousScore=0.5，dlqReason=PARAM_DRIFT
 *       （4 个 key 中 2 个值不同 = 50%，大于阈值 0.30）</li>
 * </ol>
 *
 * <p>不启 Spring（直接 new + 手动设阈值），避免与 WhitelistTransformer 共享 @PostConstruct 时序。
 * 阈值设为 0.30 与 config/suspicious_thresholds.yaml 默认值一致，使测试与生产语义对齐。</p>
 */
class ParamDriftTransformerTest {

    private EventRepository repo;
    private ParamDriftTransformer transformer;

    @BeforeEach
    void setUp() {
        repo = mock(EventRepository.class);
        transformer = new ParamDriftTransformer(repo, "config/suspicious_thresholds.yaml");
        // 直接反射设阈值，避免依赖 yaml 文件读路径与 surefire 工作目录
        try {
            java.lang.reflect.Field f = ParamDriftTransformer.class.getDeclaredField("paramDriftThreshold");
            f.setAccessible(true);
            f.setDouble(transformer, 0.30);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void diff_within_threshold_returns_pass() {
        // 基线 4 个 key：threshold / window / min_size / overlap
        String baseline = "{\"threshold\":0.55,\"window\":5,\"min_size\":3,\"overlap\":0.2}";
        // 新版仅改 threshold，4 个 key 中 1 个不同 → 25%，小于阈值 0.30
        String newParams = "{\"threshold\":0.60,\"window\":5,\"min_size\":3,\"overlap\":0.2}";

        when(repo.findLatestRegisteredParams("algo-ct-lung-nodule-v2"))
                .thenReturn(Optional.of(baseline));

        Event e = new Event(
                "evt-ct-drift-ok",
                "algo-ct-lung-nodule-v2",
                "CT-CT01-A100",
                "algorithm_update",
                baseline,
                newParams,
                null,
                null,
                List.of("chest"),
                "<EXAMPLE_VENDOR_CT>",
                "2026-10-15T10:00:00Z",
                "2026-10-15T10:00:01Z"
        );

        TransformerResult r = transformer.execute(e);

        assertTrue(r.passed(), "25% 漂移应放行，实际：" + r.reason());
        assertEquals(0.0, r.suspiciousScore(), 0.0001, "通过场景可疑分应 0.0");
        assertNull(r.dlqReason());
        assertNotNull(r.reason());
        assertTrue(r.reason().contains("0.2500") || r.reason().contains("0.25"),
                "reason 应含实测漂移比便于日志排查：" + r.reason());
    }

    @Test
    void diff_over_threshold_returns_reject_with_param_drift() {
        // 基线 4 个 key
        String baseline = "{\"threshold\":0.55,\"window\":5,\"min_size\":3,\"overlap\":0.2}";
        // 新版改了 threshold 和 min_size 两个 → 50%，大于阈值 0.30
        String newParams = "{\"threshold\":0.80,\"window\":5,\"min_size\":7,\"overlap\":0.2}";

        when(repo.findLatestRegisteredParams("algo-ct-lung-nodule-v2"))
                .thenReturn(Optional.of(baseline));

        Event e = new Event(
                "evt-ct-drift-bad",
                "algo-ct-lung-nodule-v2",
                "CT-CT01-A100",
                "algorithm_update",
                baseline,
                newParams,
                null,
                null,
                List.of("chest"),
                "<EXAMPLE_VENDOR_CT>",
                "2026-10-15T11:00:00Z",
                "2026-10-15T11:00:01Z"
        );

        TransformerResult r = transformer.execute(e);

        assertFalse(r.passed(), "50% 漂移必须拒收，实际：" + r.reason());
        assertEquals(0.5, r.suspiciousScore(), 0.0001, "可疑分应等于漂移比 0.5");
        assertEquals(DlqReason.PARAM_DRIFT, r.dlqReason());
        assertNotNull(r.reason());
        assertTrue(r.reason().contains("PARAM_DRIFT") || r.reason().contains("漂移"),
                "reason 应点名 PARAM_DRIFT：" + r.reason());
    }
}
