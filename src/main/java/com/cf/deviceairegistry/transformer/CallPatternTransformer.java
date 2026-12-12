package com.cf.deviceairegistry.transformer;

import com.cf.deviceairegistry.calllog.CallLogRepository;
import com.cf.deviceairegistry.event.Event;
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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

/**
 * 调用模式守门 Transformer —— M2 守门链的第三道硬性拒收节点。
 *
 * <p>逻辑：</p>
 * <ol>
 *   <li>从 call_log 拉 (algorithm_id, device_master_key) 最近 7 天的全部行，按 called_at 升序</li>
 *   <li>最新一行视为"当前调用"，前 N-1 行视为"基线"</li>
 *   <li>基线失败率 baselineRate = baseline 中 result_code != 0 的行数 / baselineSize</li>
 *   <li>把"当前调用是否失败"按二项分布近似算 z-score：
 *       <ul>
 *         <li>baselineRate=0 且当前失败 → z=999.0（极异常；杜绝"清白基线 → 第一次失败"漏报）</li>
 *         <li>baselineRate=0 且当前成功 → z=0.0</li>
 *         <li>其他 → (newest - baselineRate) / sqrt(baselineRate * (1 - baselineRate) / n)</li>
 *       </ul>
 *   </li>
 *   <li>z-score &gt; call_pattern_zscore（默认 5.0）→ passed=false + dlqReason=CALL_PATTERN_ANOMALY；
 *       否则 → passed=true + suspiciousScore=0.0</li>
 * </ol>
 *
 * <p>边界：</p>
 * <ul>
 *   <li>窗口内样本 &lt; {@link #MIN_SAMPLE_SIZE}（30）→ M2 放行让 Action 链去双门禁
 *       （基线不足不能下"调用模式异常"的结论）</li>
 *   <li>algorithmId / deviceMasterKey 任一为空 → DLQ（前置 Whitelist 已经把
 *       algorithmId 校验过；这里只做"防御性拒收"）</li>
 *   <li>call_log 表无对应行 → 视为基线不足，M2 放行</li>
 * </ul>
 *
 * <p>阈值从 {@code config/suspicious_thresholds.yaml} 的 {@code call_pattern_zscore} 读，默认 5.0
 * （≈ 0.0001% 自然概率）。加载路径与 WhitelistTransformer / ParamDriftTransformer 一致：走工作
 * 目录相对路径，避免 classpath: 前缀在 jar 部署或 surefire 工作目录变化时找不到。</p>
 */
@Component
public class CallPatternTransformer implements Transformer {

    private static final Logger log = LoggerFactory.getLogger(CallPatternTransformer.class);

    /** 滑动窗口天数。 */
    private static final int WINDOW_DAYS = 7;

    /** 最低样本量。窗口内不足此数视为基线不足 → M2 放行。 */
    private static final int MIN_SAMPLE_SIZE = 30;

    private final CallLogRepository callLogRepository;
    private final String thresholdsPath;

    /** 失败率偏离基线的标准差倍数上限。超此值即 CALL_PATTERN_ANOMALY。 */
    private double zscoreThreshold = 5.0;

    public CallPatternTransformer(
            CallLogRepository callLogRepository,
            @Value("${app.thresholds:config/suspicious_thresholds.yaml}") String thresholdsPath) {
        this.callLogRepository = callLogRepository;
        this.thresholdsPath = thresholdsPath;
    }

    @PostConstruct
    @SuppressWarnings("unchecked")
    void loadThresholds() throws IOException {
        Path p = Path.of(thresholdsPath);
        if (!Files.exists(p)) {
            log.warn("CallPatternTransformer: suspicious_thresholds.yaml 不存在（{}），使用默认 call_pattern_zscore=5.0",
                    p.toAbsolutePath());
            return;
        }
        try (InputStream in = Files.newInputStream(p)) {
            Map<String, Object> root = new Yaml().load(in);
            if (root == null) {
                log.warn("CallPatternTransformer: suspicious_thresholds.yaml 为空，使用默认 5.0");
                return;
            }
            Object v = root.get("call_pattern_zscore");
            if (v instanceof Number n) {
                zscoreThreshold = n.doubleValue();
            } else if (v != null) {
                zscoreThreshold = Double.parseDouble(v.toString());
            }
            log.info("CallPatternTransformer 加载完成：path={} call_pattern_zscore={}",
                    p.toAbsolutePath(), zscoreThreshold);
        }
    }

