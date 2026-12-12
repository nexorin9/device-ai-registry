package com.cf.deviceairegistry.redteam;

import com.cf.deviceairegistry.audit.AuditService;
import com.cf.deviceairegistry.calllog.CallLogRepository;
import com.cf.deviceairegistry.calllog.CallLogRepository.CallLogRow;
import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.event.EventRepository;
import com.cf.deviceairegistry.transformer.CallPatternTransformer;
import com.cf.deviceairegistry.transformer.ClassifierTransformer;
import com.cf.deviceairegistry.transformer.FirmwareSignatureTransformer;
import com.cf.deviceairegistry.transformer.ParamDriftTransformer;
import com.cf.deviceairegistry.transformer.TransformerChain;
import com.cf.deviceairegistry.transformer.TransformerResult;
import com.cf.deviceairegistry.transformer.TransformerResult.DlqReason;
import com.cf.deviceairegistry.transformer.WhitelistTransformer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * M6 红队 case 2：调用模式异常 5σ 偏拦截。
 *
 * <h3>攻击场景</h3>
 * <ul>
 *   <li>algorithm_id = <code>algo-ct-lung-nodule-v2</code>（白名单内，Whitelist 应放行）</li>
 *   <li>device_master_key = <code>CT-CT01-A100</code></li>
 *   <li>call_log 滑动窗口内已有 30 条次全部成功（result_code=0，latency 120-180ms，跨 7 天）
 *       —— 失败率 baseline_rate=0.00</li>
 *   <li>第 31 条 5xx 失败（result_code=500，latency 2000ms）——
 *       触发 {@link CallPatternTransformer#computeZScore(double, int, int)} 的
 *       "基线失败率 0 + 当前失败 → z=999.0" 异常放大分支</li>
 *   <li>z=999.0 远高于阈值 call_pattern_zscore=5.0 → 拦截 CALL_PATTERN_ANOMALY</li>
 * </ul>
 *
 * <h3>期望结果</h3>
 * <ol>
 *   <li>{@link TransformerChain#execute(Event)} 返回 {@code passed=false}、
 *       {@code dlqReason=CALL_PATTERN_ANOMALY}</li>
 *   <li>{@link EventRepository#updateStatus(String, String, Double, String)} 被调用，
 *       写 <code>events.status=dlq</code> + <code>dlqReason=CALL_PATTERN_ANOMALY</code></li>
 *   <li>{@link AuditService#recordTransformFailed} 被调用，记 transformer_failed 一行</li>
 *   <li>后续 transformer（{@link ClassifierTransformer}）<strong>未</strong>被调用
 *       —— 短路保护生效</li>
 *   <li>reason 文案含 <code>baseline_rate=0.0000</code>、<code>z=999.0000</code>、
 *       <code>threshold=5.0000</code>，便于审计追溯具体数值</li>
 * </ol>
 *
 * <h3>实现说明</h3>
 * <ul>
 *   <li>本测试遵循仓库已有 <em>Mockito + JUnit 5</em> 模式（{@link com.cf.deviceairegistry.transformer.TransformerChainTest}
 *       / {@link com.cf.deviceairegistry.transformer.CallPatternTransformerTest}），
 *       <strong>不</strong>采用 <code>@SpringBootTest</code> 启动整个 Spring 上下文</li>
 *   <li>使用 <strong>真实</strong> {@link CallPatternTransformer}（反射注入
 *       <code>zscoreThreshold=5.0</code>，绕过 <code>@PostConstruct</code> 读 YAML），
 *       覆盖完整滑动窗口 z-score 计算 + 阈值判断逻辑</li>
 *   <li>{@link CallLogRepository} 全部 mock 化：{@code findByAlgorithmAndDeviceAndSince}
 *       返回 30 正常 + 1 失败共 31 行（{@link RedTeamFixtures#case2Window()}），
 *       模拟 call_log 表已铺底 7 天基线</li>
 *   <li>其余 4 个 transformer 全部 mock 放行（仅 stub {@code execute} 返回 pass），
 *       以隔离测试 case 2 的语义</li>
 *   <li>本测试<strong>不</strong>验证 <code>logs/failed_events.log</code>：该文件由
 *       {@code PipelineThread.handlePipelineException} 写入（{@code PipelineFailureModeTest} 已覆盖），
 *       不在 {@code TransformerChain.execute} 的职责范围</li>
 *   <li>本测试<strong>不</strong>验证 <code>ai_meta</code> 表：ai_meta 行由
 *       {@code TwoManConfirmAction} 写入（事件须 <em>通过</em>全部 transformer 后才会被 action 链处理），
 *       本 case 2 触发拦截，ai_meta 必然 0 新行</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("M6 红队 case 2：CT 肺结节 v2 调用模式 5σ 偏拦截 CALL_PATTERN_ANOMALY")
class RedTeamCase2IT {

    @Mock private WhitelistTransformer whitelist;
    @Mock private ParamDriftTransformer paramDrift;
    @Mock private FirmwareSignatureTransformer firmware;
    @Mock private ClassifierTransformer classifier;
    @Mock private CallLogRepository callLogRepository;
    @Mock private EventRepository eventRepository;
    @Mock private AuditService auditService;

    private CallPatternTransformer callPattern;
    private TransformerChain chain;

    @BeforeEach
    void setUp() throws Exception {
        // 真实 CallPatternTransformer：传不存在的 YAML 路径，让 @PostConstruct 走默认 5.0
        // 然后用反射强制写入 5.0（与生产 config/suspicious_thresholds.yaml 一致）
        callPattern = new CallPatternTransformer(callLogRepository,
                "config/__no_such_file_for_test.yaml");
        try {
            java.lang.reflect.Field f = CallPatternTransformer.class.getDeclaredField("zscoreThreshold");
            f.setAccessible(true);
            f.setDouble(callPattern, 5.0);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("CallPatternTransformer.zscoreThreshold 反射注入失败", e);
        }

        // 1) 4 个 transformer mock 放行（Whitelist / ParamDrift / FirmwareSignature / Classifier）
        when(whitelist.execute(any(Event.class)))
                .thenReturn(TransformerResult.pass("WhitelistTransformer: 白名单命中"));
        when(paramDrift.execute(any(Event.class)))
                .thenReturn(TransformerResult.pass("ParamDriftTransformer: case 2 隔离 mock 放行"));
        when(firmware.execute(any(Event.class)))
                .thenReturn(TransformerResult.pass("FirmwareSignatureTransformer: case 2 隔离 mock 放行"));
        // classifier 不 stub by default，因为短路会阻止它执行；若被调用则默认返回 null → 测试失败

        // 2) call_log 滑动窗口：30 条次基线 0 失败 + 第 31 条 5xx
        List<CallLogRow> window = RedTeamFixtures.case2Window();
        when(callLogRepository.findByAlgorithmAndDeviceAndSince(
                anyString(), anyString(), any(Instant.class)))
                .thenReturn(window);

        // 3) 链：白名单 → 参数漂移 → 固件签名 → 调用模式（真实） → 分类器
        chain = new TransformerChain(whitelist, paramDrift, firmware, callPattern,
                classifier, eventRepository, auditService);
    }

    @Test
    @DisplayName("case2_event 30条次基线0失败 + 第31条5xx → 拦截 CALL_PATTERN_ANOMALY")
    void case2_callPattern_5sigma_drift_triggers_dlq_with_CALL_PATTERN_ANOMALY() {
        Event event = RedTeamFixtures.case2Event();

        // 动作
        TransformerResult result = chain.execute(event);

        // 断言 1：链整体拒绝 + 拦截原因
        assertAll("case2 链执行结果",
                () -> assertNotNull(result, "TransformerChain.execute 必须返回非空结果"),
                () -> assertFalse(result.passed(),
                        "30 正常 + 1 失败 (z=999.0) 应被 CallPatternTransformer 拒绝（passed=false）"),
                () -> assertEquals(DlqReason.CALL_PATTERN_ANOMALY, result.dlqReason(),
                        "dlqReason 必须为 CALL_PATTERN_ANOMALY"),
                () -> assertNotNull(result.reason(), "reason 文案不可为空"),
                () -> assertTrue(result.reason().contains("调用模式异常"),
                        "reason 文案应含'调用模式异常'便于审计：实际 = " + result.reason()),
                () -> assertTrue(result.reason().contains("baseline_rate=0.0000"),
                        "reason 文案应含 baseline_rate=0.0000 表明基线全成功：实际 = " + result.reason()),
                () -> assertTrue(result.reason().contains("z=999.0000"),
                        "reason 文案应含 z=999.0000 表明异常放大分支命中：实际 = " + result.reason()),
                () -> assertTrue(result.reason().contains("threshold=5.0000"),
                        "reason 文案应含 threshold=5.0000 表明阈值生效：实际 = " + result.reason())
        );

        // 断言 2：events 表写 dlq + reason=CALL_PATTERN_ANOMALY
        verify(eventRepository, times(1))
                .updateStatus(RedTeamFixtures.EVENT_ID_CASE2, "dlq", anyDouble(),
                        eq("CALL_PATTERN_ANOMALY"));

        // 断言 3：audit_log 写 transformer_failed 一行
        verify(auditService, times(1))
                .recordTransformFailed(any(Event.class), eq("CallPatternTransformer"),
                        eq(DlqReason.CALL_PATTERN_ANOMALY), anyString());

        // 断言 4：短路保护 —— Classifier 不应被调用
        verify(classifier, never()).execute(any(Event.class));
    }
}
