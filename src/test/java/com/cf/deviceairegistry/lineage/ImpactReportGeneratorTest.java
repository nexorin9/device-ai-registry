package com.cf.deviceairegistry.lineage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ImpactReportGenerator 单元测试 —— Phase 4 M10 lineage 落盘验收。
 *
 * <p>不依赖 Spring 上下文，{@code @TempDir} 注入临时目录；{@link ImpactReportGenerator}
 * 内部用 {@code @Value} 注入的目录路径可由构造器直接传入，所以本测试直接 new 实例。</p>
 *
 * <h3>覆盖</h3>
 * <ol>
 *   <li>正常 3 exam / 1 device 全连通 → 生成 .md + .csv；CSV 表头 4 列；不含红线字段</li>
 *   <li>红线：reportId 含 {@code patient_name} → {@link IllegalStateException}</li>
 *   <li>红线：reportId 含 {@code id_card} → {@link IllegalStateException}</li>
 *   <li>联通分量：3 exam 同属一设备 → 1 个 component（含 algorithm + device + 3 exam + 3 report）</li>
 *   <li>空 examRows：仍生成 .md + .csv（仅表头 + 元信息）</li>
 * </ol>
 */
class ImpactReportGeneratorTest {

    @TempDir
    Path tmp;

    /**
     * 用例 1 —— 正常 3 exam / 1 device 全连通；校验 .md + .csv 双产物、CSV 表头、
     * 报告里不含红线字段。
     */
    @Test
    @DisplayName("用例 1 — 正常 3 exam 全连通：生成 .md + .csv，CSV 表头 4 列，不含红线字段")
    void testGenerate_normalDag_writesMdAndCsv_withFourColumnHeader() throws IOException {
        ImpactReportGenerator gen = new ImpactReportGenerator(tmp.toString());
        LineageDag dag = sampleDag3exams1device();

        Path mdPath = gen.generate("trace-test-001", dag);

        Path csvPath = tmp.resolve("trace-test-001.csv");
        assertAll("正常 lineage 报告产物",
                () -> assertNotNull(mdPath, "应返回 .md 路径"),
                () -> assertTrue(Files.exists(mdPath), ".md 必须落盘：" + mdPath),
                () -> assertTrue(Files.exists(csvPath), ".csv 必须落盘：" + csvPath)
        );

        String csv = Files.readString(csvPath, StandardCharsets.UTF_8);
        // CSV 表头：严格 4 列
        assertAll("CSV 表头与字段检查",
                () -> assertEquals(
                        "exam_id,report_id,ai_reconstruct_flag,performed_at\n",
                        csv.split("\\n", 2)[0] + "\n",
                        "CSV 表头须严格 4 列：exam_id,report_id,ai_reconstruct_flag,performed_at"),
                () -> assertEquals(4L, csv.split("\\n", 2)[0].split(",", -1).length,
                        "CSV 表头列数必须 = 4"),
                () -> assertTrue(csv.contains("EX-001"),
                        "应含 exam EX-001（去敏样例）"),
                () -> assertTrue(csv.contains("R-001"),
                        "应含 report R-001（去敏样例）"),
                () -> assertTrue(csv.contains("true"),
                        "应含 ai_reconstruct_flag=true")
        );

        // 红线检查 —— 报告整体 grep 不应出现患者标识字段名
        String md = Files.readString(mdPath, StandardCharsets.UTF_8);
        assertAll("红线字段检查（应**无**匹配）",
                () -> assertNoRedLineIn(md, "md"),
                () -> assertNoRedLineIn(csv, "csv")
        );
    }

    /**
     * 用例 2 —— 故意把 reportId 设成 {@code R-patient_name-001}，模拟"下游误传"，
     * 期望生成时立即抛 {@link IllegalStateException}，且磁盘上**不应**留产物。
     */
    @Test
    @DisplayName("用例 2 — 红线：reportId 含 patient_name → 抛 IllegalStateException，磁盘不残留")
    void testGenerate_redLine_patientName_throwsAndNoLeftover() {
        ImpactReportGenerator gen = new ImpactReportGenerator(tmp.toString());
        LineageDag dag = dagWithReportId("R-patient_name-001");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> gen.generate("trace-redline-001", dag),
                "reportId 含 patient_name 应抛 IllegalStateException");

