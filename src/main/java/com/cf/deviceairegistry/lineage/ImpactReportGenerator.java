package com.cf.deviceairegistry.lineage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * M10 lineage —— 把 {@link LineageDag} 落盘成 Markdown 报告 + 4 列 CSV。
 *
 * <h3>产物</h3>
 * <ul>
 *   <li>{@code reports/lineage/{trace_id}.md} —— 人读视图：trace 元信息 +
 *       检查清单（4 列表格，按 performed_at 升序）+ 联通分量清单</li>
 *   <li>{@code reports/lineage/{trace_id}.csv} —— 业务/审计可消费：4 列
 *       <code>exam_id, report_id, ai_reconstruct_flag, performed_at</code></li>
 * </ul>
 *
 * <h3>红线（强制）</h3>
 * <p>写入<strong>前</strong>+ 写入<strong>后</strong>，各做一次断言 —— 报告文本里
 * 出现 {@code patient_name} / {@code id_card} / {@code phone} 字段名即抛
 * {@link IllegalStateException}。这层断言防止后续 task / 拼装逻辑误把患者标识
 * 塞进报告（脱敏事故比 lineage 报告本身更重要）。</p>
 *
 * <h3>配置</h3>
 * <ul>
 *   <li>{@code app.lineage.reports-dir} —— 报告根目录（默认 {@code reports/lineage}）</li>
 *   <li>Bean 构造时自动创建目录（{@code Files.createDirectories}），失败仅记 WARN（不影响 lineage 主流程）</li>
 * </ul>
 *
 * <h3>线程安全</h3>
 * <p>无状态（仅持有目录路径），Spring 单例即可；{@link #generate} 内部全部为局部变量。</p>
 */
@Component
public class ImpactReportGenerator {

    private static final Logger log = LoggerFactory.getLogger(ImpactReportGenerator.class);

    /**
     * 红线：报告<strong>禁止</strong>包含的字段名（不区分大小写）。任一命中即抛
     * {@link IllegalStateException}，避免脱敏事故流入下游。
     */
    private static final List<String> RED_LINE_FIELDS = List.of(
            "patient_name", "id_card", "phone");

    private final Path reportsDir;

    public ImpactReportGenerator(
            @Value("${app.lineage.reports-dir:reports/lineage}") String reportsDirProp) {
        this.reportsDir = Paths.get(reportsDirProp);
        try {
            Files.createDirectories(this.reportsDir);
        } catch (IOException e) {
            log.warn("ImpactReportGenerator 创建 reports 目录失败：{}（path={}）— 不影响 lineage 主流程",
                    e.toString(), this.reportsDir);
        }
    }

    /**
     * 生成 lineage 报告。返回 Markdown 报告路径（CSV 与之同 stem）。
     *
     * @param traceId 本次追溯的 trace_id（写入文件名 + 报告正文）
     * @param dag     {@link LineageDagBuilder#buildLineage} 的输出
     * @return 生成的 .md 路径
     * @throws IllegalArgumentException {@code traceId} 或 {@code dag} 为空时
     * @throws IllegalStateException    报告含红线字段时，或写盘 / 读回失败时
     */
    public Path generate(String traceId, LineageDag dag) {
        if (traceId == null || traceId.isBlank()) {
            throw new IllegalArgumentException("generate: traceId 必传");
        }
        if (dag == null) {
            throw new IllegalArgumentException("generate: dag 必传");
        }

        Path mdPath = reportsDir.resolve(traceId + ".md");
        Path csvPath = reportsDir.resolve(traceId + ".csv");

        String md = renderMarkdown(traceId, dag);
        String csv = renderCsv(dag);

        // 写入前断言
        assertNoRedLine(md, traceId, ".md");
        assertNoRedLine(csv, traceId, ".csv");

        try {
            Files.writeString(mdPath, md, StandardCharsets.UTF_8);
            Files.writeString(csvPath, csv, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "ImpactReportGenerator 写入失败：traceId=" + traceId, e);
        }

        // 写入后再断言一次（防文件系统 / 字符集转换注入）
        try {
            assertNoRedLine(Files.readString(mdPath, StandardCharsets.UTF_8), traceId, ".md");
            assertNoRedLine(Files.readString(csvPath, StandardCharsets.UTF_8), traceId, ".csv");
        } catch (IOException e) {
            throw new IllegalStateException(
                    "ImpactReportGenerator 读回校验失败：traceId=" + traceId, e);
        }

        log.info("lineage 报告已生成：md={} csv={}（nodes={} edges={} components={} examRows={}）",
                mdPath, csvPath,
                dag.nodes().size(), dag.edges().size(),
                dag.components().size(), dag.examRows().size());

        return mdPath;
    }

    /**
     * 渲染 Markdown 报告（人读视图）。
     */
    private String renderMarkdown(String traceId, LineageDag dag) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Lineage 影响面追溯报告\n\n");
        sb.append("- trace_id: `").append(traceId).append("`\n");
        sb.append("- algorithm_id: `").append(dag.algorithmId()).append("`\n");
        sb.append("- device_master_key: `").append(dag.deviceMasterKey()).append("`\n");
        sb.append("- 节点数: ").append(dag.nodes().size()).append("\n");
        sb.append("- 边数: ").append(dag.edges().size()).append("\n");
        sb.append("- 联通分量: ").append(dag.components().size()).append("\n\n");

        sb.append("## 检查清单（按 performed_at 升序）\n\n");
        sb.append("| exam_id | report_id | ai_reconstruct_flag | performed_at |\n");
        sb.append("| --- | --- | --- | --- |\n");

        // 排序：performed_at 升序（空值排到末尾）
        List<LineageDag.ExamRow> sorted = new ArrayList<>(dag.examRows());
        sorted.sort((a, b) -> {
            if (a.performedAt() == null && b.performedAt() == null) return 0;
            if (a.performedAt() == null) return 1;
            if (b.performedAt() == null) return -1;
            return a.performedAt().compareTo(b.performedAt());
        });
        for (var row : sorted) {
            sb.append("| ").append(safeCell(row.examId()))
              .append(" | ").append(safeCell(row.reportId()))
              .append(" | ").append(row.aiReconstructFlag() == null ? "" : row.aiReconstructFlag())
              .append(" | ").append(safeCell(row.performedAt()))
              .append(" |\n");
        }

        sb.append("\n## 联通分量\n\n");
        int i = 1;
        for (var comp : dag.components()) {
            sb.append(i++).append(". ").append(comp).append("\n");
        }
        return sb.toString();
    }

    /**
     * 渲染 CSV 报告（机器消费）。严格 4 列 + 头：<br>
     * {@code exam_id, report_id, ai_reconstruct_flag, performed_at}
     */
    private String renderCsv(LineageDag dag) {
        StringBuilder sb = new StringBuilder();
        sb.append("exam_id,report_id,ai_reconstruct_flag,performed_at\n");
        for (var row : dag.examRows()) {
            sb.append(csvCell(row.examId())).append(",")
              .append(csvCell(row.reportId())).append(",")
              .append(row.aiReconstructFlag() == null ? "" : row.aiReconstructFlag()).append(",")
              .append(csvCell(row.performedAt())).append("\n");
        }
        return sb.toString();
    }

    /**
     * CSV 单字段：含逗号 / 引号 / 换行时用引号包，内嵌引号 {@code "} 转义为 {@code ""}。
     */
    private static String csvCell(String v) {
        if (v == null) return "";
        if (v.indexOf(',') < 0 && v.indexOf('"') < 0
                && v.indexOf('\n') < 0 && v.indexOf('\r') < 0) {
            return v;
        }
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    /**
     * Markdown 单元格：去掉管道符与换行（避免破坏表格）。
     */
    private static String safeCell(String v) {
        if (v == null) return "";
        return v.replace("|", "\\|").replace("\n", " ").replace("\r", " ");
    }

    /**
     * 红线断言（包内可见，便于单元测试直接验证断言函数）。
     *
     * @throws IllegalStateException 报告含 {@code patient_name} / {@code id_card} / {@code phone} 时
     */
    static void assertNoRedLine(String content, String traceId, String ext) {
        if (content == null) return;
        String lower = content.toLowerCase();
        for (String field : RED_LINE_FIELDS) {
            if (lower.contains(field)) {
                throw new IllegalStateException(
                        "ImpactReportGenerator 红线命中：traceId=" + traceId
                                + " ext=" + ext + " field=" + field
                                + "（报告**禁止**含患者标识字段名）");
            }
        }
    }

    /** 暴露给测试 / 调试。 */
    public Path currentReportsDir() { return reportsDir; }

    /** 暴露给测试 / 调试。 */
    public static List<String> redLineFields() { return List.copyOf(RED_LINE_FIELDS); }
}
