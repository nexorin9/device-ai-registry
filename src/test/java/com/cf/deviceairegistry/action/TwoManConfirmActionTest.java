package com.cf.deviceairegistry.action;

import com.cf.deviceairegistry.aimeta.AiMetaRepository;
import com.cf.deviceairegistry.aimeta.AiMetaRepository.AiMetaRow;
import com.cf.deviceairegistry.audit.AuditService;
import com.cf.deviceairegistry.event.DuplicateConfirmException;
import com.cf.deviceairegistry.event.Event;
import com.cf.deviceairegistry.event.EventRepository;
import com.cf.deviceairegistry.event.EventRepository.EventRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TwoManConfirmAction 3 件覆盖：
 *
 * <ol>
 *   <li>第一角色确认 → ActionOutcome.AWAIT + events.status=awaiting_two_man + audit_log 2 行
 *       （device_engineer_confirmed + awaiting_two_man） + ai_meta 0 行</li>
 *   <li>第二角色确认（不同角色）→ ActionOutcome.PROCEED + events.status=registered +
 *       audit_log 4 行（双方 confirmed + registered） + ai_meta 1 行</li>
 *   <li>同角色二次确认 → 抛 {@link DuplicateConfirmException}（HTTP 409 语义），
 *       <strong>不</strong>写 ai_meta，<strong>不</strong>改 status</li>
 * </ol>
 *
 * <p>走真实 SQLite（@TempDir）+ JdbcTemplate 写入，断言业务语义。
 * 不启 Spring（直接 new JdbcTemplate + TransactionTemplate）。</p>
 */
@ExtendWith(MockitoExtension.class)
class TwoManConfirmActionTest {

    @TempDir
    Path tmp;

    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private EventRepository eventRepository;
    private AiMetaRepository aiMetaRepository;
    @Mock
    private AuditService auditService;   // 用 mock：本次只关心 events/ai_meta 状态
    private TransactionTemplate tx;
    private TwoManConfirmAction action;