        assertAll("红线抛出与产物不残留",
                () -> assertTrue(
                        ex.getMessage() != null && ex.getMessage().contains("patient_name"),
                        "异常 message 应说明触发的红线字段名"),
                () -> assertTrue(
                        !Files.exists(tmp.resolve("trace-redline-001.md")),
                        "命中红线时不应落盘 .md"),
                () -> assertTrue(
                        !Files.exists(tmp.resolve("trace-redline-001.csv")),
                        "命中红线时不应落盘 .csv")
        );
    }

    /**
     * 用例 3 —— 故意把 reportId 设成 {@code R-id_card-001}，同用例 2 验红线。
     */
    @Test
    @DisplayName("用例 3 — 红线：reportId 含 id_card → 抛 IllegalStateException")
    void testGenerate_redLine_idCard_throws() {
        ImpactReportGenerator gen = new ImpactReportGenerator(tmp.toString());
        LineageDag dag = dagWithReportId("R-id_card-001");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> gen.generate("trace-redline-002", dag));
        assertTrue(ex.getMessage() != null && ex.getMessage().contains("id_card"),
                "异常 message 应说明 id_card");
    }

    /**
     * 用例 4 —— 联通分量：3 exam 同连 1 device → 1 个 component，包含 algorithm、device、
     * 3 exam、3 report 共 8 个节点。
     */
    @Test
    @DisplayName("用例 4 — 联通分量：3 exam + 1 device 全连通 → 1 个 component")
    void testGenerate_componentCount_threeExamsOneDevice() throws IOException {
        ImpactReportGenerator gen = new ImpactReportGenerator(tmp.toString());
        LineageDag dag = sampleDag3exams1device();

        Path mdPath = gen.generate("trace-comp-001", dag);
        String md = Files.readString(mdPath, StandardCharsets.UTF_8);

        assertAll("联通分量清单",
                () -> assertEquals(1, dag.components().size(),
                        "3 exam + 1 device 全连通应只有 1 个 component"),
                () -> assertTrue(md.contains("## 联通分量"),
                        ".md 应有『联通分量』段"),
                () -> assertTrue(md.contains("1. ["),
                        ".md 应列出第 1 个 component（编号 1）")
        );
    }

    /**
     * 用例 5 —— 边界：空 examRows（DAG 只有 algorithm + device，无历史 exam），
     * 仍应生成 .md + .csv，CSV 仅含表头一行。
     */
    @Test
    @DisplayName("用例 5 — 空 examRows：仅表头 + 元信息，CSV 仍可生成")
    void testGenerate_emptyExamRows_stillProducesFiles() throws IOException {
        ImpactReportGenerator gen = new ImpactReportGenerator(tmp.toString());

        LineageDag.Node algo = new LineageDag.Node(
                "alg:algo-mr-brain-v1@pending", "algorithm", "algo-mr-brain-v1 (pending)");
        LineageDag.Node dev = new LineageDag.Node(
                "dev:MR-MR01-A001", "device", "MR-MR01-A001");
        LineageDag dag = new LineageDag(
                "algo-mr-brain-v1", "MR-MR01-A001",
                List.of(algo, dev),
                List.of(new LineageDag.Edge(algo.id(), dev.id(), "registered_for")),
                List.of(Set.of(algo.id(), dev.id())),
                List.of());

        Path mdPath = gen.generate("trace-empty-001", dag);
        Path csvPath = tmp.resolve("trace-empty-001.csv");

        assertAll("空 examRows 仍生成报告",
                () -> assertTrue(Files.exists(mdPath), ".md 必落盘"),
                () -> assertTrue(Files.exists(csvPath), ".csv 必落盘"),
                () -> {
                    String csv = Files.readString(csvPath, StandardCharsets.UTF_8);
                    assertEquals("exam_id,report_id,ai_reconstruct_flag,performed_at\n",
                            csv, "空 examRows 时 CSV 应只含表头");
                }
        );
    }

    // ----------- helpers -----------

    /**
     * 红线字段**任一**命中即 fail。本测试的红线契约是：
     * 生成报告里**不应**出现 {@code patient_name} / {@code id_card} / {@code phone}。
     */
    private static void assertNoRedLineIn(String content, String label) {
        String lower = content.toLowerCase();
        for (String f : ImpactReportGenerator.redLineFields()) {
            assertTrue(!lower.contains(f),
                    label + " 不应含红线字段 " + f + "，实际：" + content.substring(0, Math.min(200, content.length())));
        }
    }

    /**
     * 构造一个 3 exam / 1 device 全连通的 DAG。
     *
     * <p>节点：1 algorithm + 1 device + 3 exam + 3 report = 8 节点；边：
     * 1 alg→dev + 3 dev→exam + 3 exam→report = 7 边。</p>
     */
    private static LineageDag sampleDag3exams1device() {
        LineageDag.Node algo = new LineageDag.Node(
                "alg:algo-ct-lung-v2@2026-09-25T08:32", "algorithm", "algo-ct-lung-v2");
        LineageDag.Node dev = new LineageDag.Node(
                "dev:CT-CT01-A100", "device", "CT-CT01-A100");

        LineageDag.Node e1 = new LineageDag.Node("exam:EX-001", "exam", "EX-001");
        LineageDag.Node e2 = new LineageDag.Node("exam:EX-002", "exam", "EX-002");
        LineageDag.Node e3 = new LineageDag.Node("exam:EX-003", "exam", "EX-003");
        LineageDag.Node r1 = new LineageDag.Node("report:R-001", "report", "R-001");
        LineageDag.Node r2 = new LineageDag.Node("report:R-002", "report", "R-002");
        LineageDag.Node r3 = new LineageDag.Node("report:R-003", "report", "R-003");

        List<LineageDag.Edge> edges = List.of(
                new LineageDag.Edge(algo.id(), dev.id(), "registered_for"),
                new LineageDag.Edge(dev.id(), e1.id(), "performed_on"),
                new LineageDag.Edge(dev.id(), e2.id(), "performed_on"),
                new LineageDag.Edge(dev.id(), e3.id(), "performed_on"),
                new LineageDag.Edge(e1.id(), r1.id(), "produces"),
                new LineageDag.Edge(e2.id(), r2.id(), "produces"),
                new LineageDag.Edge(e3.id(), r3.id(), "produces"));

        List<LineageDag.ExamRow> rows = List.of(
                new LineageDag.ExamRow("EX-001", "R-001", Boolean.TRUE, "2026-09-25T08:32"),
                new LineageDag.ExamRow("EX-002", "R-002", Boolean.TRUE, "2026-09-26T10:14"),
                new LineageDag.ExamRow("EX-003", "R-003", Boolean.FALSE, "2026-09-28T15:01"));

        // 全部节点都属于同一联通分量
        Set<String> component = Set.of(
                algo.id(), dev.id(),
                e1.id(), e2.id(), e3.id(),
                r1.id(), r2.id(), r3.id());

        return new LineageDag(
                "algo-ct-lung-v2", "CT-CT01-A100",
                List.of(algo, dev, e1, e2, e3, r1, r2, r3),
                edges, List.of(component), rows);
    }

    /**
     * 构造一个最小 DAG（1 algo + 1 dev + 1 exam + 1 report），但 reportId 强制设成
     * 触发红线的值。
     */
    private static LineageDag dagWithReportId(String reportId) {
        LineageDag.Node algo = new LineageDag.Node(
                "alg:algo-ct-lung-v2@2026-09-25T08:32", "algorithm", "algo-ct-lung-v2");
        LineageDag.Node dev = new LineageDag.Node(
                "dev:CT-CT01-A100", "device", "CT-CT01-A100");
        LineageDag.Node exam = new LineageDag.Node("exam:EX-001", "exam", "EX-001");
        LineageDag.Node report = new LineageDag.Node("report:" + reportId, "report", reportId);

        List<LineageDag.Edge> edges = List.of(
                new LineageDag.Edge(algo.id(), dev.id(), "registered_for"),
                new LineageDag.Edge(dev.id(), exam.id(), "performed_on"),
                new LineageDag.Edge(exam.id(), report.id(), "produces"));

        List<LineageDag.ExamRow> rows = List.of(
                new LineageDag.ExamRow("EX-001", reportId, Boolean.TRUE, "2026-09-25T08:32"));

        Set<String> component = Set.of(algo.id(), dev.id(), exam.id(), report.id());

        return new LineageDag(
                "algo-ct-lung-v2", "CT-CT01-A100",
                List.of(algo, dev, exam, report),
                edges, List.of(component), rows);
    }
}
