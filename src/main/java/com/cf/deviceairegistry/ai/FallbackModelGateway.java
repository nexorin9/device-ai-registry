package com.cf.deviceairegistry.ai;

import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.model.DiffExplanation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * ModelGateway 默认降级实现 —— 在无真实 HTTP 客户端 / 配置缺省时兜底。
 *
 * <p>两个方法都走降级语义：</p>
 * <ul>
 *   <li>{@link #classifyAiReconstruct} → 标 UNKNOWN + suspiciousScore=0.0，
 *       让 ClassifierTransformer 走"放行"路径不拦截主链</li>
 *   <li>{@link #explainDiff} → 返回 {@code source=FALLBACK_RULE} 的降级实例，
 *       让 Action 链继续推进（不因模型抖动阻塞整条注册流程）</li>
 * </ul>
 *
 * <p>当 {@code HttpModelGateway}（{@code @Primary}）可用时，Spring 注入会优先它；本类仅作
 * 真实实现未实装/未生效时的安全网。</p>
 */
@Component
public class FallbackModelGateway implements ModelGateway {

    private static final Logger log = LoggerFactory.getLogger(FallbackModelGateway.class);

    @Override
    public Classification classifyAiReconstruct(String algorithmId, String newVersionParams) {
        // 真实 HTTP 客户端未实装 / 不可达 → 走降级 + 标 UNKNOWN
        log.debug("FallbackModelGateway.classifyAiReconstruct: 走降级路径 algorithmId={} paramsLen={}",
                algorithmId, newVersionParams == null ? 0 : newVersionParams.length());
        return Classification.unknown("ModelGateway 真实实现未实装/未生效，本轮走降级 + 标 UNKNOWN，不拦截");
    }

    @Override
    public DiffExplanation explainDiff(Event event) {
        // 与 classifyAiReconstruct 同等降级语义：模型未实装 / 不可达 → 走确定性兜底
        // 状态机由 PipelineThread 后续推进到 awaiting_two_man（不在本类维护）
        log.debug("FallbackModelGateway.explainDiff: 走降级路径 eventId={}",
                event == null ? null : event.eventId());
        return DiffExplanation.fallback(
                "ModelGateway 真实实现未实装/未生效，diff 解释由设备科/信息科人工复核",
                "请人工比对 prev/new 参数并确认是否批准注册",
                0.5);
    }
}
