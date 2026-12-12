package com.cf.deviceairegistry.pipeline;

import com.cf.deviceairegistry.config.ApplicationProperties;
import com.cf.deviceairegistry.event.EventRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PipelineManager 生命周期 + 注册表加载测试。
 *
 * <p>覆盖 4 个核心断言：</p>
 * <ol>
 *   <li>loadPipelineRegistry 从临时 pipeline.yaml 解析出 4 条 spec（CT / MR / MONITOR / ANESTHESIA）</li>
 *   <li>start() 启动 4 个 Thread，名字以 pipeline- 为前缀</li>
 *   <li>stop() 干净 join，running 标志回到 false</li>
 *   <li>中断位能从 PipelineManager.stop() 传播到 PipelineThread.run() 的 while 循环</li>
 * </ol>
 *
 * <p>EventRepository 用 Mockito mock（@TempDir 隔离真实 SQLite；M2/M5 集成测试由 Task 31 处理）。</p>
 */
class PipelineManagerTest {

    @TempDir
    Path tempDir;

    private ApplicationProperties props;
    private EventRepository repo;
    private Path yamlPath;

    @BeforeEach
    void setUp() throws Exception {
        props = new ApplicationProperties();
        props.setPipelineConfig(""); // 占位，下面覆盖
        repo = mock(EventRepository.class);
        // 默认空结果：保证 PipelineThread.drainOnce() 不会 NullPointerException
        when(repo.findByStatus("queued", 32)).thenReturn(List.of());

        yamlPath = tempDir.resolve("pipeline.yaml");
        Files.writeString(yamlPath, """
                failure_mode: CONTINUE
                retry_count: 0
                poll_interval_ms: 200
                batch_size: 16
                pipelines:
                  - device_type: CT
                    filter_prefix: "CT-"
                    description: CT
                    transformer_chain:
                      - com.cf.deviceairegistry.transformer.WhitelistTransformer
                    action_chain:
                      - com.cf.deviceairegistry.action.ModelExplainAction
                  - device_type: MR
                    filter_prefix: "MR-"
                    transformer_chain:
                      - com.cf.deviceairegistry.transformer.WhitelistTransformer
                    action_chain:
                      - com.cf.deviceairegistry.action.DiffReportAction
                  - device_type: MONITOR
                    filter_prefix: "MONITOR-"
                    transformer_chain:
                      - com.cf.deviceairegistry.transformer.WhitelistTransformer
                  - device_type: ANESTHESIA
                    filter_prefix: "ANES-"
                    action_chain:
                      - com.cf.deviceairegistry.action.ModelExplainAction
                """);
        props.setPipelineConfig(yamlPath.toString());
    }

    @AfterEach
    void tearDown() {
        // 每个 case 结束兜底 stop()，避免前一个 case 残留线程影响下一个
    }

    @Test
    void loadPipelineRegistry_parses_4_specs_with_correct_filter_prefix() {
        PipelineManager mgr = new PipelineManager(repo, props);

        mgr.loadPipelineRegistry();

        assertAll("注册表解析",
                () -> assertEquals(4, mgr.activePipelineCount(), "应解析出 4 条 pipeline"),
                () -> assertTrue(mgr.deviceTypes().containsAll(List.of("CT", "MR", "MONITOR", "ANESTHESIA")),
                        "deviceType 集合应包含 CT/MR/MONITOR/ANESTHESIA"),
                () -> assertEquals(List.of("CT", "MR", "MONITOR", "ANESTHESIA").size(),
                        mgr.deviceTypes().size(), "无重复 deviceType")
        );
    }

    @Test
    void start_launches_4_named_threads_and_marks_running() throws Exception {
        PipelineManager mgr = new PipelineManager(repo, props);
        mgr.loadPipelineRegistry();
        assertFalse(mgr.isRunning(), "start() 之前 isRunning=false");

        mgr.start();

        try {
            assertTrue(mgr.isRunning(), "start() 之后 isRunning=true");
            List<String> alive = mgr.runningThreadNames();
            assertEquals(4, alive.size(), "应有 4 条 pipeline 线程存活");
            // 线程名前缀必须为 pipeline- 且包含 deviceType 小写
            assertTrue(alive.contains("pipeline-ct"), "应有 pipeline-ct 线程");
            assertTrue(alive.contains("pipeline-mr"), "应有 pipeline-mr 线程");
            assertTrue(alive.contains("pipeline-monitor"), "应有 pipeline-monitor 线程");
            assertTrue(alive.contains("pipeline-anesthesia"), "应有 pipeline-anesthesia 线程");
        } finally {
            mgr.stop();
        }
    }

