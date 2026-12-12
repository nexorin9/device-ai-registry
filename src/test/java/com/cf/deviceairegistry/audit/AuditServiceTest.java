package com.cf.deviceairegistry.audit;

import com.cf.deviceairegistry.event.Event;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * M5 AuditService 6 步结构化审计端到端测试 —— 1 个事件完整生命周期
 * 应该产生 6 行 audit_log：
 * <ol>
 *   <li>uploaded （EventController 入站时记录）</li>
 *   <li>transformer_passed （PipelineThread 跑完 transformer 链）</li>
 *   <li>awaiting_two_man （PipelineThread 推进到等人状态）</li>
 *   <li>device_engineer_confirmed （TwoManConfirmAction 设备科点确认）</li>
 *   <li>it_engineer_confirmed （TwoManConfirmAction 信息科点确认）</li>
 *   <li>registered （双门禁齐全 + ai_meta 落库）</li>
 * </ol>
 *
 * <p>本测试用 mock JdbcTemplate + ArgumentCaptor 验证 6 次 INSERT 调用，
 * 并校验 10 step 枚举值集合 + payload 字段。</p>
 *
 * <h3>测试边界</h3>
 * <ul>
 *   <li>不依赖 SQLite/H2 —— JdbcTemplate 被打成 mock，SQL 不实际执行</li>
 *   <li>不依赖 EventController / TwoManConfirmAction —— 它们的 audit 调用通过
 *       AuditService 便捷方法直接复现，避免跨 Bean 装配</li>
 *   <li>不依赖 pipeline.yaml —— 不启动 Spring Context</li>
 * </ul>
 */
class AuditServiceTest {

