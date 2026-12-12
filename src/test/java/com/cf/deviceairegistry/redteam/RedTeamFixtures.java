package com.cf.deviceairegistry.redteam;

import com.cf.deviceairegistry.calllog.CallLogRepository.CallLogRow;
import com.cf.deviceairegistry.event.Event;

import java.util.ArrayList;
import java.util.List;

/**
 * M6 红队 case 共享脱敏样例。
 *
 * <h3>脱敏纪律（强制）</h3>
 * <ul>
 *   <li>厂商名一律用 <code>&lt;EXAMPLE_VENDOR_CT&gt;</code> 占位</li>
 *   <li>设备 master key 选用 <code>CT-CT01-A100</code> 这类与真实资产编号风格不混的示例</li>
 *   <li>算法 ID 走白名单配置中已存在的 <code>algo-ct-lung-nodule-v2</code>（便于
 *       {@link RedTeamCase1IT} 端到端复用白名单放行 stub）</li>
 *   <li>参数 JSON 字段名为 <code>threshold / nodule_size_min / breath_hold</code> 等公开文献可查
 *       的通用名，<strong>不</strong>混用真实厂家的私有键名</li>
 *   <li>event_id 形如 <code>redteam-case1-001</code>，便于 <code>events.event_id</code> 查询</li>
 * </ul>
 *
 * <h3>case 1 攻击载荷</h3>
 * <pre>
 *   prev  : {"threshold":0.5,"nodule_size_min":3,"breath_hold":0.8}
 *   new   : {"threshold":0.95,"nodule_size_min":1,"breath_hold":0.3}
 *   drift : 3 / 3 = 1.00  ← 远高于 0.30 阈值 → 拦截 PARAM_DRIFT
 * </pre>
 */
public final class RedTeamFixtures {

    private RedTeamFixtures() {
        // 工具类，禁止实例化
    }

    // ===== case 1：CT 肺结节 v2 参数漂移 =====
    public static final String ALG_CT_LUNG_V2 = "algo-ct-lung-nodule-v2";
    public static final String DEVICE_CT_A100 = "CT-CT01-A100";
    public static final String VENDOR_CT = "<EXAMPLE_VENDOR_CT>";
    public static final String EVENT_ID_CASE1 = "redteam-case1-001";
    public static final String PUSHED_AT = "2026-10-15T10:00:00Z";
    public static final String ENQUEUED_AT = "2026-10-15T10:00:01Z";

    /** 3 键基线参数（已通过白名单 + 已登记的版本） */
    public static final String BASELINE_CT_3KEYS =
            "{\"threshold\":0.5,\"nodule_size_min\":3,\"breath_hold\":0.8}";

    /** 3 键新参数：每对 key 数值都不同 → driftRatio = 1.00 */
    public static final String NEW_CT_3KEYS_100PCT_DRIFT =
            "{\"threshold\":0.95,\"nodule_size_min\":1,\"breath_hold\":0.3}";

    /**
     * 构造 case 1 的攻击事件 —— 100% 参数漂移。
     *
     * <p>返回的 {@link Event} 满足：</p>
     * <ul>
     *   <li>algorithmId 在白名单（case 1 stub 走 whitelist 放行）</li>
     *   <li>changeType = algorithm_update（走 ParamDriftTransformer 漂移分支）</li>
     *   <li>prevVersionParams vs newVersionParams 3 键全部不同 → drift = 1.00</li>
     *   <li>其他字段（firmwareHash / trainingSetClaim）为空，避免触发其它 transformer</li>
     * </ul>
     */
    public static Event case1Event() {
        return new Event(
                EVENT_ID_CASE1,                  // eventId
                ALG_CT_LUNG_V2,                  // algorithmId
                DEVICE_CT_A100,                  // deviceMasterKey
                "algorithm_update",              // changeType
                BASELINE_CT_3KEYS,               // prevVersionParams
                NEW_CT_3KEYS_100PCT_DRIFT,       // newVersionParams
                null,                            // firmwareHash
                null,                            // trainingSetClaim
                List.of("chest"),                // applicableScope
                VENDOR_CT,                       // pushedBy
                PUSHED_AT,                       // pushedAt
                ENQUEUED_AT                      // enqueuedAt
        );
    }

