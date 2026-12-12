package com.cf.deviceairegistry.transformer;

import com.cf.deviceairegistry.audit.AuditService;
import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.event.EventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * M2 守门链 —— 5 个 Transformer 顺序串联执行（chain-of-responsibility）。
 *
 * <p>顺序固定：</p>
 * <ol>
 *   <li>{@link WhitelistTransformer} —— algorithmId 白名单</li>
 *   <li>{@link ParamDriftTransformer} —— 与 ai_meta 上一次已注册版本的参数漂移</li>
 *   <li>{@link FirmwareSignatureTransformer} —— firmware_push 时的固件 hash 验签</li>
 *   <li>{@link CallPatternTransformer} —— call_log 滑动窗口 z-score 异常</li>
 *   <li>{@link ClassifierTransformer} —— AI 重构分类（不拦截，仅累计可疑分）</li>
 * </ol>
 *
 * <p>短路语义：任一节点 {@code passed=false} 立即返回 + 写 {@code events.status=dlq}
 * + 写 {@code audit_log} 一行 step=transformer_failed。全部通过 → passed=true +
 * 累计可疑分 = max。</p>
 *
 * <p>Spring 注入：通过构造器显式列出 5 个具体 transformer 类型（{@code @Autowired} 自动按类型注入），
 * 顺序由构造器参数顺序决定，避免使用 {@code List<Transformer>} 时把自身链也拉入。</p>
 *
 * <p>{@code @Order(LOWEST_PRECEDENCE)}：当上游（如 PipelineThread）{@code @Autowired List<Transformer>}
 * 时，本链排序最末，避免与单点 transformer 抢优先级（也防止 list 包含自身）。</p>
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class TransformerChain implements Transformer {

    private static final Logger log = LoggerFactory.getLogger(TransformerChain.class);

    /** 5 个 transformer 的固定执行顺序。 */
    private final List<Transformer> ordered;

    private final EventRepository eventRepository;
    private final AuditService auditService;

    public TransformerChain(
            WhitelistTransformer whitelist,
            ParamDriftTransformer paramDrift,
            FirmwareSignatureTransformer firmware,
            CallPatternTransformer callPattern,
            ClassifierTransformer classifier,
            EventRepository eventRepository,
            AuditService auditService) {
        // 顺序固定：Whitelist → ParamDrift → FirmwareSignature → CallPattern → Classifier
        this.ordered = Collections.unmodifiableList(Arrays.asList(
                whitelist, paramDrift, firmware, callPattern, classifier));
        this.eventRepository = eventRepository;
        this.auditService = auditService;
    }

    @Override
    public TransformerResult execute(Event event) {
        if (event == null) {
            log.warn("TransformerChain: event == null，直接拒收 ALGORITHM_NOT_REGISTERED");
            return TransformerResult.reject(
                    TransformerResult.DlqReason.ALGORITHM_NOT_REGISTERED, "event 为空");
        }
        double maxScore = 0.0;
        for (Transformer t : ordered) {
            TransformerResult r;
            try {
                r = t.execute(event);
            } catch (Exception e) {
                // transformer 自身抛异常：按 spec "失败不静默改数据" 走 DLQ（避免脏数据入库）
                log.error("TransformerChain: {} 抛异常，按 PARAM_DRIFT 拒收 event_id={} reason={}",
                        t.name(), event.eventId(), e.getMessage(), e);
                r = TransformerResult.reject(
                        TransformerResult.DlqReason.PARAM_DRIFT,
                        t.name() + " 异常：" + e.getMessage());
            }
            if (r.suspiciousScore() > maxScore) {
                maxScore = r.suspiciousScore();
            }
            if (!r.passed()) {
                // 短路：写 events.status=dlq + 写 audit_log 1 行 transformer_failed
                String reason = r.dlqReason() == null ? "UNKNOWN" : r.dlqReason().name();
                eventRepository.updateStatus(event.eventId(), "dlq", maxScore, reason);
                auditService.recordTransformFailed(event, t.name(), r.dlqReason(), r.reason());
                log.info("TransformerChain: {} 拦截 → events.status=dlq event_id={} dlqReason={}",
                        t.name(), event.eventId(), reason);
                return r;
            }
        }
        // 全部通过：passed=true + 累计可疑分 = max
        return new TransformerResult(true, maxScore,
                "M2 守门链 5 个 transformer 全部通过：max_suspicious_score=" + maxScore, null);
    }

    /** 测试 / 监控用：当前链上的 transformer 顺序。 */
    public List<String> getOrderedNames() {
        return ordered.stream().map(Transformer::name).toList();
    }
}
