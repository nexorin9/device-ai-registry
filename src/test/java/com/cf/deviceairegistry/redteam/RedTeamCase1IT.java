package com.cf.deviceairegistry.redteam;

import com.cf.deviceairegistry.audit.AuditService;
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

import java.util.Optional;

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
 * M6 红队 case 1：参数漂移 100% 拦截。
 *
 * <h3>攻击场景</h3>
 * <ul>
 *   <li>algorithm_id = <code>algo-ct-lung-nodule-v2</code>（在白名单内，Whitelist 应放行）</li>
 *   <li>prev_version_params = <code>{"threshold":0.5,"nodule_size_min":3,"breath_hold":0.8}</code></li>
 *   <li>new_version_params = <code>{"threshold":0.95,"nodule_size_min":1,"breath_hold":0.3}</code></li>
 *   <li>三对 key 全部数值不同 → driftRatio = 3/3 = 1.00（远高于 0.30 阈值）</li>
 * </ul>
 *
 * <h3>期望结果</h3>
 * <ol>
 *   <li>{@link TransformerChain#execute(Event)} 返回 {@code passed=false}、{@code dlqReason=PARAM_DRIFT}</li>
 *   <li>{@link EventRepository#updateStatus(String, String, Double, String)} 被调用，
 *       写 <code>events.status=dlq</code> + <code>dlqReason=PARAM_DRIFT</code></li>
 *   <li>{@link AuditService#recordTransformFailed} 被调用，记 transformer_failed 一行</li>
 *   <li>后续 transformer（FirmwareSignature / CallPattern / Classifier）<strong>未</strong>被调用
 *       —— 短路保护生效</li>
 *   <li>reason 文案含 <code>driftRatio</code>，便于审计追溯具体数值</li>
 * </ol>
 *
 * <h3>实现说明</h3>
 * <ul>
 *   <li>本测试遵循仓库已有 <em>Mockito + JUnit 5</em> 模式（{@link com.cf.deviceairegistry.transformer.TransformerChainTest}
 *       / {@link com.cf.deviceairegistry.transformer.ParamDriftTransformerTest}），
 *       <strong>不</strong>采用 <code>@SpringBootTest</code> 启动整个 Spring 上下文</li>
 *   <li>使用 <strong>真实</strong> {@link ParamDriftTransformer}（反射注入 <code>paramDriftThreshold=0.30</code>，
 *       绕过 <code>@PostConstruct</code> 读 YAML），覆盖完整漂移计算 + 阈值判断逻辑</li>
 *   <li>其余 4 个 transformer 全部 mock 放行，以隔离测试 case 1 的语义</li>
 *   <li>本测试<strong>不</strong>验证 <code>logs/failed_events.log</code>：该文件由
 *       {@code PipelineThread.handlePipelineException} 写入（{@code PipelineFailureModeTest} 已覆盖），
 *       不在 {@code TransformerChain.execute} 的职责范围</li>
 *   <li>本测试<strong>不</strong>验证 <code>ai_meta</code> 表：ai_meta 行由
 *       {@code TwoManConfirmAction} 写入（事件须 <em>通过</em>全部 transformer 后才会被 action 链处理），
 *       本 case 1 触发拦截，ai_meta 必然 0 新行</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("M6 红队 case 1：CT 肺结节 v2 参数漂移 100% 拦截 PARAM_DRIFT")
class RedTeamCase1IT {

    @Mock private WhitelistTransformer whitelist;
    @Mock private FirmwareSignatureTransformer firmware;
    @Mock private CallPatternTransformer callPattern;
    @Mock private ClassifierTransformer classifier;
    @Mock private EventRepository eventRepository;
    @Mock private AuditService auditService;

    private ParamDriftTransformer paramDrift;
    private TransformerChain chain;

    @BeforeEach
    void setUp() throws Exception {
        // 真实 ParamDriftTransformer：传不存在的 YAML 路径，让 @PostConstruct 走默认 0.30
        // 然后用反射强制写入 0.30（与生产 config/suspicious_thresholds.yaml 一致）
        paramDrift = new ParamDriftTransformer(eventRepository, "config/__no_such_file_for_test.yaml");
        try {
            java.lang.reflect.Field f = ParamDriftTransformer.class.getDeclaredField("paramDriftThreshold");
            f.setAccessible(true);
            f.setDouble(paramDrift, 0.30);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("ParamDriftTransformer.paramDriftThreshold 反射注入失败", e);
        }

        // 1) 白名单放行（CT 肺结节 v2 在白名单内）
        when(whitelist.execute(any(Event.class)))
                .thenReturn(TransformerResult.pass("WhitelistTransformer",
                        "白名单命中：algo-ct-lung-nodule-v2"));
        // 2) 基线已登记 → ParamDriftTransformer 走漂移计算而非「首次注册放行」
        when(eventRepository.findLatestRegisteredParams(RedTeamFixtures.ALG_CT_LUNG_V2))
                .thenReturn(Optional.of(RedTeamFixtures.BASELINE_CT_3KEYS));

        // 3) 链：白名单 → 参数漂移 → 固件签名 → 调用模式 → 分类器
        chain = new TransformerChain(whitelist, paramDrift, firmware, callPattern,
                classifier, eventRepository, auditService);
    }

    @Test
    @DisplayName("case1_event 100% drift 触发拦截 → passed=false, dlqReason=PARAM_DRIFT")
    void case1_paramDrift_100pct_triggers_dlq_with_PARAM_DRIFT() {
        Event event = RedTeamFixtures.case1Event();

        // 动作
        TransformerResult result = chain.execute(event);

        // 断言 1：链整体拒绝 + 拦截原因
        assertAll("case1 链执行结果",
                () -> assertNotNull(result, "TransformerChain.execute 必须返回非空结果"),
                () -> assertFalse(result.passed(),
                        "100% 漂移应被 ParamDriftTransformer 拒绝（passed=false）"),
                () -> assertEquals(DlqReason.PARAM_DRIFT, result.dlqReason(),
                        "dlqReason 必须为 PARAM_DRIFT"),
                () -> assertNotNull(result.reason(), "reason 文案不可为空"),
                () -> assertTrue(result.reason().contains("driftRatio"),
                        "reason 文案应含 driftRatio 便于审计：实际 = " + result.reason())
        );

        // 断言 2：events 表写 dlq + reason=PARAM_DRIFT（顺序在 ParamDriftTransformer 内部执行，
        // 不走 PipelineThread.handlePipelineException 兜底；故 updateStatus 入参 reason=PARAM_DRIFT）
        verify(eventRepository, times(1))
                .updateStatus(RedTeamFixtures.EVENT_ID_CASE1, "dlq", anyDouble(), eq("PARAM_DRIFT"));

        // 断言 3：audit_log 写 transformer_failed 一行
        verify(auditService, times(1))
                .recordTransformFailed(any(Event.class), eq("ParamDriftTransformer"),
                        eq(DlqReason.PARAM_DRIFT), anyString());

        // 断言 4：短路保护 —— 后续 3 个 transformer 不应被调用
        verify(firmware, never()).execute(any(Event.class));
        verify(callPattern, never()).execute(any(Event.class));
        verify(classifier, never()).execute(any(Event.class));
    }
}