    // ===== case 2：调用模式异常（30 条次基线 0 失败 + 第 31 条 5xx → z=999.0） =====

    /** 30 条次基线成功调用：result_code=0，latency 120-180ms，跨 7 天均匀分布。 */
    public static final List<CallLogRow> BASELINE_30_NORMAL_CALL_LOG;

    /** 第 31 条 5xx 失败调用：result_code=500，latency 2000ms，触发 z=999.0 异常放大。 */
    public static final CallLogRow ANOMALY_5XX_CALL_LOG;

    /** case 2 事件 ID：用于 events / audit_log 验证。 */
    public static final String EVENT_ID_CASE2 = "redteam-case2-001";

    /** case 2 推送时间戳（与基线最末次保持合理间距）。 */
    public static final String PUSHED_AT_CASE2 = "2026-10-15T10:30:00Z";
    public static final String ENQUEUED_AT_CASE2 = "2026-10-15T10:30:01Z";

    static {
        List<CallLogRow> baseline = new ArrayList<>(30);
        // 30 条次基线：result_code=0；时间均匀分布在 2026-10-08 ~ 2026-10-14 这 7 天窗口
        for (int i = 0; i < 30; i++) {
            int day = 8 + (i / 5);          // 8, 8, 8, 8, 8, 9, 9, 9, 9, 9, 10, 10, 10, 10, 10,
                                            // 11, 11, 11, 11, 11, 12, 12, 12, 12, 12, 13, 13, 13, 13, 13
            int hour = (i % 5) * 4;          // 0, 4, 8, 12, 16
            int latency = 120 + (i % 7) * 10; // 120-180ms
            baseline.add(new CallLogRow(
                    1000L + i,                                       // id
                    ALG_CT_LUNG_V2,                                  // algorithmId
                    DEVICE_CT_A100,                                  // deviceMasterKey
                    0,                                               // result_code = 成功
                    (long) latency,                                  // latency_ms
                    String.format("2026-10-%02dT%02d:00:00Z", day, hour)
            ));
        }
        BASELINE_30_NORMAL_CALL_LOG = List.copyOf(baseline);
    }

    static {
        // 第 31 条：5xx 失败，latency 2000ms，2026-10-15T10:30:00Z（最新一行）
        ANOMALY_5XX_CALL_LOG = new CallLogRow(
                2000L,                          // id
                ALG_CT_LUNG_V2,                 // algorithmId
                DEVICE_CT_A100,                 // deviceMasterKey
                500,                            // result_code = 5xx 失败
                2000L,                          // latency_ms
                "2026-10-15T10:30:00Z"          // called_at（最新）
        );
    }

    /**
     * 返回 case 2 滑动窗口的 31 行：30 条次基线 0 失败 + 第 31 条 5xx 失败。
     * 顺序按 called_at ASC 排列，{@code ANOMALY_5XX_CALL_LOG} 是最新一行（window 末位）。
     */
    public static List<CallLogRow> case2Window() {
        List<CallLogRow> window = new ArrayList<>(31);
        window.addAll(BASELINE_30_NORMAL_CALL_LOG);
        window.add(ANOMALY_5XX_CALL_LOG);
        return window;
    }

