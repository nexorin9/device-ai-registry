package com.cf.deviceairegistry.lineage;

import com.cf.deviceairegistry.aimeta.AiMetaRepository;
import com.cf.deviceairegistry.event.EventRepository;
import com.cf.deviceairegistry.event.EventRepository.EventRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * M10 lineage —— 拼装"算法 → 设备 → 检查 → 报告"血缘 DAG。
 *
 * <p>把抽象的"哪些 AI 算法版本在哪些设备上跑过、影响了哪些历史检查"用一张
 * 有向图描述出来，然后无向化调 {@link ConnectedComponents} 划联通分量，
 * 后续影响面报告按"算法 × 设备"分组输出。</p>
 *
 * <h3>数据流</h3>
 * <ol>
 *   <li>由 {@code eventId} 查 {@link EventRepository} → 取
 *       {@code algorithm_id} + {@code device_master_key}</li>
 *   <li>从 {@link AiMetaRepository} 按 {@code algorithm_id} 取所有已注册快照
 *       → 每个 snapshot 构造一个 algorithm 节点</li>
 *   <li>调 {@link HisAdapter#fetchExams} → exam 节点 + report 节点（exam 端点）</li>
 *   <li>调 {@link PacsAdapter#fetchStudies} → study 节点（影像类与 HIS 互为补充）</li>
 *   <li>拼有向边：algorithm → device → exam → study → report</li>
 *   <li>无向化邻接表 → 调 {@link ConnectedComponents#compute} 划子图</li>
 *   <li>回传不可变 {@link LineageDag} 给 {@link ImpactReportGenerator}</li>
 * </ol>
 *
 * <h3>部分失败的语义</h3>
 * <p>HIS / PACS 任一侧拉空时 DAG 仍可构建：</p>
 * <ul>
 *   <li>ai_meta 无 snapshot → 节点列表里给一个 {@code alg:&lt;id&gt;@pending} 占位
 *       （下游影响面报告里标注"无已注册快照"）</li>
 *   <li>HIS 拉空 → 没有 exam / report 节点，algorithm 节点仍然可达</li>
 *   <li>PACS 拉空 → 没有 study 节点</li>
 *   <li>三侧全空 → DAG 至少含 1 个 algorithm 节点 + 1 个 device 节点 + 1 个联通分量</li>
 * </ul>
 *
 * <h3>线程安全</h3>
 * <p>本类无状态（仅持有 {@code @Component} 注入的仓库 / 适配器引用），
 * Spring 单例即可；多线程并发 {@link #buildLineage} 互不干扰。</p>
 */
@Component
public class LineageDagBuilder {

    private static final Logger log = LoggerFactory.getLogger(LineageDagBuilder.class);

    private final EventRepository eventRepository;
    private final AiMetaRepository aiMetaRepository;
    private final HisAdapter hisAdapter;
    private final PacsAdapter pacsAdapter;

    public LineageDagBuilder(EventRepository eventRepository,
                             AiMetaRepository aiMetaRepository,
                             HisAdapter hisAdapter,
                             PacsAdapter pacsAdapter) {
        this.eventRepository = eventRepository;
        this.aiMetaRepository = aiMetaRepository;
        this.hisAdapter = hisAdapter;
        this.pacsAdapter = pacsAdapter;
    }

    /**
     * 按 event_id 拼 lineage DAG。
     *
     * @param eventId 触发本次追溯的 event_id（必传；用于查 events + ai_meta）
     * @param since   HIS / PACS 查询起始日期（{@code null} 视作不限）
     * @param until   HIS / PACS 查询截止日期（{@code null} 视作不限）
     * @return 拼好的不可变 {@link LineageDag}（节点 + 边 + 联通分量 + 原始 exam 列表）
     * @throws IllegalArgumentException 当 {@code eventId} 不在 events 表里时
     */
    public LineageDag buildLineage(String eventId, LocalDate since, LocalDate until) {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("buildLineage: eventId 必传");
        }
        log.info("LineageDagBuilder 开始拼 lineage DAG：eventId={} since={} until={}",
                eventId, since, until);

        // 1. 查 events → algorithm_id + device_master_key
        EventRow event = eventRepository.findByEventId(eventId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "buildLineage: eventId 不存在: " + eventId));

        String algorithmId = event.algorithmId();
        String deviceKey = event.deviceMasterKey();
        log.info("lineage 起点：eventId={} algorithmId={} device={}",
                eventId, algorithmId, deviceKey);

        // 2. 拉 HIS exams（部分失败时返空列表，不抛）
        List<HisAdapter.Exam> hisExams = hisAdapter.fetchExams(algorithmId, since, until);
        log.info("lineage HIS exam 数：{}", hisExams.size());

        // 3. 拉 PACS studies（部分失败时返空列表，不抛）
        List<PacsAdapter.Study> pacsStudies = pacsAdapter.fetchStudies(algorithmId, since, until);
        log.info("lineage PACS study 数：{}", pacsStudies.size());

        // 4. 拼节点 + 边
        List<LineageDag.Node> nodes = new ArrayList<>();
        List<LineageDag.Edge> edges = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        // 4a. algorithm 节点（按 ai_meta snapshot 数量；空时给一个 pending 占位）
        List<AiMetaRepository.AiMetaRow> snapshots = aiMetaRepository.findByAlgorithmIdAll(algorithmId);
        if (snapshots.isEmpty()) {
            String pendingId = "alg:" + algorithmId + "@pending";
            addNode(nodes, seen, new LineageDag.Node(
                    pendingId, "algorithm", algorithmId + " (pending)"));
        } else {
            for (var snap : snapshots) {
                String algoNodeId = "alg:" + algorithmId + "@" + snap.registeredAt();
                addNode(nodes, seen, new LineageDag.Node(
                        algoNodeId, "algorithm",
                        algorithmId + " (" + snap.registeredAt() + ")"));
            }
        }

        // 4b. device 节点（event 上的主设备）
        String deviceNodeId = "dev:" + deviceKey;
        addNode(nodes, seen, new LineageDag.Node(deviceNodeId, "device", deviceKey));

        // 4c. algorithm → device 边（每个 snapshot 连一条）
        for (var snap : snapshots) {
            String algoNodeId = "alg:" + algorithmId + "@" + snap.registeredAt();
            edges.add(new LineageDag.Edge(algoNodeId, deviceNodeId, "registered_for"));
        }
        if (snapshots.isEmpty()) {
            edges.add(new LineageDag.Edge(
                    "alg:" + algorithmId + "@pending", deviceNodeId, "registered_for"));
        }

        // 4d. exam + report 节点 + device → exam → report 边
        List<LineageDag.ExamRow> examRows = new ArrayList<>();
        for (var exam : hisExams) {
            String examNodeId = "exam:" + exam.getExam_id();
            addNode(nodes, seen, new LineageDag.Node(examNodeId, "exam", exam.getExam_id()));
            edges.add(new LineageDag.Edge(deviceNodeId, examNodeId, "performed_on"));

            String reportNodeId = "report:" + exam.getReport_id();
            addNode(nodes, seen, new LineageDag.Node(reportNodeId, "report", exam.getReport_id()));
            edges.add(new LineageDag.Edge(examNodeId, reportNodeId, "produces"));

            examRows.add(new LineageDag.ExamRow(
                    exam.getExam_id(),
                    exam.getReport_id(),
                    exam.getAi_reconstruct_flag(),
                    exam.getPerformed_at()));
        }

        // 4e. PACS study 节点（study 自带 device_master_key，可能与 event 上的不同 —— 即同算法
        // 跨设备跑过；这些设备节点也补全，避免联通分量误划）
        for (var study : pacsStudies) {
            String studyNodeId = "study:" + study.getStudy_id();
            addNode(nodes, seen, new LineageDag.Node(studyNodeId, "study", study.getStudy_id()));
            String studyDevNode = "dev:" + study.getDevice_master_key();
            addNode(nodes, seen, new LineageDag.Node(
                    studyDevNode, "device", study.getDevice_master_key()));
            edges.add(new LineageDag.Edge(studyDevNode, studyNodeId, "performed_on"));
        }

        // 5. 无向邻接表 + ConnectedComponents
        Set<String> allNodeIds = new LinkedHashSet<>();
        for (var n : nodes) allNodeIds.add(n.id());
        Map<String, Set<String>> undirected = new HashMap<>();
        for (var e : edges) {
            undirected.computeIfAbsent(e.from(), k -> new LinkedHashSet<>()).add(e.to());
            undirected.computeIfAbsent(e.to(), k -> new LinkedHashSet<>()).add(e.from());
        }
        List<Set<String>> components = ConnectedComponents.compute(allNodeIds, undirected);

        log.info("lineage DAG 拼装完成：nodes={} edges={} components={} examRows={}",
                nodes.size(), edges.size(), components.size(), examRows.size());

        return new LineageDag(algorithmId, deviceKey, nodes, edges, components, examRows);
    }

    /**
     * 节点去重添加：id 已存在则跳过。
     */
    private static void addNode(List<LineageDag.Node> nodes, Set<String> seen, LineageDag.Node node) {
        if (seen.add(node.id())) {
            nodes.add(node);
        }
    }
}
