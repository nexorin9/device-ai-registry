package com.cf.deviceairegistry.transformer;

import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.event.EventRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 参数漂移守门 Transformer —— M2 守门链的第二道硬性拒收节点。
 *
 * <p>逻辑：</p>
 * <ol>
 *   <li>在 ai_meta 表中查 {@code event.algorithmId} 最近一次已注册版本的 new_version_params（基线）</li>
 *   <li>把基线 JSON 与新事件 {@code newVersionParams} JSON 按顶层 key 做集合对比，
 *       changedKeys = 基线或新值里值不相等的 key 数；totalKeys = 两边 key 集合的并集</li>
 *   <li>driftRatio = changedKeys / totalKeys</li>
 *   <li>driftRatio &gt; param_drift_threshold（默认 0.30） → passed=false + suspiciousScore=driftRatio
 *       + dlqReason=PARAM_DRIFT；否则 → passed=true + suspiciousScore=0.0</li>
 * </ol>
 *
 * <p>边界：</p>
 * <ul>
 *   <li>ai_meta 无该 algorithm_id 的历史记录 → 视为首次注册，passed=true（M2 放行让 Action 链去双门禁）</li>
 *   <li>基线 JSON 不可解析 → 抛 IllegalStateException（运行期 fail-fast，避免被静默放行）</li>
 *   <li>新事件 newVersionParams 不可解析 → 同上</li>
 *   <li>字段值类型差异（number vs string）按 JsonNode.asText() 字符串化后比较，
 *       避免厂家改写字段类型就绕过检测</li>
 * </ul>
 *
 * <p>阈值从 {@code config/suspicious_thresholds.yaml} 的 {@code param_drift_threshold} 读，默认 0.30。
 * 加载路径与 PipelineManager / WhitelistTransformer 一致：直接走工作目录相对路径，
 * 避免 classpath: 前缀在 jar 部署或 surefire 工作目录变化时找不到。</p>
 */
@Component
public class ParamDriftTransformer implements Transformer {

    private static final Logger log = LoggerFactory.getLogger(ParamDriftTransformer.class);

    private final EventRepository eventRepository;
    private final String thresholdsPath;
    private final ObjectMapper mapper = new ObjectMapper();

    /** 字段差比例阈值。超此值即 PARAM_DRIFT。 */
    private double paramDriftThreshold = 0.30;

    public ParamDriftTransformer(
            EventRepository eventRepository,
            @Value("${app.thresholds:config/suspicious_thresholds.yaml}") String thresholdsPath) {
        this.eventRepository = eventRepository;
        this.thresholdsPath = thresholdsPath;
    }

    @PostConstruct
    @SuppressWarnings("unchecked")
    void loadThresholds() throws IOException {
        Path p = Path.of(thresholdsPath);
        if (!Files.exists(p)) {
            // 缺配置时保留默认 0.30；启动期不 fail-fast（让 Whitelist 等其他节点照常跑）
            log.warn("ParamDriftTransformer: suspicious_thresholds.yaml 不存在（{}），使用默认 param_drift_threshold=0.30",
                    p.toAbsolutePath());
            return;
        }
        try (InputStream in = Files.newInputStream(p)) {
            Map<String, Object> root = new Yaml().load(in);
            if (root == null) {
                log.warn("ParamDriftTransformer: suspicious_thresholds.yaml 为空，使用默认 0.30");
                return;
            }
            Object v = root.get("param_drift_threshold");
            if (v instanceof Number n) {
                paramDriftThreshold = n.doubleValue();
            } else if (v != null) {
                paramDriftThreshold = Double.parseDouble(v.toString());
            }
            log.info("ParamDriftTransformer 加载完成：path={} param_drift_threshold={}",
                    p.toAbsolutePath(), paramDriftThreshold);
        }
    }

