package com.cf.deviceairegistry.lineage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M10 lineage —— 连通分量算法单元测试。
 *
 * <p>本测试用纯 JUnit 5（<strong>不</strong>引入 Mockito、不启动 Spring 上下文）——
 * {@link ConnectedComponents#compute} 是纯函数式算法，不依赖任何外部资源，Mockito /
 * {@code @SpringBootTest} 只会拖慢测试启动时间且不增加覆盖率。</p>
 *
 * <h3>用例设计（与 Task 26 spec 完全对齐）</h3>
 * <ol>
 *   <li><strong>5 节点 + 4 边</strong>：节点 1-2-3 组成一个三角形联通分量，节点 4-5
 *       组成另一个边联通分量 → 期望 2 个分量</li>
 *   <li><strong>空图</strong>：节点集合为空 → 期望 0 个分量（而非抛 NPE）</li>
 *   <li><strong>单节点</strong>：只有 1 个节点且无邻接 → 期望 1 个分量、含 1 节点</li>
 * </ol>
 *
 * <h3>无关用例说明</h3>
 * <ul>
 *   <li>本测试<strong>不</strong>覆盖 {@code getOrDefault} / 自环边 / 节点不在 adj map
 *       等边界 —— 这些由 M10 后续 task（{@code LineageDagBuilder}）在真实血缘图上
 *       集成测试（{@code LineageEndToEndIT}，Task 31）覆盖，单元测试聚焦核心算法</li>
 *   <li>本测试<strong>不</strong>对比 {@code getConnectedComponents.ts} 的精确顺序：
 *       Java 的 {@link LinkedHashSet} 保留 BFS 入队顺序，与源 TS 的 Set 不可比顺序
 *       （TS 集合同样依赖插入顺序），断言用 {@link Set#equals}（无序等价）</li>
 * </ul>
 */
@DisplayName("M10 ConnectedComponents 连通分量算法")
class ConnectedComponentsTest {

    /**
     * 用例 1：5 节点 + 4 边。
     *
     * <p>图结构：</p>
     * <pre>
     *   1 ── 2 ── 3
     *   ▲   /
     *   │  /
     *   └─        4 ── 5
     * </pre>
     *
     * <p>邻接表：</p>
     * <ul>
     *   <li>1 → {2, 3}（与 2、3 都有边）</li>
     *   <li>2 → {1, 3}（与 1、3 都有边）</li>
     *   <li>3 → {1, 2}（与 1、2 都有边）</li>
     *   <li>4 → {5}</li>
     *   <li>5 → {4}</li>
     * </ul>
     *
     * <p>期望：2 个分量，第一个是 {1, 2, 3}，第二个是 {4, 5}。</p>
     */
    @Test
    @DisplayName("5 节点 + 4 边 → 2 个联通分量（{1,2,3} + {4,5}）")
    void fiveNodesFourEdges_returnsTwoComponents() {
        // 节点集合（按测试预期顺序）
        Set<String> nodes = new LinkedHashSet<>();
        nodes.add("1");
        nodes.add("2");
        nodes.add("3");
        nodes.add("4");
        nodes.add("5");

        // 无向邻接表
        Map<String, Set<String>> undirectedAdjacency = new HashMap<>();
        undirectedAdjacency.put("1", new LinkedHashSet<>(List.of("2", "3")));
        undirectedAdjacency.put("2", new LinkedHashSet<>(List.of("1", "3")));
        undirectedAdjacency.put("3", new LinkedHashSet<>(List.of("1", "2")));
        undirectedAdjacency.put("4", new LinkedHashSet<>(List.of("5")));
        undirectedAdjacency.put("5", new LinkedHashSet<>(List.of("4")));

        // 执行
        List<Set<String>> components = ConnectedComponents.compute(nodes, undirectedAdjacency);

        // 期望（用 Set 包装做无序等价）
        Set<Set<String>> expected = new HashSet<>();
        expected.add(new LinkedHashSet<>(List.of("1", "2", "3")));
        expected.add(new LinkedHashSet<>(List.of("4", "5")));
        Set<Set<String>> actual = new HashSet<>(components);

        // 断言
        assertAll("5 节点 4 边 → 2 个联通分量",
                () -> assertNotNull(components, "compute() 不应返回 null"),
                () -> assertEquals(2, components.size(),
                        "应返回 2 个联通分量（{1,2,3} 和 {4,5}）"),
                () -> assertEquals(expected, actual,
                        "分量内容应等于 {1,2,3} + {4,5}，实际 = " + components),
                () -> {
                    // 分量内部 3 节点、2 节点的细节复核
                    boolean hasTriplet = components.stream()
                            .anyMatch(c -> c.size() == 3 && c.containsAll(List.of("1", "2", "3")));
                    boolean hasPair = components.stream()
                            .anyMatch(c -> c.size() == 2 && c.containsAll(List.of("4", "5")));
                    assertTrue(hasTriplet, "应有一个含 {1,2,3} 的三分量");
                    assertTrue(hasPair, "应有一个含 {4,5} 的二分量");
                }
        );
    }

    /**
     * 用例 2：空图。
     *
     * <p>节点集合为空、无邻接表 → 期望 0 个分量（不抛 NullPointerException）。</p>
     */
    @Test
    @DisplayName("空图 → 0 个联通分量（不抛 NPE）")
    void emptyGraph_returnsZeroComponents() {
        Set<String> emptyNodes = new LinkedHashSet<>();
        Map<String, Set<String>> emptyAdjacency = new HashMap<>();

        List<Set<String>> components = ConnectedComponents.compute(emptyNodes, emptyAdjacency);

        assertAll("空图 → 0 个分量",
                () -> assertNotNull(components, "compute() 不应返回 null（空图也要返回空列表）"),
                () -> assertEquals(0, components.size(), "空图应返回 0 个分量")
        );
    }

    /**
     * 用例 3：单节点。
     *
     * <p>只有一个节点 X、无任何邻接 → 期望 1 个分量、含 1 节点（即它自己）。</p>
     */
    @Test
    @DisplayName("单节点图 → 1 个联通分量含 1 节点（孤立节点独立成块）")
    void singleNode_returnsOneComponent() {
        Set<String> nodes = new LinkedHashSet<>();
        nodes.add("X");
        Map<String, Set<String>> adjacency = new HashMap<>();
        // 单节点且无邻接 —— 邻接表里 key 也可缺，行为一致
        adjacency.put("X", new LinkedHashSet<>());

        List<Set<String>> components = ConnectedComponents.compute(nodes, adjacency);

        assertAll("单节点 → 1 个分量含 1 节点",
                () -> assertNotNull(components, "compute() 不应返回 null"),
                () -> assertEquals(1, components.size(),
                        "单节点应返回 1 个分量"),
                () -> assertEquals(1, components.get(0).size(),
                        "该分量应只含 1 个节点"),
                () -> assertTrue(components.get(0).contains("X"),
                        "该分量应包含节点 X，实际 = " + components.get(0))
        );
    }
}