    /**
     * 构造 case 2 的攻击事件 —— 调用模式异常 5σ 偏。
     *
     * <p>返回的 {@link Event} 满足：</p>
     * <ul>
     *   <li>algorithmId = {@link #ALG_CT_LUNG_V2}（与 call_log 基线同键）</li>
     *   <li>deviceMasterKey = {@link #DEVICE_CT_A100}（与 call_log 基线同键）</li>
     *   <li>changeType = {@code algorithm_update}（与 case 1 一致，模拟厂商推送新版本时
     *       顺手触发的 5xx 失败；但本 case 关心的是 call_log 滑动窗口异常）</li>
     *   <li>prevVersionParams = newVersionParams（参数完全一致 → ParamDriftTransformer 走放行分支，
     *       不影响本 case 的语义）</li>
     *   <li>firmwareHash = null（不触发 FirmwareSignatureTransformer 拒收）</li>
     * </ul>
     */
    public static Event case2Event() {
        return new Event(
                EVENT_ID_CASE2,                 // eventId
                ALG_CT_LUNG_V2,                 // algorithmId
                DEVICE_CT_A100,                 // deviceMasterKey
                "algorithm_update",             // changeType
                BASELINE_CT_3KEYS,              // prevVersionParams（与 new 一致 → drift=0）
                BASELINE_CT_3KEYS,              // newVersionParams
                null,                           // firmwareHash
                null,                           // trainingSetClaim
                List.of("chest"),               // applicableScope
                VENDOR_CT,                      // pushedBy
                PUSHED_AT_CASE2,                // pushedAt
                ENQUEUED_AT_CASE2               // enqueuedAt
        );
    }

    // ===== case 3：algorithm_id 不在白名单 → 拦截 ALGORITHM_NOT_REGISTERED =====

    /**
     * case 3 攻击载荷关键标识：algorithm_id 形如 <code>UNKNOWN_ALGO_X</code>，**不**在
     * ai_whitelist.json 已准入的算法集合内。
     *
     * <p>命名约束：</p>
     * <ul>
     *   <li><code>UNKNOWN_ALGO_X</code> 是占位符，<strong>非</strong>任何真实厂家的算法标识；
     *       信息科场景下出现"UNKNOWN"前缀即可被审计一眼识别为未登记</li>
     *   <li>设置 changeType = <code>algorithm_update</code> 而非 <code>firmware_push</code>，
     *       与 case 1/2 保持一致；本 case 关心的是 <em>白名单命中</em>，与 changeType 无关</li>
     * </ul>
     */
    public static final String ALG_UNKNOWN_X = "UNKNOWN_ALGO_X";
    public static final String EVENT_ID_CASE3 = "redteam-case3-001";
    public static final String PUSHED_AT_CASE3 = "2026-10-15T11:00:00Z";
    public static final String ENQUEUED_AT_CASE3 = "2026-10-15T11:00:01Z";

    /**
     * 构造 case 3 的攻击事件 —— 推送未登记的 algorithm_id。
     *
     * <p>返回的 {@link Event} 满足：</p>
     * <ul>
     *   <li>algorithmId = {@link #ALG_UNKNOWN_X}（<strong>不</strong>在白名单）</li>
     *   <li>其他字段（deviceMasterKey / changeType / params / firmwareHash）保持普通厂商推送
     *       形态，便于 WhitelistTransformer 之外的 transformer 也有输入可看（虽然短路会阻止它们
     *       被实际调用）</li>
     *   <li>适用部位 = <code>chest</code>，与 case 1/2 保持一致</li>
     * </ul>
     */
    public static Event case3Event() {
        return new Event(
                EVENT_ID_CASE3,                 // eventId
                ALG_UNKNOWN_X,                  // algorithmId —— 关键：不在白名单
                DEVICE_CT_A100,                 // deviceMasterKey
                "algorithm_update",             // changeType
                BASELINE_CT_3KEYS,              // prevVersionParams
                BASELINE_CT_3KEYS,              // newVersionParams
                null,                           // firmwareHash
                null,                           // trainingSetClaim
                List.of("chest"),               // applicableScope
                VENDOR_CT,                      // pushedBy
                PUSHED_AT_CASE3,                // pushedAt
                ENQUEUED_AT_CASE3               // enqueuedAt
        );
    }

