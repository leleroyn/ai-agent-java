package com.jtzj.agent.store;

import com.jtzj.agent.core.model.ScheduleFireOutcome;
import com.jtzj.agent.core.model.ScheduleFireRecord;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Real-MySQL check of the schedule fire history. Skipped unless {@code AGENT_TEST_DB_URL} is set,
 * so the default build stays hermetic. Use an isolated database: setUp clears both tables.
 */
class MysqlScheduleFireStoreIntegrationTest {

    private static final String URL = System.getenv("AGENT_TEST_DB_URL");
    private static MysqlScheduleFireStore store;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void setUp() {
        Assumptions.assumeTrue(URL != null && !URL.isBlank(),
                "set AGENT_TEST_DB_URL to run the schedule-fire integration test");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL, "agent", "agent"));
        store = new MysqlScheduleFireStore(jdbc);
        jdbc.update("DELETE FROM agent_schedule_fire");
        jdbc.update("DELETE FROM agent_task");
    }

    /** A deferred instant that later fires must stay ONE row, with attempts=2 and the final verdict. */
    @Test
    void deferredThenFiredStaysSingleRowWithAttempts() {
        String sid = "it-upsert";
        LocalDateTime due = LocalDateTime.of(2026, 12, 15, 8, 30);
        LocalDateTime t0 = LocalDateTime.of(2026, 12, 15, 8, 30, 1);

        store.record(sid, due, null, ScheduleFireOutcome.DEFERRED, "queue full, retry next tick", t0);
        store.record(sid, due, sid + "-task", ScheduleFireOutcome.FIRED, null, t0.plusSeconds(2));

        List<ScheduleFireRecord> rows = store.findBySchedule(sid, 10);
        assertEquals(1, rows.size(), "same planned instant must stay a single row");
        ScheduleFireRecord r = rows.get(0);
        assertEquals(ScheduleFireOutcome.FIRED, r.getOutcome());
        assertEquals(2, r.getAttempts());
        assertEquals(sid + "-task", r.getTaskId());
        assertEquals(due, r.getDueAt());
        assertEquals(t0, r.getCreatedAt());
        assertEquals(t0.plusSeconds(2), r.getUpdatedAt());
        assertNull(r.getReason());
    }

    /** Task status is joined live: changing agent_task must be visible without touching history. */
    @Test
    void taskStatusIsJoinedLive() {
        String sid = "it-join";
        String taskId = "it-join-task";
        LocalDateTime due = LocalDateTime.of(2026, 12, 15, 9, 0);
        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 9, 0, 1);

        insertTask(taskId, "accepted", now);
        store.record(sid, due, taskId, ScheduleFireOutcome.FIRED, null, now);

        assertEquals("accepted", store.findBySchedule(sid, 10).get(0).getTaskStatus());

        jdbc.update("UPDATE agent_task SET status = ?, completed_at = ?, duration_ms = ?, error_message = ?"
                        + " WHERE task_id = ?",
                "failed", Timestamp.valueOf(now.plusSeconds(5)), 4321L, "boom", taskId);
        ScheduleFireRecord after = store.findBySchedule(sid, 10).get(0);
        assertEquals("failed", after.getTaskStatus());
        assertEquals(now.plusSeconds(5), after.getTaskCompletedAt());
        assertEquals(4321L, after.getTaskDurationMs());
        assertEquals("boom", after.getTaskErrorMessage());
    }

    /** Non-fire outcomes never carry a taskId, and keep their reason. */
    @Test
    void nonFireOutcomesKeepReasonAndNoTaskId() {
        LocalDateTime base = LocalDateTime.of(2026, 12, 15, 10, 0);
        store.record("it-skipped", base, null, ScheduleFireOutcome.SKIPPED, "missed while service down", base);
        store.record("it-ended", base.plusMinutes(1), null, ScheduleFireOutcome.ENDED, "cron exhausted", base.plusMinutes(1));
        store.record("it-failed", base.plusMinutes(2), null, ScheduleFireOutcome.FAILED, "dispatch error: boom", base.plusMinutes(2));

        ScheduleFireRecord skipped = store.findBySchedule("it-skipped", 10).get(0);
        assertEquals(ScheduleFireOutcome.SKIPPED, skipped.getOutcome());
        assertEquals("missed while service down", skipped.getReason());
        assertNull(skipped.getTaskId());
        assertNull(skipped.getTaskStatus());

        assertEquals(ScheduleFireOutcome.ENDED, store.findBySchedule("it-ended", 10).get(0).getOutcome());

        ScheduleFireRecord failed = store.findBySchedule("it-failed", 10).get(0);
        assertEquals(ScheduleFireOutcome.FAILED, failed.getOutcome());
        assertEquals("dispatch error: boom", failed.getReason());
        assertNull(failed.getTaskId());
    }

    /** Cross-schedule feed is ordered by the last settled instant, not by planned instant. */
    @Test
    void feedIsOrderedBySettledTime() {
        LocalDateTime base = LocalDateTime.of(2026, 12, 15, 11, 0);
        store.record("it-feed-old-due", base.minusDays(1), null, ScheduleFireOutcome.SKIPPED, "old due", base);
        store.record("it-feed-new-due", base, null, ScheduleFireOutcome.ENDED, "new due", base.plusMinutes(1));

        List<ScheduleFireRecord> feed = store.findAll(50);
        assertEquals("it-feed-new-due", feed.get(0).getScheduleId());
        assertEquals("it-feed-old-due", feed.get(1).getScheduleId());
    }

    private static void insertTask(String taskId, String status, LocalDateTime now) {
        jdbc.update("INSERT INTO agent_task"
                        + " (task_id, status, instruction, timeout_seconds, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?)",
                taskId, status, "integration check", 120,
                Timestamp.valueOf(now), Timestamp.valueOf(now));
    }
}