    @Override
    public TransformerResult execute(Event event) {
        if (event == null || event.algorithmId() == null || event.algorithmId().isBlank()) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.PARAM_DRIFT,
                    "algorithmId 为空，无法对比基线"
            );
        }
        if (event.newVersionParams() == null || event.newVersionParams().isBlank()) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.PARAM_DRIFT,
                    "newVersionParams 为空，无法做漂移检测"
            );
        }
        Optional<String> baseline = eventRepository.findLatestRegisteredParams(event.algorithmId());
        if (baseline.isEmpty()) {
            // 首次注册：M2 放行（让 Action 链去完成双门禁 + 落 ai_meta）
            return TransformerResult.pass("ai_meta 无基线，首次注册放行：algorithmId=" + event.algorithmId());
        }
        double ratio;
        try {
            ratio = computeDriftRatio(baseline.get(), event.newVersionParams());
        } catch (IOException e) {
            // 解析失败属运行期异常；按 spec "失败不静默改数据" 走 DLQ
            return TransformerResult.reject(
                    TransformerResult.DlqReason.PARAM_DRIFT,
                    "基线 / 新版 JSON 不可解析：" + e.getMessage()
            );
        }
        if (ratio > paramDriftThreshold) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.PARAM_DRIFT,
                    String.format("参数漂移超阈值：driftRatio=%.4f > threshold=%.4f algorithmId=%s",
                            ratio, paramDriftThreshold, event.algorithmId())
            );
        }
        return TransformerResult.pass(String.format(
                "参数漂移在阈值内：driftRatio=%.4f threshold=%.4f algorithmId=%s",
                ratio, paramDriftThreshold, event.algorithmId()));
    }

    /**
     * 计算字段差比例。算法：基线与新版的 key 集合并集作为 total，
     * 两边都有但值字符串化后不相等的 key + 仅在一边的 key 都算 changed。
     * 单纯新增/删除字段同样视为"漂移"，不豁免。
     */
    double computeDriftRatio(String baselineJson, String newJson) throws IOException {
        JsonNode a = mapper.readTree(baselineJson);
        JsonNode b = mapper.readTree(newJson);
        if (a == null || a.isNull() || b == null || b.isNull()) {
            // 基线或新参数为 null 节点视为 1.0 漂移
            return 1.0;
        }
        Set<String> allKeys = new HashSet<>();
        if (a.isObject()) {
            a.fieldNames().forEachRemaining(allKeys::add);
        }
        if (b.isObject()) {
            b.fieldNames().forEachRemaining(allKeys::add);
        }
        if (allKeys.isEmpty()) {
            return 0.0; // 两边都是空对象，零漂移
        }
        int changed = 0;
        for (String k : allKeys) {
            JsonNode va = a.get(k);
            JsonNode vb = b.get(k);
            if (!sameValue(va, vb)) {
                changed++;
            }
        }
        return (double) changed / (double) allKeys.size();
    }

    /** null-safe 值比较：缺一边算 changed；两边都在则按 asText() 字符串化后比对。 */
    private boolean sameValue(JsonNode a, JsonNode b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        if (a.isNull() && b.isNull()) return true;
        if (a.isNull() || b.isNull()) return false;
        // 数组/对象的同形比较：递归走一遍
        if (a.isObject() && b.isObject()) {
            Set<String> keys = new HashSet<>();
            Iterator<String> ita = a.fieldNames();
            while (ita.hasNext()) keys.add(ita.next());
            Iterator<String> itb = b.fieldNames();
            while (itb.hasNext()) keys.add(itb.next());
            for (String k : keys) {
                if (!sameValue(a.get(k), b.get(k))) return false;
            }
            return true;
        }
        if (a.isArray() && b.isArray()) {
            if (a.size() != b.size()) return false;
            for (int i = 0; i < a.size(); i++) {
                if (!sameValue(a.get(i), b.get(i))) return false;
            }
            return true;
        }
        // 标量：按字符串化值比对
        return a.asText().equals(b.asText());
    }

    /** 测试 / 健康检查用：当前阈值。 */
    public double getParamDriftThreshold() {
        return paramDriftThreshold;
    }
}
