package com.cf.deviceairegistry.lineage;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * M10 lineage —— 联通分量算法（无向图 BFS/DFS）。
 *
 * <p>从 datahub-web-react 的
 * <code>src/app/lineageV3/useComputeGraph/computeConnectedComponents.ts</code> 移植。
 * 源 TypeScript 的实现步骤是：</p>
 *
 * <ol>
 *   <li>对每个 urn，构造「下游邻居 ∪ 上游邻居」的无向邻接表（等于把有向 lineage 图按
 *       无向联通关系看待）</li>
 *   <li>调用 <code>getConnectedComponents(urns, undirectedAdjacencyList)</code> 划联通
 *       分量（底层用标准 BFS/DFS）</li>
 *   <li>对每个分量，从已拓扑排序的节点序列里挑出 roots + 全部节点，组装
 *       <code>displayedNodesByRoots</code> 返回给前端</li>
 * </ol>
 *
 * <p>本类仅承担第 2 步（连通分量划块）；第 1 步由
 * {@link LineageDagBuilder} 在拼装血缘图时完成，第 3 步由
 * {@link ImpactReportGenerator} 在做影响面分析时复用。源仓库的
 * <code>getConnectedComponents.ts</code> 在本轮参考摘录中没有收录，本类用 Java 17 重新
 * 实现了等价算法（{@link ArrayDeque} + {@link HashSet}，O(V+E) 时间 / O(V) 空间）。</p>
 *
 * <h3>应用场景</h3>
 * <ul>
 *   <li>医院多台 CT 用了不同 AI 算法（CT1 跑肺结节 v2，CT2 跑肺结节 v3），
 *       lineage 报告会按"算法 × 设备"划成独立分量</li>
 *   <li>某算法新版本上线，只影响它所在分量里的所有设备与历史检查，避免
 *       "无差别全院回滚"导致不相关 AI 停摆</li>
 *   <li>M11 启动器与红线扫描会按分量组织报告，运维一眼看出"哪些场景
 *       受这次变更影响、哪些不受影响"</li>
 * </ul>
 */
public final class ConnectedComponents {

    private ConnectedComponents() {
        throw new AssertionError("工具类不可实例化（static methods only）");
    }

    /**
     * 给定节点集合 + 无向邻接表，划出所有联通分量。
     *
     * <h3>输入约定</h3>
     * <ul>
     *   <li>{@code nodes}：参与计算的节点 ID 集合（{@code null} 或空时直接返回空列表）</li>
     *   <li>{@code undirectedAdjacencyList}：节点 → 它的所有邻居（含上下游合并后的
     *       无向关系）。节点没有邻居时 map 里可以没有该 key（用 {@code getOrDefault} 兜底
     *       成空集合），也可以有 key 但 value 是空集合 —— 行为一致</li>
     * </ul>
     *
     * <h3>输出约定</h3>
     * <ul>
     *   <li>返回一个 List，每个元素是某个分量所有节点的 Set</li>
     *   <li>所有分量的节点并集 = 输入 {@code nodes}；分量之间互不相交</li>
     *   <li>顺序：按 {@code nodes} 的迭代顺序，第一次遇到的未访问节点就是新分量的根；
     *       同分量内节点保持 BFS 队列弹出顺序（{@link LinkedHashSet} 实现）</li>
     * </ul>
     *
     * <h3>算法</h3>
     * <p>维护 {@code visited} 集合；遍历 {@code nodes}，对每个未访问节点做一次 BFS，
     * 把同分量节点全收集到当前 {@code LinkedHashSet} 里。BFS 用 {@link ArrayDeque}
     * （Java 17 通用 O(1) 头尾操作，比 {@link java.util.Stack} 更快且不抛同步异常）。</p>
     *
     * <h3>复杂度</h3>
     * <ul>
     *   <li>时间：O(V + E)，V = 节点数，E = 邻接表总边数（每条无向边访问两次：UP 和 DOWN）</li>
     *   <li>空间：O(V)，visited + 当前分量 + 队列</li>
     * </ul>
     *
     * <h3>线程安全</h3>
     * <p>工具方法，所有内部对象都是局部变量，调用方多线程调用本方法互不影响。</p>
     *
     * @param nodes 节点集合（{@code null} 视为空）
     * @param undirectedAdjacencyList 无向邻接表（节点 → 邻居集合；邻居集合不可为 null，
     *                               map 里缺 key 视为空邻居）
     * @param <T> 节点 ID 类型（{@code String} / 自定义 URN record 都可）
     * @return 联通分量列表（每个分量是一个 Set，节点顺序 = BFS 发现顺序）
     */
    public static <T> List<Set<T>> compute(Set<T> nodes,
                                           Map<T, Set<T>> undirectedAdjacencyList) {
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
        if (undirectedAdjacencyList == null) {
            // 没有任何边：每个节点独立成一个分量
            List<Set<T>> isolatedComponents = new ArrayList<>(nodes.size());
            for (T node : nodes) {
                Set<T> singleton = new LinkedHashSet<>();
                singleton.add(node);
                isolatedComponents.add(singleton);
            }
            return isolatedComponents;
        }

        List<Set<T>> components = new ArrayList<>();
        Set<T> visited = new HashSet<>();
        for (T start : nodes) {
            if (visited.contains(start)) {
                continue;
            }
            // 一次 BFS 划一个分量
            Set<T> component = new LinkedHashSet<>();
            Deque<T> queue = new ArrayDeque<>();
            queue.add(start);
            visited.add(start);
            component.add(start);

            while (!queue.isEmpty()) {
                T current = queue.poll();
                Set<T> neighbors = undirectedAdjacencyList.get(current);
                if (neighbors == null || neighbors.isEmpty()) {
                    continue;
                }
                for (T neighbor : neighbors) {
                    // visited.add() 返回 true 表示此前没访问过、本次首次入队
                    if (visited.add(neighbor)) {
                        component.add(neighbor);
                        queue.add(neighbor);
                    }
                }
            }
            components.add(component);
        }
        return components;
    }
}
