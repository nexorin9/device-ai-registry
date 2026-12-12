package com.cf.deviceairegistry.pipeline;

import com.cf.deviceairegistry.audit.AuditService;
import com.cf.deviceairegistry.dlq.DlqHandler;
import com.cf.deviceairegistry.event.EventRepository;
import com.cf.deviceairegistry.event.EventRepository.EventRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * M5 FailureMode 决策测试 —— 覆盖 {@link PipelineThread} 在两种 failure_mode
 * 下的行为差异。
 *
 * <h3>核心断言</h3>
 * <ol>
 *   <li>{@code failureMode=CONTINUE}：{@link PipelineException} 触发后调用
 *       {@link DlqHandler#appendToDlq} + {@link AuditService#recordDlqAppended} +
 *       {@link EventRepository#updateStatus(String, String, Double, String)}
 *       写 {@code status=dlq}；{@code handlePipelineException} 不抛异常，
 *       调用方可继续推进主循环（线程不被终止）。</li>
 *   <li>{@code failureMode=THROW}：{@link PipelineException} 触发后，
 *       {@link PipelineThread} 主循环先走 {@code handlePipelineException} 落
 *       DLQ + audit，再 re-throw 终止本线程。</li>
 * </ol>
 *
 * <h3>测试方式</h3>
 * <ul>
 *   <li>用 Mockito mock {@link EventRepository} / {@link DlqHandler} / {@link AuditService}</li>
 *   <li>通过反射调 {@code handlePipelineException} 直接验证 CONTINUE 路径副作用</li>
 *   <li>用 Mockito spy {@link PipelineThread} 让 {@code drainOnce} 抛
 *       {@link PipelineException}，端到端验证 THROW 模式会让异常从 {@code run()} 逃出</li>
 * </ul>
 */
class PipelineFailureModeTest {

    private static final String EVENT_ID = "EVT-FM-001";
    private static final String ALG_ID = "ALG-FM-X1";
    private static final String DEVICE = "CT-FAIL-MODE-01";
    private static final String WORKER = "WhitelistTransformer";

    private EventRepository eventRepository;
    private DlqHandler dlqHandler;
    private AuditService auditService;
    private EventRow sampleRow;
    private PipelineSpec continueSpec;
    private PipelineSpec throwSpec;

    @BeforeEach
    void setUp() {
        eventRepository = mock(EventRepository.class);
        dlqHandler = mock(DlqHandler.class);
        auditService = mock(AuditService.class);

        sampleRow = new EventRow(
                EVENT_ID,         // eventId
                ALG_ID,           // algorithmId
                DEVICE,           // deviceMasterKey
                "lifecycle",      // changeType
                "{\"v\":1}",      // prevVersionParams
                "{\"v\":2}",      // newVersionParams
                "prev-hash-fm",   // prevHash
                "fw-hash-fm",     // firmwareHash
                null,             // trainingSetClaim
                "{\"scope\":1}",  // applicableScope
                "OP-DEVICE-FM",   // pushedBy
                "2026-10-15T10:00:00Z",  // pushedAt
                "2026-10-15T10:00:01Z",  // enqueuedAt
                null,             // twoManConfirmedAt
                "transforming",   // status
                0.05,             // suspiciousScore
                null              // dlqReason
        );
        when(eventRepository.findByEventId(EVENT_ID)).thenReturn(Optional.of(sampleRow));

        continueSpec = new PipelineSpec(
                "CT", "CT-", "FailureMode CONTINUE 验证",
                List.of("com.cf.deviceairegistry.transformer.WhitelistTransformer"),
                List.of(),
                "CONTINUE", 100L, 16);
        throwSpec = new PipelineSpec(
                "CT", "CT-", "FailureMode THROW 验证",
                List.of("com.cf.deviceairegistry.transformer.WhitelistTransformer"),
                List.of(),
                "THROW", 100L, 16);
    }

    // ==================== Case 1: CONTINUE 模式 — 异常事件不终止 ====================

    @Test
    void failureMode_continue_pipelineException_doesNotThrow_andInvokesDlqAndAudit() throws Exception {
        // 准备一个会抛 PipelineException 的事件
        PipelineException exception = new PipelineException(EVENT_ID, WORKER,
                "PARAM_DRIFT 越界：new drift=0.45 > 0.30", null);

        // 反射调 handlePipelineException（private 方法，failureMode=CONTINUE）
        PipelineThread thread = new PipelineThread(continueSpec, eventRepository, dlqHandler,
                auditService, new AtomicBoolean(true));
        Method m = PipelineThread.class.getDeclaredMethod("handlePipelineException",
                PipelineException.class, FailureMode.class);
        m.setAccessible(true);

        // CONTINUE 路径：handlePipelineException 不抛异常，副作用齐全
        assertDoesNotThrow(() -> m.invoke(thread, exception, FailureMode.CONTINUE),
                "CONTINUE 模式下 handlePipelineException 不得抛异常");

        // 1) events.status 改写为 dlq
        verify(eventRepository, times(1)).updateStatus(eq(EVENT_ID), eq("dlq"),
                eq(null), anyString());
        // 2) DLQ 落盘
        verify(dlqHandler, atLeastOnce()).appendToDlq(eq(sampleRow), anyString(),
                eq("PIPELINE_EXCEPTION"), anyString());
        // 3) audit_log 写两条（transformer_failed + dlq_appended）
        verify(auditService, atLeastOnce()).recordAction(
                eq(AuditService.STEP_TRANSFORMER_FAILED), anyString(), eq(EVENT_ID),
                eq(ALG_ID), eq(DEVICE), eq(1.0), eq(null), eq(null), anyString());
        verify(auditService, atLeastOnce()).recordDlqAppended(eq(EVENT_ID), eq(ALG_ID),
                eq(DEVICE), anyString(), anyString());
    }

    // ==================== Case 2: THROW 模式 — 异常事件终止本线程 ====================

    @Test
    void failureMode_throw_pipelineException_reThrowsAndTerminatesThread() throws Exception {
        // THROW 模式：让 drainOnce 抛 PipelineException；run() 应先走
        // handlePipelineException 副作用（落 DLQ + audit），再 re-throw 终止本线程
        AtomicBoolean running = new AtomicBoolean(true);
        PipelineThread thread = new PipelineThread(throwSpec, eventRepository, dlqHandler,
                auditService, running);
        PipelineThread spy = Mockito.spy(thread);
        PipelineException exception = new PipelineException(EVENT_ID, WORKER,
                "FirmwareSignature 缺失：firmware_hash 为空", null);
        // drainOnce 是 package-private 方法，spy 可拦截
        doThrow(exception).when(spy).drainOnce();

        // 用独立线程跑 spy.run()；THROW 模式下 PipelineException 应逃出主循环
        AtomicBoolean rethrowObserved = new AtomicBoolean(false);
        Thread runner = new Thread(() -> {
            try {
                spy.run();
            } catch (PipelineException pe) {
                rethrowObserved.set(true);
                // THROW 路径预期：PipelineException 必须从 run() 逃出
                assertSame(exception, pe, "THROW 模式应原样抛出原 PipelineException");
            } catch (Throwable t) {
                throw new AssertionError("THROW 模式只应抛 PipelineException，不应有其他异常", t);
            }
        }, "test-pipeline-throw");
        runner.setDaemon(true);
        runner.start();

        runner.join(3000);

        // 端到端断言
        assertAll("THROW 模式端到端",
                () -> assertFalse(runner.isAlive(), "THROW 模式下 runner 线程应能在 PipelineException 抛出后退出"),
                () -> assertTrue(rethrowObserved.get(), "THROW 模式下 PipelineException 必须从 run() 逃出"),
                // THROW 模式仍然先走 handlePipelineException 副作用（落 DLQ + audit），再 re-throw
                () -> verify(dlqHandler, atLeastOnce()).appendToDlq(eq(sampleRow), anyString(),
                        eq("PIPELINE_EXCEPTION"), anyString()),
                () -> verify(auditService, atLeastOnce()).recordDlqAppended(eq(EVENT_ID), eq(ALG_ID),
                        eq(DEVICE), anyString(), anyString())
        );
    }
}