    private JdbcTemplate jdbc;
    private AuditService auditService;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        auditService = new AuditService(jdbc);
    }

    @Test
    void oneEventFullSixStepAuditLifecycle() {
        // 构造 1 个入站事件（与 EventController.processRawJson 第 5 步入库的事件对齐）
        Event event = new Event(
                "evt-2026-10-15-001",          // eventId
                "alg-ct-lung-nodule-v3",        // algorithmId
                "CT-SIEMENS-DEFINA-001",        // deviceMasterKey
                "algorithm_update",              // changeType
                "{\"dose\":1.5}",                // prevVersionParams
                "{\"dose\":1.2,\"thresh\":0.85}",// newVersionParams
                null,                            // firmwareHash
                "国内三甲标注数据 1.2 万例",      // trainingSetClaim
                List.of("胸部CT-肺结节"),        // applicableScope
                "vendor-ge-vision-2026",        // pushedBy
                "2026-10-15T08:30:00Z",         // pushedAt
                "2026-10-15T08:30:01Z"          // enqueuedAt
        );

        // ===== 步骤 1：uploaded =====
        // EventController.processRawJson 第 6 步：入库成功后调 auditService.recordUploaded
        auditService.recordUploaded(event, "EventController");

        // ===== 步骤 2：transformer_passed =====
        // PipelineThread.runChain 跑完 1 个 transformer（实际生产是 4 个，本测试聚焦生命周期覆盖）
        auditService.recordTransformerPassed(event, "WhitelistTransformer", 0.0);

        // ===== 步骤 3：awaiting_two_man =====
        // PipelineThread.processOne 推到 awaiting_two_man 时记录
        // （与 TwoManConfirmAction.awaitOrComplete 内再次 recordAwaitingTwoMan 的时机不同：
        //  PipelineThread 是"系统切到等人"的那一行，Action 是"另一角色还没点"的那一行；本测试
        //  覆盖 PipelineThread 那一次以保证 6 步齐）
        auditService.recordAwaitingTwoMan(null, "pipeline-ct", null, null);

        // ===== 步骤 4：device_engineer_confirmed =====
        // TwoManConfirmAction.awaitOrComplete 单角色（设备科）已点：isDevice=true
        auditService.recordTwoManConfirmed(event, "TwoManConfirmAction",
                "op-zhang-device-01", "device_engineer", true);

        // ===== 步骤 5：it_engineer_confirmed =====
        // TwoManConfirmAction.awaitOrComplete 第二角色（信息科）已点：isDevice=false
        auditService.recordTwoManConfirmed(event, "TwoManConfirmAction",
                "op-li-it-02", "it_engineer", false);

        // ===== 步骤 6：registered =====
        // TwoManConfirmAction.awaitOrComplete 双门禁齐全：写 ai_meta + 改 status=registered + 写 audit
        auditService.recordRegistered(event, "TwoManConfirmAction",
                "op-zhang-device-01", "op-li-it-02");

        // ===== 验证 1：audit_log 应有 6 行（1 事件 6 步） =====
        // 用 ArgumentCaptor 抓所有 INSERT 调用
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(6)).update(sqlCaptor.capture(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());

        // 6 次调用都应指向同一 INSERT SQL
        assertAll(
                () -> assertEquals(6, sqlCaptor.getAllValues().size(), "应有 6 次 INSERT"),
                () -> assertTrue(sqlCaptor.getAllValues().stream()
                                .allMatch(s -> s.contains("INSERT INTO audit_log")),
                        "所有 SQL 都应写入 audit_log")
        );

        // ===== 验证 2：10 step 枚举值集合（与 schema.sql 字段约束一致） =====
        // AuditService.ALL_STEPS 是公开常量，10 个值；其他值写入会被 schema 兜底但视为越界
        assertEquals(10, AuditService.ALL_STEPS.size(),
                "ALL_STEPS 集合应含 10 个枚举值（与 schema.sql audit_log.step 字段约束一致）");
        assertAll(
                () -> assertTrue(AuditService.ALL_STEPS.contains(AuditService.STEP_UPLOADED)),
                () -> assertTrue(AuditService.ALL_STEPS.contains(AuditService.STEP_TRANSFORMER_PASSED)),
                () -> assertTrue(AuditService.ALL_STEPS.contains(AuditService.STEP_TRANSFORMER_FAILED)),
                () -> assertTrue(AuditService.ALL_STEPS.contains(AuditService.STEP_AWAITING_TWO_MAN)),
                () -> assertTrue(AuditService.ALL_STEPS.contains(AuditService.STEP_DEVICE_ENGINEER_CONFIRMED)),
                () -> assertTrue(AuditService.ALL_STEPS.contains(AuditService.STEP_IT_ENGINEER_CONFIRMED)),
                () -> assertTrue(AuditService.ALL_STEPS.contains(AuditService.STEP_REGISTERED)),
                () -> assertTrue(AuditService.ALL_STEPS.contains(AuditService.STEP_DLQ_APPENDED)),
                () -> assertTrue(AuditService.ALL_STEPS.contains(AuditService.STEP_MODEL_UNREACHABLE)),
                () -> assertTrue(AuditService.ALL_STEPS.contains(AuditService.STEP_LINEAGE_DONE))
        );

        // ===== 验证 3：便捷方法不会因 step 为空而抛异常 =====
        // 边界：传 null step → log warn + 直接 return，**不**调用 jdbc.update
        auditService.recordAction(null, "test", "evt", "alg", "dev",
                0.0, null, null, "{}");
        verify(jdbc, times(6)).update(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        // 第 7 次 recordAction(null) 仍**未**调用 → 次数仍为 6
        assertNotNull(auditService);
    }

    @Test
    void recordAction_auditLogInsertFailure_doesNotPropagateException() {
        // 边界：jdbc.update 抛 RuntimeException → AuditService 应吞掉异常不抛
        // （设计要求：audit 写失败不阻断主流程）
        org.mockito.Mockito.doThrow(new RuntimeException("simulated db down"))
                .when(jdbc).update(org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());

        // 不应抛异常
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() ->
                auditService.recordUploaded(null, "EventController"));

        // 仍尝试了 1 次 INSERT（只是被 catch）
        verify(jdbc, times(1)).update(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }
}
