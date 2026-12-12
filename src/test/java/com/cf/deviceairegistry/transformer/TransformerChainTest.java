package com.cf.deviceairegistry.transformer;

import com.cf.deviceairegistry.audit.AuditService;
import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.event.EventRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * TransformerChain 串联测试 —— 验证：
 * <ol>
 *   <li>5 个 transformer 全部通过 → 累计可疑分 = max + events/audit_log 均不写</li>
 *   <li>ParamDrift 拦截 → 短路 + events.status=dlq + audit_log 1 行；后续 transformer 不被调用</li>
 *   <li>Whitelist 拦截 → 短路 + 后续 transformer 不被调用</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class TransformerChainTest {

    @Mock WhitelistTransformer whitelist;
    @Mock ParamDriftTransformer paramDrift;
    @Mock FirmwareSignatureTransformer firmware;
    @Mock CallPatternTransformer callPattern;
    @Mock ClassifierTransformer classifier;
    @Mock EventRepository eventRepository;
    @Mock AuditService auditService;

    private TransformerChain buildChain() {
        return new TransformerChain(whitelist, paramDrift, firmware, callPattern, classifier,
                eventRepository, auditService);
    }

    private Event sampleEvent() {
        return new Event(
                "evt-1", "algo-001", "CT-CT01-A100", "algorithm_update",
                "{\"x\":1}", "{\"x\":2}", "hash-old", null, "厂商声明",
                List.of("CT"), "vendor-push", Instant.now().toString(),
                Instant.now().toString());
    }

    @Test
    void all_pass_returns_pass_with_max_suspicious_score() {
        TransformerChain chain = buildChain();
        Event e = sampleEvent();
        when(whitelist.execute(e)).thenReturn(TransformerResult.pass("白名单命中"));
        when(paramDrift.execute(e)).thenReturn(TransformerResult.pass("参数漂移在阈值内"));
        when(firmware.execute(e)).thenReturn(new TransformerResult(true, 0.3, "固件哈希匹配", null));
        when(callPattern.execute(e)).thenReturn(TransformerResult.pass("调用模式正常"));
        when(classifier.execute(e)).thenReturn(TransformerResult.pass("AI 重构分类降级 UNKNOWN"));

        TransformerResult r = chain.execute(e);
        assertTrue(r.passed(), "全部通过应返回 passed=true");
        assertEquals(0.3, r.suspiciousScore(), 1e-9, "可疑分应取 5 个 transformer 的 max=0.3");
        assertNull(r.dlqReason(), "全部通过 dlqReason 应为 null");
        assertNotNull(r.reason());
        assertTrue(r.reason().contains("全部通过"), "reason 应标注全部通过");

        // 5 个 transformer 各被调用 1 次
        verify(whitelist, times(1)).execute(e);
        verify(paramDrift, times(1)).execute(e);
        verify(firmware, times(1)).execute(e);
        verify(callPattern, times(1)).execute(e);
        verify(classifier, times(1)).execute(e);

        // 短路路径未触发：events/audit_log 均不写
        verify(eventRepository, never()).updateStatus(anyString(), anyString(), anyDouble(), anyString());
        verify(auditService, never()).recordTransformFailed(any(), anyString(), any(), anyString());
    }

    @Test
    void param_drift_short_circuits_returns_param_drift() {
        TransformerChain chain = buildChain();
        Event e = sampleEvent();
        when(whitelist.execute(e)).thenReturn(TransformerResult.pass("白名单命中"));
        when(paramDrift.execute(e)).thenReturn(TransformerResult.reject(
                TransformerResult.DlqReason.PARAM_DRIFT, "driftRatio=0.6 > threshold=0.3"));

        TransformerResult r = chain.execute(e);
        assertFalse(r.passed(), "ParamDrift 拦截应返回 passed=false");
        assertEquals(TransformerResult.DlqReason.PARAM_DRIFT, r.dlqReason());

        // 短路：后续 3 个 transformer 不应被调用
        verify(firmware, never()).execute(any());
        verify(callPattern, never()).execute(any());
        verify(classifier, never()).execute(any());

        // 短路副作用：events.status=dlq + audit_log 1 行
        verify(eventRepository, times(1)).updateStatus(eq("evt-1"), eq("dlq"), anyDouble(), eq("PARAM_DRIFT"));
        verify(auditService, times(1)).recordTransformFailed(eq(e), eq("ParamDriftTransformer"),
                eq(TransformerResult.DlqReason.PARAM_DRIFT), anyString());
    }

    @Test
    void whitelist_short_circuit_does_not_call_subsequent_transformers() {
        TransformerChain chain = buildChain();
        Event e = sampleEvent();
        when(whitelist.execute(e)).thenReturn(TransformerResult.reject(
                TransformerResult.DlqReason.ALGORITHM_NOT_REGISTERED, "未在白名单：algo-001"));

        TransformerResult r = chain.execute(e);
        assertFalse(r.passed());
        assertEquals(TransformerResult.DlqReason.ALGORITHM_NOT_REGISTERED, r.dlqReason());

        // Whitelist 在链首位，拦截后其余 4 个 transformer 均不应被调用
        verify(paramDrift, never()).execute(any());
        verify(firmware, never()).execute(any());
        verify(callPattern, never()).execute(any());
        verify(classifier, never()).execute(any());

        verify(eventRepository, times(1)).updateStatus(eq("evt-1"), eq("dlq"), anyDouble(),
                eq("ALGORITHM_NOT_REGISTERED"));
        verify(auditService, times(1)).recordTransformFailed(eq(e), eq("WhitelistTransformer"),
                eq(TransformerResult.DlqReason.ALGORITHM_NOT_REGISTERED), anyString());
    }
}
