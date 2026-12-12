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

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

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
 * M6 红队 case 4：change_type=firmware_push + firmware_hash 未在已登记 hash 集合
 * → 拦截 FIRMWARE_HASH_MISSING。
 *
 * <h3>攻击场景</h3>
 * <ul>
 *   <li>changeType = <code>firmware_push</code>（触发 FirmwareSignatureTransformer 校验）</li>
 *   <li>algorithmId = <code>algo-ct-lung-nodule-v2</code>（<strong>在</strong>白名单，避免 case 3
 *       的"algorithmId 未登记"语义被串扰；同时在固件 hash 表中以保持隔离性）</li>
 *   <li>firmwareHash = <code>deadbeef1234</code>（<strong>不</strong>在
 *       <code>config/firmware_hashes.json</code> 已登记的 hash 集合中）</li>
 *   <li>设备 / 推送人 / 适用部位 / 参数全部合法 —— 唯一触点就是固件 hash 未登记</li>
 *   <li>本测试在内存中种入固件 hash 白名单（<code>algo-ct-lung-nodule-v2</code> → 已知 hash 集合），
 *       模拟"固件签名表 <em>有</em> 别的合规 hash，但 <code>deadbeef1234</code> 不在",
 *       避免空表"全拒"假阳性</li>
 * </ul>
 *
 * <h3>期望结果</h3>
 * <ol>
 *   <li>{@link TransformerChain#execute(Event)} 返回 {@code passed=false}、
 *       {@code dlqReason=FIRMWARE_HASH_MISSING}</li>
 *   <li>{@link EventRepository#updateStatus(String, String, Double, String)} 被调用，
 *       写 <code>events.status=dlq</code> + <code>dlqReason=FIRMWARE_HASH_MISSING</code></li>
 *   <li>{@link AuditService#recordTransformFailed} 被调用，记 transformer_failed 一行
 *       （transformer 名 = FirmwareSignatureTransformer）</li>
 *   <li>后续 transformer（{@link CallPatternTransformer} / {@link ClassifierTransformer}）
 *       <strong>未</strong>被调用 —— 短路保护生效</li>
 *   <li>reason 文案含 <code>deadbeef1234</code> 与 <code>algo-ct-lung-nodule-v2</code>，便于
 *       审计追溯具体未登记 hash 与算法标识</li>
 * </ol>
 *
 * <h3>实现说明</h3>
 * <ul>
 *   <li>本测试遵循仓库已有 <em>Mockito + JUnit 5</em> 模式（{@link com.cf.deviceairegistry.transformer.TransformerChainTest}
 *       / {@link com.cf.deviceairegistry.redteam.RedTeamCase1IT} / {@link RedTeamCase3IT}），
 *       <strong>不</strong>采用 <code>@SpringBootTest</code> 启动整个 Spring 上下文</li>
 *   <li>使用<strong>真实</strong> {@link WhitelistTransformer} + {@link FirmwareSignatureTransformer}：
 *       构造器直 new（绕过 Spring {@code @PostConstruct} 加载 JSON 的过程），
 *       通过<strong>反射</strong>注入内部 Map：
 *       <ul>
 *         <li>whitelist Map 种入 <code>algo-ct-lung-nodule-v2</code> —— WhitelistTransformer 放行</li>
 *         <li>firmwareHashes Map 种入 <code>algo-ct-lung-nodule-v2</code> → 2 个已登记 hash
 *             （<code>abc1234...</code> / <code>cafe5678...</code>，<strong>不</strong>含
 *             <code>deadbeef1234</code>）—— FirmwareSignatureTransformer 命中"hash 未登记"分支</li>
 *       </ul></li>
 *   <li>其余 3 个 transformer（{@link ParamDriftTransformer} / {@link CallPatternTransformer} /
 *       {@link ClassifierTransformer}）全部 mock 放行 / 不 stub，隔离测试 case 4 的语义
 *       （只关心固件签名第二/三道门放行 + 第三道门拒收的串联，不关心参数漂移 / 调用模式 / 分类器）</li>
 *   <li>本测试<strong>不</strong>验证 <code>logs/failed_events.log</code>：该文件由
 *       {@code PipelineThread.handlePipelineException} 写入（{@code PipelineFailureModeTest} 已覆盖），
 *       不在 {@code TransformerChain.execute} 的职责范围</li>
 *   <li>本测试<strong>不</strong>验证 <code>ai_meta</code> 表：ai_meta 行由
 *       {@code TwoManConfirmAction} 写入（事件须<em>通过</em>全部 transformer 后才会被 action 链处理），
 *       本 case 4 触发拦截，ai_meta 必然 0 新行</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("M6 红队 case 4：firmware_push + 未登记 firmware_hash → 拦截 FIRMWARE_HASH_MISSING")
class RedTeamCase4IT {

    @Mock private ParamDriftTransformer paramDrift;
    @Mock private CallPatternTransformer callPattern;
    @Mock private ClassifierTransformer classifier;
    @Mock private EventRepository eventRepository;
    @Mock private AuditService auditService;

    private WhitelistTransformer whitelist;
    private FirmwareSignatureTransformer firmware;
    private TransformerChain chain;

    @BeforeEach
    void setUp() throws Exception {
        // 真实 WhitelistTransformer：构造器直 new（绕过 Spring @PostConstruct 读 JSON 的过程），
        // 路径传一个不存在的占位（@PostConstruct 不会被调用，故无影响）
        whitelist = new WhitelistTransformer("config/__no_such_file_for_test.json");
        firmware = new FirmwareSignatureTransformer("config/__no_such_file_for_test.json");

        // 反射注入 whitelist Map：种入已准入算法，让 WhitelistTransformer 放行 case 4 的 algorithmId
        // 不种入的话 WhitelistTransformer 会以空 Map 全拒，case 4 关心的"固件签名拒收"语义会被白名单先拦截污染
        try {
            java.lang.reflect.Field wField = WhitelistTransformer.class.getDeclaredField("whitelist");
            wField.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Map<String, WhitelistTransformer.WhitelistEntry> injected =
                    (java.util.Map<String, WhitelistTransformer.WhitelistEntry>) wField.get(whitelist);
            injected.put(RedTeamFixtures.ALG_CT_LUNG_V2, new WhitelistTransformer.WhitelistEntry(
                    RedTeamFixtures.ALG_CT_LUNG_V2,
                    RedTeamFixtures.VENDOR_CT,        // vendor
                    "lung-nodule-detector",           // model
                    "v2",                             // version
                    "2025-03-15"                      // approved_at
            ));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("WhitelistTransformer.whitelist 反射注入失败", e);
        }

        // 反射注入 firmwareHashes Map：种入 algorithmId → 2 个已登记 hash（不含 case 4 的 deadbeef1234），
        // 让 FirmwareSignatureTransformer 命中 line 150-156 的 "firmware_hash 未登记" 分支
        try {
            java.lang.reflect.Field fField = FirmwareSignatureTransformer.class.getDeclaredField("firmwareHashes");
            fField.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Map<String, Set<String>> injected =
                    (java.util.Map<String, Set<String>>) fField.get(firmware);
            Set<String> approved = new HashSet<>();
            approved.add("abc1234567890def0abc1234567890def0abc1234567890def0abc1234567890"); // 模拟历史合规升级 1
            approved.add("cafe5678cafe5678cafe5678cafe5678cafe5678cafe5678cafe5678cafe5678"); // 模拟历史合规升级 2
            injected.put(RedTeamFixtures.ALG_CT_LUNG_V2, Collections.unmodifiableSet(approved));
            // 注意：故意不种入 "deadbeef1234"，模拟 case 4 的攻击场景
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("FirmwareSignatureTransformer.firmwareHashes 反射注入失败", e);
        }

        // 其余 3 个 transformer mock 放行（短路会让 callPattern / classifier 不被实际调用，stub 仅作
        // "如果被调用则返回 pass" 防御；paramDrift 在 firmware 之前的链位上必被先调用）
        when(paramDrift.execute(any(Event.class)))
                .thenReturn(TransformerResult.pass("ParamDriftTransformer: case 4 隔离 mock 放行"));
        when(callPattern.execute(any(Event.class)))
                .thenReturn(TransformerResult.pass("CallPatternTransformer: case 4 隔离 mock 放行"));
        // classifier 不 stub by default，因为短路会阻止它执行；若被调用则默认返回 null → 测试失败

        // 链：白名单（真实，放行） → 参数漂移（mock 放行） → 固件签名（真实，拒收） → 调用模式（mock，未触达） → 分类器（mock，未触达）
        chain = new TransformerChain(whitelist, paramDrift, firmware, callPattern,
                classifier, eventRepository, auditService);
    }

    @Test
    @DisplayName("case4_event firmware_push + deadbeef1234 未在固件签名表 → 拦截 FIRMWARE_HASH_MISSING")
    void case4_unregistered_firmware_hash_triggers_dlq_with_FIRMWARE_HASH_MISSING() {
        Event event = RedTeamFixtures.case4Event();

        // 动作
        TransformerResult result = chain.execute(event);

        // 断言 1：链整体拒绝 + 拦截原因
        assertAll("case4 链执行结果",
                () -> assertNotNull(result, "TransformerChain.execute 必须返回非空结果"),
                () -> assertFalse(result.passed(),
                        "deadbeef1234 未在固件签名表应被 FirmwareSignatureTransformer 拒绝（passed=false）"),
                () -> assertEquals(DlqReason.FIRMWARE_HASH_MISSING, result.dlqReason(),
                        "dlqReason 必须为 FIRMWARE_HASH_MISSING"),
                () -> assertNotNull(result.reason(), "reason 文案不可为空"),
                () -> assertTrue(result.reason().contains(RedTeamFixtures.FW_HASH_CASE4),
                        "reason 文案应含未登记 hash 便于审计：实际 = " + result.reason()),
                () -> assertTrue(result.reason().contains(RedTeamFixtures.ALG_CT_LUNG_V2),
                        "reason 文案应含算法标识便于审计：实际 = " + result.reason())
        );

        // 断言 2：events 表写 dlq + reason=FIRMWARE_HASH_MISSING
        // （FirmwareSignatureTransformer 是 M2 守门链的第三道门，短路时由 TransformerChain 自身写
        //  events.status=dlq + dlqReason 入参 = FirmwareSignatureTransformer 拒收原因）
        verify(eventRepository, times(1))
                .updateStatus(RedTeamFixtures.EVENT_ID_CASE4, "dlq", anyDouble(),
                        eq("FIRMWARE_HASH_MISSING"));

        // 断言 3：audit_log 写 transformer_failed 一行（transformer = FirmwareSignatureTransformer）
        verify(auditService, times(1))
                .recordTransformFailed(any(Event.class), eq("FirmwareSignatureTransformer"),
                        eq(DlqReason.FIRMWARE_HASH_MISSING), anyString());

        // 断言 4：短路保护 —— callPattern / classifier 不应被调用（FirmwareSignatureTransformer 是第三道门，
        // 它拒收后第四/五道门必须全不被调用）
        verify(callPattern, never()).execute(any(Event.class));
        verify(classifier, never()).execute(any(Event.class));
    }
}