    @Override
    public TransformerResult execute(Event event) {
        if (event == null || event.algorithmId() == null || event.algorithmId().isBlank()) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.CALL_PATTERN_ANOMALY,
                    "algorithmId 为空，无法判断调用模式"
            );
        }
        if (event.deviceMasterKey() == null || event.deviceMasterKey().isBlank()) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.CALL_PATTERN_ANOMALY,
                    "deviceMasterKey 为空，无法定位到具体设备"
            );
        }

        Instant now = Instant.now();
        Instant since = now.minus(WINDOW_DAYS, ChronoUnit.DAYS);
        List<CallLogRepository.CallLogRow> window = callLogRepository.findByAlgorithmAndDeviceAndSince(
                event.algorithmId(), event.deviceMasterKey(), since);

        if (window.size() < MIN_SAMPLE_SIZE) {
            // M2 放行：基线不足不能下"异常"结论
            return TransformerResult.pass(String.format(
                    "调用模式基线不足（M2 放行）：algorithmId=%s device=%s window_size=%d < min=%d",
                    event.algorithmId(), event.deviceMasterKey(), window.size(), MIN_SAMPLE_SIZE));
        }

        // 最新一行视为"当前调用"，前面 WINDOW_DAYS 天的作为基线
        CallLogRepository.CallLogRow newest = window.get(window.size() - 1);
        int baselineSize = window.size() - 1;
        long baselineFailures = window.subList(0, baselineSize).stream()
                .filter(r -> r.resultCode() != 0)
                .count();
        double baselineRate = (double) baselineFailures / (double) baselineSize;
        int newestVal = newest.resultCode() != 0 ? 1 : 0;

        double z = computeZScore(baselineRate, baselineSize, newestVal);

        if (Math.abs(z) > zscoreThreshold) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.CALL_PATTERN_ANOMALY,
                    String.format(
                            "调用模式异常：algorithmId=%s device=%s baseline_rate=%.4f baseline_size=%d "
                                    + "newest_result_code=%d z=%.4f > threshold=%.4f",
                            event.algorithmId(), event.deviceMasterKey(), baselineRate, baselineSize,
                            newest.resultCode(), z, zscoreThreshold)
            );
        }

        return TransformerResult.pass(String.format(
                "调用模式在阈值内：algorithmId=%s device=%s baseline_rate=%.4f z=%.4f threshold=%.4f",
                event.algorithmId(), event.deviceMasterKey(), baselineRate, z, zscoreThreshold));
    }

    /**
     * 计算 z-score。
     *
     * <ul>
     *   <li>基线失败率 0、当前失败 → 999.0（异常放大，杜绝"清白基线 → 第一次失败"漏报）</li>
     *   <li>基线失败率 0、当前成功 → 0.0</li>
     *   <li>基线为空 → 0.0（防御性；窗口判定已在上面挡过）</li>
     *   <li>其他 → (newest - baselineRate) / sqrt(baselineRate * (1 - baselineRate) / n)
     *       （二项分布近似标准差）</li>
     * </ul>
     */
    double computeZScore(double baselineRate, int baselineSize, int newestVal) {
        if (baselineSize == 0) {
            return 0.0;
        }
        if (baselineRate == 0.0 && newestVal == 1) {
            return 999.0;
        }
        if (baselineRate == 0.0 && newestVal == 0) {
            return 0.0;
        }
        double stddev = Math.sqrt(baselineRate * (1.0 - baselineRate) / baselineSize);
        if (stddev == 0.0) {
            return newestVal == 0 ? 0.0 : 999.0;
        }
        return (newestVal - baselineRate) / stddev;
    }

    /** 测试 / 健康检查用：当前阈值。 */
    public double getZscoreThreshold() {
        return zscoreThreshold;
    }
}
