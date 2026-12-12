package com.cf.deviceairegistry.transformer;

import com.cf.deviceairegistry.event.Event;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 算法白名单 Transformer —— M2 守门链的**第一道**硬性拒收节点。
 *
 * <p>医院信息科维护一份"已在我院做过验证 + 准入登记"的 AI 算法清单（vendors、模型名、
 * 版本号、批准时间），存放在 <code>config/ai_whitelist.json</code>。厂商推送过来的
 * {@code event.algorithmId} 若不在白名单 → 拒收入 DLQ，避免来源不明的算法 / 冒名厂商
 * 借道入库。</p>
 *
 * <p>关键点：</p>
 * <ul>
 *   <li>白名单 JSON 在 {@code @PostConstruct} 阶段一次性加载到内存（运行期不变更）</li>
 *   <li>查表复杂度 O(1)：HashMap 持有 algorithmId → 元数据</li>
 *   <li>JSON 字段缺失或文件不可读 → 启动期 fail-fast（让运维立刻知道白名单没配好）</li>
 *   <li>命中白名单后会把元数据 vendor / model / version 透传进 reason，便于链路日志
 *       排查"哪个厂哪个版本被准入"</li>
 *   <li>加载方式与 {@link com.cf.deviceairegistry.pipeline.PipelineManager} 保持一致：
 *       直接走工作目录相对路径（{@code Files.newInputStream(Path.of(configPath))}），
 *       避免 classpath: 前缀在测试或 jar 部署时找不到</li>
 * </ul>
 *
 * <p>由 Task 5 落盘；对应 pipeline.yaml 里的
 * {@code com.cf.deviceairegistry.transformer.WhitelistTransformer}。</p>
 */
@Component
public class WhitelistTransformer implements Transformer {

    private static final Logger log = LoggerFactory.getLogger(WhitelistTransformer.class);

    private final String whitelistPath;
    private final ObjectMapper mapper = new ObjectMapper();

    /** algorithmId → 元数据（vendor / model / version / approved_at）。 */
    private final Map<String, WhitelistEntry> whitelist = new HashMap<>();

    public WhitelistTransformer(@Value("${app.ai.whitelist:config/ai_whitelist.json}") String whitelistPath) {
        this.whitelistPath = whitelistPath;
    }

    @PostConstruct
    void loadWhitelist() throws IOException {
        Path p = Path.of(whitelistPath);
        if (!Files.exists(p)) {
            throw new IllegalStateException("WhitelistTransformer: 白名单文件不存在：" + p.toAbsolutePath()
                    + "（请在 application.yml 设置 app.ai.whitelist 或在 config/ 下放 ai_whitelist.json）");
        }
        try (InputStream in = Files.newInputStream(p)) {
            JsonNode root = mapper.readTree(in);
            JsonNode arr = root.get("entries");
            if (arr == null || !arr.isArray()) {
                throw new IllegalStateException("ai_whitelist.json 缺少顶层 entries 数组：" + p.toAbsolutePath());
            }
            int count = 0;
            Iterator<JsonNode> it = arr.elements();
            while (it.hasNext()) {
                JsonNode n = it.next();
                String algoId = textOrNull(n, "algorithm_id");
                if (algoId == null || algoId.isBlank()) {
                    throw new IllegalStateException("ai_whitelist.json 某条 entry 缺 algorithm_id");
                }
                whitelist.put(algoId, new WhitelistEntry(
                        algoId,
                        textOrNull(n, "vendor"),
                        textOrNull(n, "model"),
                        textOrNull(n, "version"),
                        textOrNull(n, "approved_at")
                ));
                count++;
            }
            if (count == 0) {
                throw new IllegalStateException("ai_whitelist.json 至少要 1 条 entry，0 条不允许启动");
            }
            log.info("WhitelistTransformer 加载完成：path={} entries={}", p.toAbsolutePath(), count);
        }
    }

    @Override
    public TransformerResult execute(Event event) {
        if (event == null || event.algorithmId() == null || event.algorithmId().isBlank()) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.ALGORITHM_NOT_REGISTERED,
                    "algorithmId 为空"
            );
        }
        WhitelistEntry hit = whitelist.get(event.algorithmId());
        if (hit == null) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.ALGORITHM_NOT_REGISTERED,
                    "algorithmId 未在白名单：" + event.algorithmId()
            );
        }
        return TransformerResult.pass(String.format(
                "白名单命中：vendor=%s model=%s version=%s approved_at=%s",
                nullSafe(hit.vendor()), nullSafe(hit.model()),
                nullSafe(hit.version()), nullSafe(hit.approvedAt())
        ));
    }

    /** 测试 / 健康检查用：当前白名单里有几条。 */
    public int size() {
        return whitelist.size();
    }

    /** 测试用：判断某 algorithmId 是否在白名单。 */
    public boolean contains(String algorithmId) {
        return algorithmId != null && whitelist.containsKey(algorithmId);
    }

    private static String textOrNull(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return (v == null || v.isNull()) ? null : v.asText();
    }

    private static String nullSafe(String s) {
        return s == null ? "-" : s;
    }

    /** 白名单条目。 */
    public record WhitelistEntry(
            String algorithmId,
            String vendor,
            String model,
            String version,
            String approvedAt
    ) {}
}