    @BeforeEach
    void setUp() throws Exception {
        // 1. 真实 SQLite
        Path dbPath = tmp.resolve("test-two-man.db");
        dataSource = new DriverManagerDataSource("jdbc:sqlite:" + dbPath.toAbsolutePath());
        jdbc = new JdbcTemplate(dataSource);
        DataSourceTransactionManager txMgr = new DataSourceTransactionManager(dataSource);
        tx = new TransactionTemplate(txMgr);

        // 2. 加载 schema
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            String schema = Files.readString(Path.of("device-ai-registry/src/main/resources/db/schema.sql"));
            // SQLite 不支持 schema 中的多行注释，先去掉 -- 注释行
            StringBuilder ddl = new StringBuilder();
            for (String line : schema.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("--") || trimmed.isEmpty()) continue;
                ddl.append(line).append("\n");
            }
            // SQLite 不支持 CREATE INDEX IF NOT EXISTS 与 CREATE TABLE IF NOT EXISTS 在同 executeBatch 里出错？
            // 实际支持。逐行 exec
            for (String stmt : ddl.toString().split(";")) {
                String s = stmt.trim();
                if (s.isEmpty()) continue;
                st.execute(s);
            }
        }

        // 3. 构造仓储
        eventRepository = new EventRepository(jdbc);
        aiMetaRepository = new AiMetaRepository(jdbc);
        action = new TwoManConfirmAction(eventRepository, aiMetaRepository, auditService, jdbc, tx);

        // 4. 预置一条 status=action_triggering 的事件
        Event seed = new Event(
                "evt-twoman-001",
                "algo-ct-lung-nodule-v2",
                "CT-CT01-A100",
                "algorithm_update",
                "{\"threshold\":0.5}",
                "{\"threshold\":0.55}",
                null,
                null,
                "<EXAMPLE_VENDOR_TRAINING>",
                List.of("chest"),
                "<EXAMPLE_VENDOR>",
                "2026-10-15T10:00:00Z",
                Instant.now().toString()
        );
        eventRepository.insert(seed, "action_triggering");
    }

    private ConfirmContext deviceCtx() {
        return new ConfirmContext("op-device-001", ConfirmContext.ROLE_DEVICE_ENGINEER,
                "sess-device-001", Instant.now().toString());
    }

    private ConfirmContext itCtx() {
        return new ConfirmContext("op-it-001", ConfirmContext.ROLE_IT_ENGINEER,
                "sess-it-001", Instant.now().toString());
    }

    private ConfirmContext deviceCtxDup() {
        return new ConfirmContext("op-device-001", ConfirmContext.ROLE_DEVICE_ENGINEER,
                "sess-device-002", Instant.now().toString());  // 不同 session_id 也算重放
    }

    @Test
    void first_device_engineer_confirm_returns_await_and_sets_awaiting_two_man() {
        EventRow row = eventRepository.findByEventId("evt-twoman-001").orElseThrow();

        ActionOutcome out = action.execute(deviceCtx(), row);

        assertEquals(ActionOutcome.AWAIT, out, "首门禁确认应返回 AWAIT");

        // events.status → awaiting_two_man
        EventRow after = eventRepository.findByEventId("evt-twoman-001").orElseThrow();
        assertEquals("awaiting_two_man", after.status(), "events.status 应切到 awaiting_two_man");
        assertNull(after.twoManConfirmedAt(), "单人确认时 two_man_confirmed_at 仍为空");

        // audit_log 被写：device_engineer_confirmed + awaiting_two_man 各 1 行
        Long confirmedRows = jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event_id=? AND step='device_engineer_confirmed'",
                Long.class, "evt-twoman-001");
        Long awaitingRows = jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event_id=? AND step='awaiting_two_man'",
                Long.class, "evt-twoman-001");
        assertEquals(1L, confirmedRows, "device_engineer_confirmed 应有 1 行");
        assertEquals(1L, awaitingRows, "awaiting_two_man 应有 1 行");

        // ai_meta 仍为空
        assertEquals(0L, aiMetaRepository.count(), "首门禁未注册，ai_meta 应仍 0 行");
    }

    @Test
    void both_roles_confirmed_registers_event_inserts_ai_meta_and_writes_4_audit_rows() {
        EventRow row = eventRepository.findByEventId("evt-twoman-001").orElseThrow();

        // 第一步：设备科
        ActionOutcome first = action.execute(deviceCtx(), row);
        assertEquals(ActionOutcome.AWAIT, first);

        // 第二步：信息科
        EventRow awaiting = eventRepository.findByEventId("evt-twoman-001").orElseThrow();
        assertEquals("awaiting_two_man", awaiting.status());

        ActionOutcome second = action.execute(itCtx(), awaiting);
        assertEquals(ActionOutcome.PROCEED, second, "双门禁齐全应返回 PROCEED");

        // events.status → registered
        EventRow registered = eventRepository.findByEventId("evt-twoman-001").orElseThrow();
        assertEquals("registered", registered.status(), "events.status 应切到 registered");
        assertNotNull(registered.twoManConfirmedAt(), "双门禁齐全应写 two_man_confirmed_at");
        assertEquals(0.0, registered.suspiciousScore(), 0.0001, "registered 应清零 suspicious_score");

        // ai_meta 写 1 行
        assertEquals(1L, aiMetaRepository.count(), "双门禁齐全应写 1 行 ai_meta");
        Optional<AiMetaRow> aiOpt = aiMetaRepository.findByAlgorithmIdLatest("algo-ct-lung-nodule-v2");
        assertTrue(aiOpt.isPresent());
        AiMetaRow ai = aiOpt.get();
        assertEquals("evt-twoman-001", ai.eventId());
        assertEquals("op-device-001", ai.confirmedByDevice());
        assertEquals("op-it-001", ai.confirmedByIt());
        assertEquals("CT-CT01-A100", ai.deviceMasterKey());

        // audit_log 总行数：2(device_engineer_confirmed + awaiting_two_man) + 1(it_engineer_confirmed) + 1(registered) = 4
        Long total = jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event_id=?",
                Long.class, "evt-twoman-001");
        assertEquals(4L, total, "双门禁齐全后 audit_log 应共 4 行");
    }

    @Test
    void same_role_confirm_twice_throws_409_and_does_not_change_state() {
        EventRow row = eventRepository.findByEventId("evt-twoman-001").orElseThrow();

        // 第一次：设备科
        ActionOutcome first = action.execute(deviceCtx(), row);
        assertEquals(ActionOutcome.AWAIT, first);

        // 第二次：同角色（设备科）→ 应抛 DuplicateConfirmException
        EventRow awaiting = eventRepository.findByEventId("evt-twoman-001").orElseThrow();
        DuplicateConfirmException ex = assertThrows(
                DuplicateConfirmException.class,
                () -> action.execute(deviceCtxDup(), awaiting),
                "同角色二次确认应抛 DuplicateConfirmException"
        );
        assertEquals("evt-twoman-001", ex.getEventId());
        assertEquals("op-device-001", ex.getOperatorId());
        assertEquals("device_engineer", ex.getOperatorRole());

        // 状态应保持 awaiting_two_man（不被异常推进）
        EventRow afterErr = eventRepository.findByEventId("evt-twoman-001").orElseThrow();
        assertEquals("awaiting_two_man", afterErr.status(), "重放后 status 应保持 awaiting_two_man");
        assertNull(afterErr.twoManConfirmedAt(), "重放后 two_man_confirmed_at 仍为空");

        // ai_meta 仍 0 行
        assertEquals(0L, aiMetaRepository.count(), "重放未注册，ai_meta 应仍 0 行");
    }

    @Test
    void invalid_role_throws_IllegalArgumentException() {
        EventRow row = eventRepository.findByEventId("evt-twoman-001").orElseThrow();
        ConfirmContext bad = new ConfirmContext("op-x", "admin", "sess-x", Instant.now().toString());

        assertThrows(IllegalArgumentException.class, () -> action.execute(bad, row),
                "非白名单 role 应抛 IllegalArgumentException");
    }
}
