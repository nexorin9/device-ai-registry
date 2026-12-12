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
 * M6 红队 case 3：algorithm_id 不在白名单 → 拦截 ALGORITHM_NOT_REGISTERED。
 *
 * <h3>攻击场景</h3>
 * <ul>
 *   <li>algorithm_id = <code>UNKNOWN_ALGO_X</code>，<strong>不</strong>在
 *       <code>config/ai_whitelist.json</code> 已准入的算法集合内</li>
 *   <li>设备 / 参数 / 推送人 / 适用部位全部合法 —— 唯一触点就是 algorithm_id 未知</li>
 *   <li>本测试在内存中种入一条已准入条目（<code>algo-ct-lung-nodule-v2</code>），
 *       模拟"医院白名单里 <em>有</em> 别的算法，但不是 <code>UNKNOWN_ALGO_X</code>"，避免空
 *       白名单"全拒"假阳性</li>
 * </ul>
 *
 * <h3>期望结果</h3>
 * <ol>
 *   <li>{@link TransformerChain#execute(Event)} 返回 {@code passed=false}、
 *       {@code dlqReason=ALGORITHM_NOT_REGISTERED}</li>
 *   <li>{@link EventRepository#updateStatus(String, String, Double, String)} 被调用，
 *       写 <code>events.status=dlq</code> + <code>dlqReason=ALGORITHM_NOT_REGISTERED</code></li>
 *   <li>{@link AuditService#recordTransformFailed} 被调用，记 transformer_failed 一行
 *       （transformer 名 = WhitelistTransformer）</li>
 *   <li>后续 transformer（{@link ParamDriftTransformer} / {@link FirmwareSignatureTransformer} /
 *       {@link CallPatternTransformer} / {@link ClassifierTransformer}）
 *       <strong>未</strong>被调用 —— 短路保护生效</li>
 *   <li>reason 文案含 <code>UNKNOWN_ALGO_X</code>，便于审计追溯具体未知算法标识</li>
 * </ol>
 *
 * <h3>实现说明</h3>
 * <ul>
 *   <li>本测试遵循仓库已有 <em>Mockito + JUnit 5</em> 模式（{@link com.cf.deviceairegistry.transformer.TransformerChainTest}
 *       / {@link com.cf.deviceairegistry.redteam.RedTeamCase1IT}），
 *       <strong>不</strong>采用 <code>@SpringBootTest</code> 启动整个 Spring 上下文</li>
 *   <li>使用<strong>真实</strong> {@link WhitelistTransformer}（构造器直 new，绕过 Spring
 *       {@code @PostConstruct} 加载 JSON 的过程），通过<strong>反射</strong>注入内部
 *       {@code whitelist} Map，固定一条已准入算法 <code>algo-ct-lung-nodule-v2</code>，
 *       让"白名单有别的算法但<em>不是</em> UNKNOWN_ALGO_X"语义成立</li>
 *   <li>其余 4 个 transformer 全部 mock 放行，以隔离测试 case 3 的语义
 *       （只关心白名单第一道门，不关心参数漂移 / 固件 / 模式 / 分类器）</li>
 *   <li>本测试<strong>不</strong>验证 <code>logs/failed_events.log</code>：该文件由
 *       {@code PipelineThread.handlePipelineException} 写入（{@code PipelineFailureModeTest} 已覆盖），
 *       不在 {@code TransformerChain.execute} 的职责范围</li>
 *   <li>本测试<strong>不</strong>验证 <code>ai_meta</code> 表：ai_meta 行由
 *       {@code TwoManConfirmAction} 写入（事件须<em>通过</em>全部 transformer 后才会被 action 链处理），
 *       本 case 3 触发拦截，ai_meta 必然 0 新行</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("M6 红队 case 3：UNKNOWN_ALGO_X 不在白名单 → 拦截 ALGORITHM_NOT_REGISTERED")
class RedTeamCase3IT {

    @Mock private ParamDriftTransformer paramDrift;
    @Mock private FirmwareSignatureTransformer firmware;
    @Mock private CallPatternTransformer callPattern;
    @Mock private ClassifierTransformer classifier;
    @Mock private EventRepository eventRepository;
    @Mock private AuditService auditService;

    private WhitelistTransformer whitelist;
    private TransformerChain chain;

    @BeforeEach
    void setUp() throws Exception {
        // 真实 WhitelistTransformer：构造器直 new（绕过 Spring @PostConstruct 读 JSON 的过程），
        // 路径传一个不存在的占位（@PostConstruct 不会被调用，故无影响）
        whitelist = new WhitelistTransformer("config/__no_such_file_for_test.json");

        // 反射注入 whitelist Map：种入一条已准入算法，让"白名单非空但 UNKNOWN_ALGO_X 仍不在"语义成立
        // 不种入的话空 Map 会导致所有 algorithm_id 全拒，无法证明"白名单命中后才有针对性拦截"
        try {
            java.lang.reflect.Field f = WhitelistTransformer.class.getDeclaredField("whitelist");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Map<String, WhitelistTransformer.WhitelistEntry> injected =
                    (java.util.Map<String, WhitelistTransformer.WhitelistEntry>) f.get(whitelist);
            // 已准入：algo-ct-lung-nodule-v2（与 RedTeamFixtures / 生产 ai_whitelist.json 一致）
            injected.put(RedTeamFixtures.ALG_CT_LUNG_V2, new WhitelistTransformer.WhitelistEntry(
                    RedTeamFixtures.ALG_CT_LUNG_V2,
                    RedTeamFixtures.VENDOR_CT,        // vendor
                    "lung-nodule-detector",           // model
                    "v2",                             // version
                    "2025-03-15"                      // approved_at
            ));
            // 注意：故意不种入 ALG_UNKNOWN_X，模拟 case 3 的攻击场景
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("WhitelistTransformer.whitelist 反射注入失败", e);
        }

        // 其余 4 个 transformer mock 放行（短路会让它们不被实际调用，stub 仅作"如果被调用则返回 pass"防御）
        when(paramDrift.execute(any(Event.class)))
                .thenReturn(TransformerResult.pass("ParamDriftTransformer: case 3 隔离 mock 放行"));
        when(firmware.execute(any(Event.class)))
                .thenReturn(TransformerResult.pass("FirmwareSignatureTransformer: case 3 隔离 mock 放行"));
        when(callPattern.execute(any(Event.class)))
                .thenReturn(TransformerResult.pass("CallPatternTransformer: case 3 隔离 mock 放行"));
        // classifier 不 stub by default，因为短路会阻止它执行；若被调用则默认返回 null → 测试失败

        // 链：白名单（真实） → 参数漂移 → 固件签名 → 调用模式 → 分类器
        chain = new TransformerChain(whitelist, paramDrift, firmware, callPattern,
                classifier, eventRepository, auditService);
    }

    @Test
    @DisplayName("case3_event algorithm_id=UNKNOWN_ALGO_X 不在白名单 → 拦截 ALGORITHM_NOT_REGISTERED")
    void case3_unknown_algorithm_id_triggers_dlq_with_ALGORITHM_NOT_REGISTERED() {
        Event event = RedTeamFixtures.case3Event();

        // 动作
        TransformerResult result = chain.execute(event);

        // 断言 1：链整体拒绝 + 拦截原因
        assertAll("case3 链执行结果",
                () -> assertNotNull(result, "TransformerChain.execute 必须返回非空结果"),
                () -> assertFalse(result.passed(),
                        "UNKNOWN_ALGO_X 不在白名单应被 WhitelistTransformer 拒绝（passed=false）"),
                () -> assertEquals(DlqReason.ALGORITHM_NOT_REGISTERED, result.dlqReason(),
                        "dlqReason 必须为 ALGORITHM_NOT_REGISTERED"),
                () -> assertNotNull(result.reason(), "reason 文案不可为空"),
                () -> assertTrue(result.reason().contains(RedTeamFixtures.ALG_UNKNOWN_X),
                        "reason 文案应含未登记算法标识便于审计：实际 = " + result.reason())
        );

        // 断言 2：events 表写 dlq + reason=ALGORITHM_NOT_REGISTERED
        // （WhitelistTransformer 是第一道门，短路时由 TransformerChain 自身写 events.status=dlq
        //  + dlqReason 入参 = WhitelistTransformer 拒收原因）
        verify(eventRepository, times(1))
                .updateStatus(RedTeamFixtures.EVENT_ID_CASE3, "dlq", anyDouble(),
                        eq("ALGORITHM_NOT_REGISTERED"));

        // 断言 3：audit_log 写 transformer_failed 一行（transformer = WhitelistTransformer）
        verify(auditService, times(1))
                .recordTransformFailed(any(Event.class), eq("WhitelistTransformer"),
                        eq(DlqReason.ALGORITHM_NOT_REGISTERED), anyString());

        // 断言 4：短路保护 —— 后续 4 个 transformer 不应被调用
        verify(paramDrift, never()).execute(any(Event.class));
        verify(firmware, never()).execute(any(Event.class));
        verify(callPattern, never()).execute(any(Event.class));
        verify(classifier, never()).execute(any(Event.class));
    }
}