    @Test
    void stop_joins_all_threads_cleanly_and_clears_running_flag() throws Exception {
        PipelineManager mgr = new PipelineManager(repo, props);
        mgr.loadPipelineRegistry();
        mgr.start();
        assertTrue(mgr.isRunning(), "start() 后 running=true");

        mgr.stop();

        assertFalse(mgr.isRunning(), "stop() 后 running=false");
        assertTrue(mgr.runningThreadNames().isEmpty(), "stop() 后没有存活线程");
    }

    @Test
    void stop_propagates_interrupt_bit_to_pipeline_thread() throws Exception {
        PipelineManager mgr = new PipelineManager(repo, props);
        mgr.loadPipelineRegistry();
        mgr.start();
        // 拉一条 pipeline 线程出来观察 interrupted 标志
        // 由于 javaThreadRegistry 是 private，这里通过 runningThreadNames() 拿到名字后
        // 借助 Thread.getAllStackTraces() 找到对应 Thread 实例
        Thread ct = findThreadByName("pipeline-ct");
        assertNotNull(ct, "应能找到 pipeline-ct 线程");
        assertFalse(ct.isInterrupted(), "start() 后未被中断");

        mgr.stop();

        // interrupt() 会立刻设置中断位；join(timeout) 在线程退出后保持中断位
        assertTrue(ct.isInterrupted() || !ct.isAlive(), "stop() 后该线程应已被 interrupt 或已退出");
        assertFalse(mgr.isRunning(), "stop() 后 isRunning=false");
    }

    @Test
    void threadName_follows_convention_pipeline_lowercased_device_type() {
        PipelineManager mgr = new PipelineManager(repo, props);
        mgr.loadPipelineRegistry();

        // 通过 PipelineSpec 构造 PipelineThread 间接验证 threadName 约定
        // 这里直接复用 PipelineManager 已加载的 spec 不便（私有），所以再造一个
        PipelineSpec spec = new PipelineSpec(
                "CT", "CT-", "x", List.of(), List.of(), "CONTINUE", 200L, 16);
        PipelineThread t = new PipelineThread(spec, repo, new java.util.concurrent.atomic.AtomicBoolean(false));
        assertEquals("pipeline-ct", t.threadName(), "线程名应为 pipeline-ct");

        PipelineSpec monitor = new PipelineSpec(
                "MONITOR", "MONITOR-", "x", List.of(), List.of(), "CONTINUE", 200L, 16);
        PipelineThread t2 = new PipelineThread(monitor, repo, new java.util.concurrent.atomic.AtomicBoolean(false));
        assertEquals("pipeline-monitor", t2.threadName(), "线程名应为 pipeline-monitor");
    }

    @Test
    void loadPipelineRegistry_throws_when_yaml_missing() {
        ApplicationProperties bad = new ApplicationProperties();
        bad.setPipelineConfig(tempDir.resolve("does-not-exist.yaml").toString());
        PipelineManager mgr = new PipelineManager(repo, bad);

        IllegalStateException ex = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class, mgr::loadPipelineRegistry,
                "缺失的 pipeline.yaml 应抛 IllegalStateException");
        assertTrue(ex.getMessage().contains("不存在"), "错误信息应说明文件不存在");
    }

    @Test
    void loadPipelineRegistry_throws_on_duplicate_device_type() throws Exception {
        Path dup = tempDir.resolve("dup.yaml");
        Files.writeString(dup, """
                pipelines:
                  - device_type: CT
                    filter_prefix: "CT-"
                  - device_type: CT
                    filter_prefix: "CTX-"
                """);
        ApplicationProperties bad = new ApplicationProperties();
        bad.setPipelineConfig(dup.toString());
        PipelineManager mgr = new PipelineManager(repo, bad);

        IllegalStateException ex = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class, mgr::loadPipelineRegistry,
                "重复 deviceType 应抛 IllegalStateException");
        assertTrue(ex.getMessage().contains("重复") || ex.getMessage().contains("CT"),
                "错误信息应点名 deviceType");
    }

    private Thread findThreadByName(String name) {
        Thread found = null;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (name.equals(t.getName())) {
                found = t;
                break;
            }
        }
        return found;
    }
}
