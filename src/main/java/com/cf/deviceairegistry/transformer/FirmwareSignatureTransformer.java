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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * 固件签名 / 已登记 hash 守门 Transformer —— M2 守门链的第三道硬性拒收节点。
 *
 * <p>逻辑：</p>
 * <ol>
 *   <li>仅当 {@code event.changeType == "firmware_push"} 触发；其余类型（algorithm_update / rollback）
 *       直接放行（这些是参数级变更，签名机制不适用）</li>
 *   <li>查 {@code config/firmware_hashes.json}：{@code algorithm_id → 已登记 hash 集合}。
 *       一个算法可能登记过多个历史 hash（多次合规升级）</li>
 *   <li>命中规则：
 *       <ul>
 *         <li>event.firmwareHash 为空 / null / "EMPTY" → DLQ（FIRMWARE_HASH_MISSING）</li>
 *         <li>algorithm_id 在白名单内但 hash 不在 approved_hashes → DLQ（FIRMWARE_HASH_MISSING）</li>
 *         <li>algorithm_id 不在白名单 → DLQ（FIRMWARE_HASH_MISSING，reason 点名 "algorithmId 未登记"）</li>
 *         <li>algorithm_id 在 + hash 在 → 放行（reason 透传登记条目数）</li>
 *       </ul>
 *   </li>
 * </ol>
 *
 * <p>加载方式与 WhitelistTransformer 一致：直接走工作目录相对路径
 * （{@code Files.newInputStream(Path.of(...))}），避免 classpath: 前缀在 jar 部署或
 * surefire 工作目录变化时找不到。文件缺失或 0 条记录时 fail-fast
 * （与 WhitelistTransformer 同等严格：缺签名白名单 = 守门链失效）。</p>
 */
@Component
public class FirmwareSignatureTransformer implements Transformer {

    private static final Logger log = LoggerFactory.getLogger(FirmwareSignatureTransformer.class);

    /** 触发本 transformer 校验的 change_type 枚举值。 */
    public static final String FIRMWARE_PUSH = "firmware_push";

    private final String firmwareHashesPath;
    private final ObjectMapper mapper = new ObjectMapper();

    /** algorithm_id → 已登记 hash 集合（一次合规升级登记一个 hash）。 */
    private final Map<String, Set<String>> firmwareHashes = new HashMap<>();

    public FirmwareSignatureTransformer(
            @Value("${app.firmware.hashes:config/firmware_hashes.json}") String firmwareHashesPath) {
        this.firmwareHashesPath = firmwareHashesPath;
    }

    @PostConstruct
    void loadFirmwareHashes() throws IOException {
        Path p = Path.of(firmwareHashesPath);
        if (!Files.exists(p)) {
            throw new IllegalStateException("FirmwareSignatureTransformer: 固件 hash 白名单文件不存在："
                    + p.toAbsolutePath()
                    + "（请在 application.yml 设置 app.firmware.hashes 或在 config/ 下放 firmware_hashes.json）");
        }
        try (InputStream in = Files.newInputStream(p)) {
            JsonNode root = mapper.readTree(in);
            JsonNode arr = root.get("entries");
            if (arr == null || !arr.isArray()) {
                throw new IllegalStateException("firmware_hashes.json 缺少顶层 entries 数组：" + p.toAbsolutePath());
            }
            int algoCount = 0;
            int hashCount = 0;
            Iterator<JsonNode> it = arr.elements();
            while (it.hasNext()) {
                JsonNode n = it.next();
                String algoId = textOrNull(n, "algorithm_id");
                if (algoId == null || algoId.isBlank()) {
                    throw new IllegalStateException("firmware_hashes.json 某条 entry 缺 algorithm_id");
                }
                JsonNode hashes = n.get("approved_hashes");
                if (hashes == null || !hashes.isArray()) {
                    throw new IllegalStateException(
                            "firmware_hashes.json entry " + algoId + " 缺 approved_hashes 数组");
                }
                Set<String> set = new HashSet<>();
                Iterator<JsonNode> hit = hashes.elements();
                while (hit.hasNext()) {
                    String h = hit.next().asText();
                    if (h != null && !h.isBlank()) {
                        set.add(h);
                    }
                }
                if (set.isEmpty()) {
                    throw new IllegalStateException(
                            "firmware_hashes.json entry " + algoId + " 的 approved_hashes 不能为空");
                }
                firmwareHashes.put(algoId, Collections.unmodifiableSet(set));
                algoCount++;
                hashCount += set.size();
            }
            if (algoCount == 0) {
                throw new IllegalStateException("firmware_hashes.json 至少要 1 条 entry，0 条不允许启动");
            }
            log.info("FirmwareSignatureTransformer 加载完成：path={} algorithms={} hashes={}",
                    p.toAbsolutePath(), algoCount, hashCount);
        }
    }

    @Override
    public TransformerResult execute(Event event) {
        if (event == null) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.FIRMWARE_HASH_MISSING,
                    "event 为空"
            );
        }
        // 只对 firmware_push 触发；其它 change_type 直接放行
        if (!FIRMWARE_PUSH.equals(event.changeType())) {
            return TransformerResult.pass(
                    "非 firmware_push 跳过签名校验：changeType=" + event.changeType());
        }
        if (event.algorithmId() == null || event.algorithmId().isBlank()) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.FIRMWARE_HASH_MISSING,
                    "algorithmId 为空，无法查固件 hash 白名单"
            );
        }
        if (event.firmwareHash() == null || event.firmwareHash().isBlank()) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.FIRMWARE_HASH_MISSING,
                    "firmware_push 缺 firmware_hash：algorithmId=" + event.algorithmId()
            );
        }
        Set<String> approved = firmwareHashes.get(event.algorithmId());
        if (approved == null) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.FIRMWARE_HASH_MISSING,
                    "algorithmId 未登记固件 hash：algorithmId=" + event.algorithmId()
            );
        }
        if (!approved.contains(event.firmwareHash())) {
            return TransformerResult.reject(
                    TransformerResult.DlqReason.FIRMWARE_HASH_MISSING,
                    String.format("firmware_hash 未登记：algorithmId=%s hash=%s approvedCount=%d",
                            event.algorithmId(), event.firmwareHash(), approved.size())
            );
        }
        return TransformerResult.pass(String.format(
                "固件 hash 已登记：algorithmId=%s hash=%s approvedCount=%d",
                event.algorithmId(), event.firmwareHash(), approved.size()));
    }

    /** 测试 / 健康检查用：当前已登记的 algorithm 数量。 */
    public int algorithmCount() {
        return firmwareHashes.size();
    }

    /** 测试用：判断某 algorithmId 是否在固件 hash 表中。 */
    public boolean containsAlgorithm(String algorithmId) {
        return algorithmId != null && firmwareHashes.containsKey(algorithmId);
    }

    private static String textOrNull(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return (v == null || v.isNull()) ? null : v.asText();
    }
}
