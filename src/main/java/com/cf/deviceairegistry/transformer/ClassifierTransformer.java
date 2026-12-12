package com.cf.deviceairegistry.transformer;

import com.cf.deviceairegistry.ai.ModelGateway;
import com.cf.deviceairegistry.event.Event;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * AI 重构分类 Transformer —— M2 守门链的第五道（末）节点。
 *
 * <p>逻辑：</p>
 * <ol>
 *   <li>调 {@link ModelGateway#classifyAiReconstruct}，对厂商新版本参数做"AI 重构分类"</li>
 *   <li>返回 {@code suspiciousScore} 累计入主链 max（即使 KNOWN_SAFE / POSSIBLE_RISK 不拦截，
 *       也把 score 传上去给 Action 链 / 双门禁参考）</li>
 *   <li>不可达 / 异常 → 走降级 + 标 ai_reconstruct_flag=UNKNOWN + 放行（不拦截主链）</li>
 * </ol>
 *
 * <p>当前实现：Task 9 阶段 ModelGateway 仅有 {@code FallbackModelGateway}（永远返回
 * UNKNOWN），故主链上 ClassifierTransformer 始终返回 pass + 0.0 可疑分。
 * Task 10 实装 ModelGateway 真实 HTTP 客户端后，本类无需修改即接入。</p>
 */
@Component
public class ClassifierTransformer implements Transformer {

    private static final Logger log = LoggerFactory.getLogger(ClassifierTransformer.class);

    private final ModelGateway modelGateway;

    @Autowired
    public ClassifierTransformer(ModelGateway modelGateway) {
        this.modelGateway = modelGateway;
    }

    @Override
    public TransformerResult execute(Event event) {
        if (event == null) {
            return TransformerResult.pass("event 为空，Classifier 不拦截（M2 放行）");
        }
        if (event.newVersionParams() == null || event.newVersionParams().isBlank()) {
            return TransformerResult.pass("newVersionParams 为空，Classifier 不拦截（M2 放行）");
        }
        try {
            ModelGateway.Classification c = modelGateway.classifyAiReconstruct(
                    event.algorithmId(), event.newVersionParams());
            String reason = String.format(
                    "AI 重构分类：algorithmId=%s flag=%s suspiciousScore=%.4f msg=%s",
                    event.algorithmId(), c.flag(), c.suspiciousScore(), c.reason());
            // 始终放行：分类结果仅累计可疑分给 Action 链参考，Classifier 自身不拦截
            return new TransformerResult(true, c.suspiciousScore(), reason, null);
        } catch (ModelGateway.ModelGatewayUnavailable e) {
            // 不可达 / 协议错误 → 降级 + UNKNOWN + 放行
            log.warn("ClassifierTransformer: ModelGateway 不可达，走降级 algorithmId={} reason={}",
                    event.algorithmId(), e.getMessage());
            return TransformerResult.pass("AI 重构分类降级：ai_reconstruct_flag=UNKNOWN（" + e.getMessage() + "）");
        } catch (Exception e) {
            // 任何意外异常同样不拦截主链（防御性，避免一个节点崩溃整条链挂）
            log.error("ClassifierTransformer: 未知异常，走降级 algorithmId={} reason={}",
                    event.algorithmId(), e.getMessage(), e);
            return TransformerResult.pass("AI 重构分类降级：ai_reconstruct_flag=UNKNOWN（未知异常）");
        }
    }
}
