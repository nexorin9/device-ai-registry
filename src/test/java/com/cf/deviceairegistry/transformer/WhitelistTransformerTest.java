package com.cf.deviceairegistry.transformer;

import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.transformer.TransformerResult.DlqReason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * WhitelistTransformer 2 件覆盖：
 *
 * <ol>
 *   <li>algorithmId 在白名单 → passed=true，reason 含白名单元数据</li>
 *   <li>algorithmId 不在白名单 → passed=false，dlqReason=ALGORITHM_NOT_REGISTERED</li>
 * </ol>
 *
 * <p>不启 Spring（直接 new + 手动调 loadWhitelist()），加载 classpath 上的
 * config/ai_whitelist.json。运行命令：{@code mvn -q -Dtest=WhitelistTransformerTest test}。</p>
 */
class WhitelistTransformerTest {

    private WhitelistTransformer transformer;

    @BeforeEach
    void setUp() throws Exception {
        // 走工作目录相对路径：Maven 默认从 device-ai-registry/ 跑 surefire，config/ 在它下面
        transformer = new WhitelistTransformer("config/ai_whitelist.json");
        transformer.loadWhitelist();
    }

    @Test
    void in_whitelist_returns_pass_with_metadata() {
        Event e = new Event(
                "evt-ct-001",
                "algo-ct-lung-nodule-v2",   // 命中
                "CT-CT01-A100",
                "algorithm_update",
                null,
                "{\"threshold\":0.55}",
                null,
                null,
                List.of("chest"),
                "<EXAMPLE_VENDOR_CT>",
                "2026-10-15T10:00:00Z",
                "2026-10-15T10:00:01Z"
        );

        TransformerResult r = transformer.execute(e);

        assertTrue(r.passed(), "白名单内的 algorithmId 应放行");
        assertEquals(0.0, r.suspiciousScore(), 0.0001);
        assertNotNull(r.reason());
        assertTrue(r.reason().contains("lung-nodule-detector"),
                "reason 应含模型名便于日志排查，实际：" + r.reason());
        assertNull(r.dlqReason());
    }

    @Test
    void not_in_whitelist_returns_reject_with_algorithm_not_registered() {
        Event e = new Event(
                "evt-ct-rogue-002",
                "algo-ct-unknown-v999",     // 不在白名单
                "CT-CT01-A100",
                "algorithm_update",
                null,
                "{\"threshold\":0.7}",
                null,
                null,
                List.of("chest"),
                "<EXAMPLE_VENDOR_ROGUE>",
                "2026-10-15T11:00:00Z",
                "2026-10-15T11:00:01Z"
        );

        TransformerResult r = transformer.execute(e);

        assertFalse(r.passed(), "白名单外的 algorithmId 必须拒收");
        assertEquals(1.0, r.suspiciousScore(), 0.0001);
        assertEquals(DlqReason.ALGORITHM_NOT_REGISTERED, r.dlqReason());
        assertNotNull(r.reason());
        assertTrue(r.reason().contains("algo-ct-unknown-v999"),
                "reason 应指明被拒的 algorithmId：" + r.reason());
    }
}
