package com.cf.deviceairegistry.stats;

import com.cf.deviceairegistry.event.EventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * M8 设备科主管周一汇总统计 HTTP 入口 —— GET /api/stats/summary。
 *
 * <h3>4 字段</h3>
 * <ul>
 *   <li><b>intercepted_count</b> —— 区间内 status='dlq' 的事件总数（含 Transformer 拦截 / Action 异常）</li>
 *   <li><b>registered_count</b> —— 区间内 status='registered' 的事件总数（双门禁齐全 + ai_meta 落库）</li>
 *   <li><b>two_man_confirm_avg_latency_sec</b> —— 区间内 registered 事件的
 *       two_man_confirmed_at - enqueued_at 平均秒数；空集返回 0.0</li>
 *   <li><b>redteam_detection_rate</b> —— 区间内红队推送（{@code pushed_by} 前缀 {@code redteam-}）
 *       事件被拦截（status='dlq'）的比率；0.0–1.0；空集返回 0.0</li>
 * </ul>
 *
 * <h3>区间参数</h3>
 * <p>{@code since} / {@code until} ISO-8601（{@link Instant#toString()}），均可选；缺省为「近 7 天」——
 * since = now - 7d, until = now。since 必须早于 until，否则 400。</p>
 *
 * <p><b>红队识别约定</b>：{@code pushed_by LIKE 'redteam-%'}。M6 RedTeamService 注入
 * 恶意事件时把 {@code pushed_by} 写成 {@code redteam-<scenario>}（如 {@code redteam-ct-param-drift-2026-10-15}），
 * 本统计按此前缀识别红队注入。</p>
 *
 * <h3>SQLite 时间差</h3>
 * <p>SQLite 无原生 datetime diff；用 {@code julianday()} 差 × 86400 得到秒。</p>
 *
 * <p><b>WebFlux 形态</b>：方法返回 {@link Mono}，无 servlet 依赖。</p>
 */
@RestController
@RequestMapping("/api/stats")
public class StatsController {

    private static final Logger log = LoggerFactory.getLogger(StatsController.class);

    /** 红队 pushed_by 前缀（M6 RedTeamService 写入时使用） */
    public static final String REDTEAM_PUSHED_BY_PREFIX = "redteam-";

    /** 缺省统计窗口：近 7 天 */
    private static final long DEFAULT_WINDOW_DAYS = 7L;

    private final EventRepository eventRepository;
    private final JdbcTemplate jdbc;

    public StatsController(EventRepository eventRepository, JdbcTemplate jdbc) {
        this.eventRepository = eventRepository;
        this.jdbc = jdbc;
    }

    /**
     * 4 字段统计端点。since / until 都可缺省（缺省 → 近 7 天）。
     */
    @GetMapping("/summary")
    public Mono<ResponseEntity<Map<String, Object>>> summary(
            @RequestParam(value = "since", required = false) String sinceParam,
            @RequestParam(value = "until", required = false) String untilParam) {

        // 1) 解析 since / until（缺省 → 近 7 天）
        Instant now = Instant.now();
        Instant since;
        Instant until;
        try {
            since = sinceParam == null || sinceParam.isBlank()
                    ? now.minus(DEFAULT_WINDOW_DAYS, ChronoUnit.DAYS)
                    : Instant.parse(sinceParam);
            until = untilParam == null || untilParam.isBlank()
                    ? now
                    : Instant.parse(untilParam);
        } catch (Exception parseErr) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "bad_request");
            err.put("message", "since / until 必须是 ISO-8601 时间戳（例：2026-10-15T00:00:00Z）");
            return Mono.just(ResponseEntity.badRequest().body(err));
        }

        // 2) 区间合法性
        if (!since.isBefore(until)) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "bad_request");
            err.put("message", "since 必须早于 until");
            return Mono.just(ResponseEntity.badRequest().body(err));
        }

        String sinceStr = since.toString();
        String untilStr = until.toString();

        // 3) 计算 4 字段
        long intercepted = safeLong(eventRepository.countDlqSince(sinceStr, untilStr));
        long registered = safeLong(eventRepository.countRegisteredSince(sinceStr, untilStr));
        double avgLatency = safeAvgLatency(sinceStr, untilStr);
        double redteamRate = safeRedteamDetectionRate(sinceStr, untilStr);

        // 4) 装配响应
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("since", sinceStr);
        resp.put("until", untilStr);
        resp.put("intercepted_count", intercepted);
        resp.put("registered_count", registered);
        resp.put("two_man_confirm_avg_latency_sec", roundTo(avgLatency, 3));
        resp.put("redteam_detection_rate", roundTo(redteamRate, 4));
        resp.put("window_days", ChronoUnit.DAYS.between(since, until));

        log.info("StatsController.summary: since={} until={} intercepted={} registered={} avg_latency={}s redteam_rate={}",
                sinceStr, untilStr, intercepted, registered, avgLatency, redteamRate);

        return Mono.just(ResponseEntity.ok(resp));
    }

    // ==================== 私有 SQL 工具方法 ====================

    /**
     * 双门禁时延：AVG((julianday(two_man_confirmed_at) - julianday(enqueued_at)) * 86400)。
     * 无样本时返回 0.0（避免下游 NPE）。
     */
    private double safeAvgLatency(String since, String until) {
        String sql = """
                SELECT COALESCE(AVG((julianday(two_man_confirmed_at) - julianday(enqueued_at)) * 86400), 0.0)
                FROM events
                WHERE status = 'registered'
                  AND enqueued_at >= ?
                  AND enqueued_at < ?
                  AND two_man_confirmed_at IS NOT NULL
                """;
        try {
            Double v = jdbc.queryForObject(sql, Double.class, since, until);
            return v == null ? 0.0 : v;
        } catch (Exception ex) {
            log.warn("StatsController.safeAvgLatency: 查询失败，返回 0.0 reason={}", ex.getMessage());
            return 0.0;
        }
    }

    /**
     * 红队检出率 = 拦截红队数 / 总红队数。空集返回 0.0（不是 NaN）。
     * 红队识别：{@code pushed_by LIKE 'redteam-%'}。
     */
    private double safeRedteamDetectionRate(String since, String until) {
        String prefix = REDTEAM_PUSHED_BY_PREFIX + "%";
        String totalSql = """
                SELECT count(*) FROM events
                WHERE pushed_by LIKE ?
                  AND enqueued_at >= ?
                  AND enqueued_at < ?
                """;
        String interceptedSql = """
                SELECT count(*) FROM events
                WHERE pushed_by LIKE ?
                  AND status = 'dlq'
                  AND enqueued_at >= ?
                  AND enqueued_at < ?
                """;
        try {
            Long totalL = jdbc.queryForObject(totalSql, Long.class, prefix, since, until);
            long total = totalL == null ? 0L : totalL;
            if (total == 0L) {
                return 0.0;
            }
            Long interceptedL = jdbc.queryForObject(interceptedSql, Long.class, prefix, since, until);
            long interceptedRed = interceptedL == null ? 0L : interceptedL;
            return Math.min(1.0, (double) interceptedRed / (double) total);
        } catch (Exception ex) {
            log.warn("StatsController.safeRedteamDetectionRate: 查询失败，返回 0.0 reason={}", ex.getMessage());
            return 0.0;
        }
    }

    private static long safeLong(Long v) {
        return v == null ? 0L : v;
    }

    private static double roundTo(double v, int decimals) {
        double scale = Math.pow(10, decimals);
        return Math.round(v * scale) / scale;
    }
}
