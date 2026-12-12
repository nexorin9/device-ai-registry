package com.cf.deviceairegistry.pipeline;

import com.cf.deviceairegistry.config.ApplicationProperties;
import com.cf.deviceairegistry.event.EventRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 全部 pipeline 线程的容器与生命周期管理者。
 *
 * <p>职责：</p>
 * <ol>
 *   <li>{@code @PostConstruct}：从 {@code config/pipeline.yaml} 解析全部 PipelineSpec；</li>
 *   <li>{@link #start()}：每条 spec 包装成 {@link PipelineThread}，交给
 *       {@code Thread(name=pipeline-<deviceType>)} 启动；</li>
 *   <li>{@link #stop()}：先把 {@code running} 置 false 并对所有线程
 *       {@code interrupt()}，再按 5 秒 timeout 顺序 {@code join()}；</li>
 *   <li>线程名约定 {@code pipeline-<deviceType 小写>}，便于日志与运维定位。</li>
 * </ol>
 *
 * <p>复用 datahub-actions PipelineManager 模式（pipeline_registry: Dict + Thread(target=run_and_record)）：
 * 本类保持单一容器职责，不做事件路由决策（路由由 PipelineSpec.filterPrefix 决定）。</p>
 */
@Component
public class PipelineManager implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PipelineManager.class);
    private static final long STOP_JOIN_TIMEOUT_MS = 5_000L;

    private final EventRepository eventRepository;
    private final ApplicationProperties appProperties;

    private final Map<String, PipelineSpec> specRegistry = new ConcurrentHashMap<>();
    private final Map<String, PipelineThread> threadRegistry = new ConcurrentHashMap<>();
    private final Map<String, Thread> javaThreadRegistry = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(false);

    public PipelineManager(EventRepository eventRepository, ApplicationProperties appProperties) {
        this.eventRepository = eventRepository;
        this.appProperties = appProperties;
    }

    /**
     * 启动期加载 config/pipeline.yaml；失败直接抛错（SmartLifecycle 阶段 Spring 会
     * 把整个上下文拉黑，避免半生不熟的 pipeline 偷偷跑）。
     */
    @PostConstruct
    public void loadPipelineRegistry() {
        String configPath = appProperties.getPipelineConfig();
        if (configPath == null || configPath.isBlank()) {
            configPath = "config/pipeline.yaml";
        }
        Path p = Path.of(configPath);
        if (!Files.exists(p)) {
            throw new IllegalStateException("Pipeline 配置文件不存在：" + p.toAbsolutePath()
                    + "（请在 application.yml 设置 app.pipeline-config 或在 config/ 下放 pipeline.yaml）");
        }
        try (InputStream in = Files.newInputStream(p)) {
            Yaml yaml = new Yaml();
            Object root = yaml.load(in);
            if (!(root instanceof Map<?, ?> rootMap)) {
                throw new IllegalStateException("pipeline.yaml 根节点必须是 mapping，实际为 " + (root == null ? "null" : root.getClass().getSimpleName()));
            }
            Object pipelinesObj = rootMap.get("pipelines");
            if (!(pipelinesObj instanceof List<?> pipelines)) {
                throw new IllegalStateException("pipeline.yaml 必须包含 pipelines: List 节点");
            }
            String topFailureMode = asString(rootMap.get("failure_mode"), "CONTINUE");
            long topPollInterval = asLong(rootMap.get("poll_interval_ms"), 500L);
            int topBatchSize = (int) asLong(rootMap.get("batch_size"), 32L);

            specRegistry.clear();
            for (Object item : pipelines) {
                if (!(item instanceof Map<?, ?> m)) {
                    throw new IllegalStateException("pipelines[] 元素必须是 mapping，实际为 " + (item == null ? "null" : item.getClass().getSimpleName()));
                }
                PipelineSpec spec = parseSpec(m, topFailureMode, topPollInterval, topBatchSize);
                if (specRegistry.put(spec.deviceType(), spec) != null) {
                    throw new IllegalStateException("pipeline.yaml 出现重复 deviceType：" + spec.deviceType());
                }
            }
            log.info("Pipeline 注册表已加载：{} 条 → {}", specRegistry.size(), specRegistry.keySet());
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("解析 pipeline.yaml 失败：" + p.toAbsolutePath(), e);
        }
    }

    private PipelineSpec parseSpec(Map<?, ?> m, String topFailureMode, long topPollInterval, int topBatchSize) {
        String deviceType = asString(m.get("device_type"), null);
        if (deviceType == null || deviceType.isBlank()) {
            throw new IllegalStateException("pipelines[] 元素缺少 device_type");
        }
        String filterPrefix = asString(m.get("filter_prefix"), "");
        String description = asString(m.get("description"), "");
        List<String> transformers = asStringList(m.get("transformer_chain"));
        List<String> actions = asStringList(m.get("action_chain"));
        String failureMode = asString(m.get("failure_mode"), topFailureMode);
        long pollInterval = asLong(m.get("poll_interval_ms"), topPollInterval);
        int batchSize = (int) asLong(m.get("batch_size"), topBatchSize);
        return new PipelineSpec(
                deviceType,
                filterPrefix,
                description,
                transformers,
                actions,
                failureMode,
                pollInterval,
                batchSize
        );
    }

    @SuppressWarnings("unchecked")
    private static List<String> asStringList(Object o) {
        if (o == null) return List.of();
        if (o instanceof List<?> l) {
            List<String> out = new ArrayList<>(l.size());
            for (Object e : l) {
                if (e != null) out.add(e.toString());
            }
            return out;
        }
        return List.of();
    }

    private static String asString(Object o, String def) {
        if (o == null) return def;
        String s = o.toString();
        return (s == null || s.isBlank()) ? def : s;
    }

    private static long asLong(Object o, long def) {
        if (o == null) return def;
        if (o instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(o.toString().trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            log.warn("PipelineManager.start() 重复调用，已在 running；忽略");
            return;
        }
        for (PipelineSpec spec : specRegistry.values()) {
            PipelineThread task = new PipelineThread(spec, eventRepository, running);
            Thread t = new Thread(task, task.threadName());
            t.setDaemon(false); // 主线程退出前要让 pipeline 干净退出
            t.setUncaughtExceptionHandler((thr, ex) -> log.error("Pipeline 线程未捕获异常：name={}", thr.getName(), ex));
            javaThreadRegistry.put(spec.deviceType(), t);
            threadRegistry.put(spec.deviceType(), task);
            t.start();
        }
        log.info("PipelineManager 启动：{} 条 pipeline 线程已创建 → {}",
                javaThreadRegistry.size(), javaThreadRegistry.keySet());
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        log.info("PipelineManager 收到 stop 信号：开始中断 + join {} 条线程", javaThreadRegistry.size());
        // 1) 先 interrupt：让 while 循环的下一次 sleep 抛 InterruptedException 立刻退出
        for (Thread t : javaThreadRegistry.values()) {
            try {
                t.interrupt();
            } catch (Exception e) {
                log.warn("interrupt 失败：thread={}", t.getName(), e);
            }
        }
        // 2) 再 join：每条线程给 5 秒 timeout
        for (Map.Entry<String, Thread> e : javaThreadRegistry.entrySet()) {
            try {
                e.getValue().join(STOP_JOIN_TIMEOUT_MS);
                if (e.getValue().isAlive()) {
                    log.warn("Pipeline 线程未在 {}ms 内退出，仍存活：thread={}", STOP_JOIN_TIMEOUT_MS, e.getValue().getName());
                } else {
                    log.info("Pipeline 线程已干净退出：thread={}", e.getValue().getName());
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("等待 Pipeline 线程被外层中断：thread={}", e.getValue().getName());
            }
        }
        threadRegistry.clear();
        javaThreadRegistry.clear();
        log.info("PipelineManager.stop() 完成");
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    @Override
    public int getPhase() {
        // 比 WebFlux 早停：让 pipeline 在 HTTP 端口关闭前先收尾
        return Integer.MIN_VALUE + 1024;
    }

    // ====================== 测试与运维暴露 ======================

    public int activePipelineCount() {
        return specRegistry.size();
    }

    public List<String> deviceTypes() {
        return new ArrayList<>(specRegistry.keySet());
    }

    public List<String> runningThreadNames() {
        List<String> out = new ArrayList<>();
        for (Thread t : javaThreadRegistry.values()) {
            if (t.isAlive()) {
                out.add(t.getName());
            }
        }
        return out;
    }
}
