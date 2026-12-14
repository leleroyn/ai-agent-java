package com.jtzj.agent.store;

import com.jtzj.agent.core.model.ScheduleFireOutcome;
import com.jtzj.agent.core.model.ScheduleFireRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;

/** MySQL-backed trigger history, following the guarded-write style of {@link MysqlScheduleStore}. */
@Repository
public class MysqlScheduleFireStore implements ScheduleFireStore {

    private static final Logger log = LoggerFactory.getLogger(MysqlScheduleFireStore.class);
    private static final int LOCK_RETRIES = 4;

    private static final String SELECT_FROM = """
            SELECT f.id, f.schedule_id, f.due_at, f.task_id, f.outcome, f.attempts, f.reason,
                   f.created_at, f.updated_at,
                   t.status AS task_status, t.completed_at AS task_completed_at,
                   t.duration_ms AS task_duration_ms, t.error_message AS task_error_message
              FROM agent_schedule_fire f
              LEFT JOIN agent_task t ON t.task_id = f.task_id
            """;

    private static final RowMapper<ScheduleFireRecord> MAPPER = (rs, n) -> {
        ScheduleFireRecord r = new ScheduleFireRecord();
        r.setId(rs.getLong("id"));
        r.setScheduleId(rs.getString("schedule_id"));
        r.setDueAt(local(rs, "due_at"));
        r.setTaskId(rs.getString("task_id"));
        r.setOutcome(ScheduleFireOutcome.fromWire(rs.getString("outcome")));
        r.setAttempts(rs.getInt("attempts"));
        r.setReason(rs.getString("reason"));
        r.setCreatedAt(local(rs, "created_at"));
        r.setUpdatedAt(local(rs, "updated_at"));
        r.setTaskStatus(rs.getString("task_status"));
        r.setTaskCompletedAt(local(rs, "task_completed_at"));
        long duration = rs.getLong("task_duration_ms");
        r.setTaskDurationMs(rs.wasNull() ? null : duration);
        r.setTaskErrorMessage(rs.getString("task_error_message"));
        return r;
    };

    private final JdbcTemplate jdbc;

    public MysqlScheduleFireStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void record(String scheduleId, LocalDateTime dueAt, String taskId,
                       ScheduleFireOutcome outcome, String reason, LocalDateTime now) {
        String sql = """
                INSERT INTO agent_schedule_fire
                    (schedule_id, due_at, task_id, outcome, attempts, reason, created_at, updated_at)
                VALUES (?, ?, ?, ?, 1, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    task_id = COALESCE(VALUES(task_id), task_id),
                    outcome = VALUES(outcome),
                    attempts = attempts + 1,
                    reason = VALUES(reason),
                    updated_at = VALUES(updated_at)
                """;
        retryOnContention("record fire " + scheduleId + "@" + dueAt, () -> {
            jdbc.update(sql, scheduleId, ts(dueAt), taskId, outcome.wire(),
                    truncate(reason, 500), ts(now), ts(now));
            return null;
        });
    }

    @Override
    public List<ScheduleFireRecord> findBySchedule(String scheduleId, int limit) {
        return jdbc.query(SELECT_FROM + " WHERE f.schedule_id = ? ORDER BY f.due_at DESC LIMIT ?",
                MAPPER, scheduleId, Math.max(1, limit));
    }

    @Override
    public List<ScheduleFireRecord> findAll(int limit) {
        return jdbc.query(SELECT_FROM + " ORDER BY f.updated_at DESC LIMIT ?",
                MAPPER, Math.max(1, limit));
    }

    private <T> T retryOnContention(String what, Supplier<T> action) {
        int losses = 0;
        while (true) {
            try {
                return action.get();
            } catch (ConcurrencyFailureException e) {
                losses++;
                if (losses >= LOCK_RETRIES) {
                    log.error("{} still losing locks after {} attempts", what, losses, e);
                    throw e;
                }
                log.warn("{} lost a lock ({}); retry {}/{}",
                        what, e.getClass().getSimpleName(), losses, LOCK_RETRIES - 1);
                try {
                    Thread.sleep(50L * losses);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private static LocalDateTime local(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toLocalDateTime();
    }

    private static Timestamp ts(LocalDateTime value) {
        return value == null ? null : Timestamp.valueOf(value);
    }

    private static String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }
}