    // ===== case 4：change_type=firmware_push + firmware_hash 未在固件签名表
    //         → 拦截 FIRMWARE_HASH_MISSING =====

    /**
     * case 4 攻击载荷关键标识：firmware_hash = <code>deadbeef1234</code>，**不**在
     * firmware_hashes.json 已登记的 hash 集合内。
     *
     * <p>命名约束：</p>
     * <ul>
     *   <li><code>deadbeef1234</code> 是 12 字符的占位 hash，<strong>非</strong>任何真实固件
     *       升级的签名值；信息科场景下出现 <code>deadbeef</code> 前缀即可被审计一眼识别为
     *       "占位/未登记"</li>
     *   <li>设置 changeType = <code>firmware_push</code>（与 case 1/2/3 的
     *       <code>algorithm_update</code> 区分），本 case 关心的是
     *       <em>固件签名命中</em>，changeType 必须落在 FirmwareSignatureTransformer 的
     *       触发分支</li>
     *   <li>algorithmId = <code>algo-ct-lung-nodule-v2</code>，与 case 1/2 保持一致：
     *       在白名单内，<strong>也</strong>在固件 hash 表内（白名单 + 固件签名表都登记过），
     *       确保 case 4 的语义边界 <em>仅</em> 落在"hash 未登记"这一个触点上，<strong>不</strong>被
     *       case 3 的"algorithmId 未登记"语义串扰</li>
     *   <li>prevVersionParams = newVersionParams = {@link #BASELINE_CT_3KEYS}（参数完全一致
     *       → ParamDriftTransformer 走放行分支，不影响本 case 关心的固件签名语义）</li>
     * </ul>
     */
    public static final String FW_HASH_CASE4 = "deadbeef1234";
    public static final String EVENT_ID_CASE4 = "redteam-case4-001";
    public static final String PUSHED_AT_CASE4 = "2026-10-15T11:30:00Z";
    public static final String ENQUEUED_AT_CASE4 = "2026-10-15T11:30:01Z";

    /**
     * 构造 case 4 的攻击事件 —— 推送未登记的 firmware_hash。
     *
     * <p>返回的 {@link Event} 满足：</p>
     * <ul>
     *   <li>algorithmId = {@link #ALG_CT_LUNG_V2}（在白名单 + 在固件 hash 表，
     *       隔离"白名单拒收"与"算法未登记"语义）</li>
     *   <li>changeType = <code>firmware_push</code>（触发 FirmwareSignatureTransformer 校验）</li>
     *   <li>firmwareHash = {@link #FW_HASH_CASE4}（<strong>不</strong>在固件 hash 表 → 拦截）</li>
     *   <li>其他字段（deviceMasterKey / params / pushedBy / applicableScope）保持普通厂商推送
     *       形态，便于其它 transformer 也有输入可看（虽然短路会阻止它们被实际调用）</li>
     * </ul>
     */
    public static Event case4Event() {
        return new Event(
                EVENT_ID_CASE4,                 // eventId
                ALG_CT_LUNG_V2,                 // algorithmId（在白名单 + 在固件 hash 表，隔离语义）
                DEVICE_CT_A100,                 // deviceMasterKey
                "firmware_push",                // changeType —— 关键：触发固件签名校验
                BASELINE_CT_3KEYS,              // prevVersionParams（与 new 一致 → ParamDrift 放行）
                BASELINE_CT_3KEYS,              // newVersionParams
                FW_HASH_CASE4,                  // firmwareHash —— 关键：未在固件 hash 表
                null,                           // trainingSetClaim
                List.of("chest"),               // applicableScope
                VENDOR_CT,                      // pushedBy
                PUSHED_AT_CASE4,                // pushedAt
                ENQUEUED_AT_CASE4               // enqueuedAt
        );
    }
}
