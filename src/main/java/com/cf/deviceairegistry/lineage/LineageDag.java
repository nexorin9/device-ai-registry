package com.cf.deviceairegistry.lineage;

import java.util.List;
import java.util.Set;

/**
 * M10 lineage —— 拼装完毕的血缘 DAG（不可变值对象）。
 *
 * <p>由 {@link LineageDagBuilder} 构造；{@link ImpactReportGenerator} 消费。
 * 所有字段在构造后只读，可被多线程并发读取。</p>
 *
 * <h3>节点类型（{@link Node#type()}）</h3>
 * <ul>
 *   <li>{@code algorithm} —— AI 算法版本节点（按 {@code registered_at} 区分多次注册）</li>
 *   <li>{@code device} —— 设备节点（按 {@code device_master_key} 唯一）</li>
 *   <li>{@code exam} —— HIS EMR 检查节点（按 {@code exam_id} 唯一）</li>
 *   <li>{@code study} —— PACS DICOMweb study 节点（按 {@code study_id} 唯一）</li>
 *   <li>{@code report} —— 报告节点（按 {@code report_id} 唯一）</li>
 * </ul>
 *
 * <h3>边关系（{@link Edge#relation()}）</h3>
 * <ul>
 *   <li>{@code registered_for} —— algorithm → device</li>
 *   <li>{@code performed_on} —— device → exam / device → study</li>
 *   <li>{@code produces} —— exam → report</li>
 * </ul>
 */
public record LineageDag(
        String algorithmId,
        String deviceMasterKey,
        List<Node> nodes,
        List<Edge> edges,
        List<Set<String>> components,
        List<ExamRow> examRows
) {
    /** DAG 节点。id 唯一，type ∈ algorithm/device/exam/study/report。 */
    public record Node(String id, String type, String label) {
    }

    /** DAG 有向边（from → to，带关系说明）。无向化在 builder 内部完成。 */
    public record Edge(String from, String to, String relation) {
    }

    /**
     * 报告 CSV 用的一行 —— 严格 4 列：
     * <code>exam_id, report_id, ai_reconstruct_flag, performed_at</code>。
     */
    public record ExamRow(String examId, String reportId, Boolean aiReconstructFlag, String performedAt) {
    }
}
