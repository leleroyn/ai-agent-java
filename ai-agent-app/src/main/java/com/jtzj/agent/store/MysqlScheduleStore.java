package com.jtzj.agent.store;

import com.jtzj.agent.core.model.ScheduleRecord;
import com.jtzj.agent.core.model.ScheduleStatus;
import com.jtzj.agent.core.model.TriggerType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/** MySQL-backed schedule store with the same guarded-update discipline as {@link MysqlTaskStore}. */
@Repository
public class MysqlScheduleStore implements ScheduleStore {

    private static final Logger log = LoggerFactory.getLogger(MysqlScheduleStore.class);
    private static final int LOCK_RETRIES = 4;

    private static final String COLUMNS = """
            schedule_id, status, trigger_type, description, fire_at, cron_expr, timezone, next_fire_at,
            request_json, last_task_id, last_fired_at, fire_count, error_message, created_at, updated_at
            """;

    private static final RowMapper<ScheduleRecord> MAPPER = (rs, n) -> {
        ScheduleRecord r = new ScheduleRecord();
        r.setScheduleId(rs.getString("schedule_id"));
        r.setStatus(ScheduleStatus.fromWire(rs.getString("status")));
        r.setTriggerType(TriggerType.fromWire(rs.getString("trigger_type")));
        r.setDescription(rs.getString("description"));
        r.setFireAt(local(rs, "fire_at"));
        r.setCronExpr(rs.getString("cron_expr"));
        r.setTimezone(rs.getString("timezone"));
        r.setNextFireAt(local(rs, "next_fire_at"));
        r.setRequestJson(rs.getString("request_json"));
        r.setLastTaskId(rs.getString("last_task_id"));
        r.setLastFiredAt(local(rs, "last_fired_at"));
        int count = rs.getInt("fire_count");
        r.setFireCount(rs.wasNull() ? 0 : count);
        r.setErrorMessage(rs.getString("error_message"));
        r.setCreatedAt(local(rs, "created_at"));
        r.setUpdatedAt(local(rs, "updated_at"));
        return r;
    };

    private final JdbcTemplate jdbc;

    public MysqlScheduleStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static LocalDateTime local(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toLocalDateTime();
    }

    private static Timestamp ts(LocalDateTime value) {
        return value == null ? null : Timestamp.valueOf(value);
    }

    @Override
    public boolean insertIfAbsent(ScheduleRecord r) {
        String sql = """
                INSERT IGNORE INTO agent_schedule (
                    schedule_id, status, trigger_type, description, fire_at, cron_expr, timezone, next_fire_at,
                    request_json, fire_count, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
                """;
        LocalDateTime now = r.getCreatedAt() == null ? LocalDateTime.now() : r.getCreatedAt();
        try {
            return retryOnContention("insert schedule " + r.getScheduleId(), () ->
                    jdbc.update(sql,
                            r.getScheduleId(), r.getStatus().wire(), r.getTriggerType().wire(),
                            r.getDescription(),
                            ts(r.getFireAt()), r.getCronExpr(), r.getTimezone(), ts(r.getNextFireAt()),
                            r.getRequestJson(), ts(now), ts(now)) == 1);
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    @Override
    public Optional<ScheduleRecord> find(String scheduleId) {
        List<ScheduleRecord> rows = jdbc.query(
                "SELECT " + COLUMNS + " FROM agent_schedule WHERE schedule_id = ?", MAPPER, scheduleId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public List<ScheduleRecord> findDue(LocalDateTime now, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM agent_schedule"
                        + " WHERE status = 'active' AND next_fire_at <= ?"
                        + " ORDER BY next_fire_at ASC, schedule_id ASC LIMIT ?",
                MAPPER, ts(now), Math.max(1, limit));
    }

    @Override
    public List<ScheduleRecord> findStaleFiring(LocalDateTime before, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM agent_schedule"
                        + " WHERE status = 'firing' AND updated_at < ?"
                        + " ORDER BY updated_at ASC LIMIT ?",
                MAPPER, ts(before), Math.max(1, limit));
    }

    @Override
    public boolean claim(String scheduleId, LocalDateTime now) {
        return retryOnContention("claim schedule " + scheduleId, () ->
                jdbc.update("""
                        UPDATE agent_schedule
                           SET status = 'firing', error_message = NULL, updated_at = ?
                         WHERE schedule_id = ? AND status = 'active'
                        """, ts(now), scheduleId) == 1);
    }

    @Override
    public boolean releaseToActive(String scheduleId, String errorMessage, LocalDateTime now) {
        return retryOnContention("release schedule " + scheduleId, () ->
                jdbc.update("""
                        UPDATE agent_schedule
                           SET status = 'active', error_message = ?, updated_at = ?
                         WHERE schedule_id = ? AND status = 'firing'
                        """, truncate(errorMessage, 500), ts(now), scheduleId) == 1);
    }

    @Override
    public boolean markFired(String scheduleId, ScheduleStatus nextStatus, LocalDateTime nextFireAt,
                             String taskId, LocalDateTime now) {
        String sql = """
                UPDATE agent_schedule
                   SET status = ?, next_fire_at = ?, last_task_id = ?, last_fired_at = ?,
                       fire_count = fire_count + 1, error_message = NULL, updated_at = ?
                 WHERE schedule_id = ? AND status = 'firing'
                """;
        return retryOnContention("markFired schedule " + scheduleId, () ->
                jdbc.update(sql, nextStatus.wire(), ts(nextFireAt), taskId, ts(now), ts(now), scheduleId) == 1);
    }

    @Override
    public boolean rollForward(String scheduleId, LocalDateTime nextFireAt, String reason, LocalDateTime now) {
        return retryOnContention("rollForward schedule " + scheduleId, () ->
                jdbc.update("""
                        UPDATE agent_schedule
                           SET status = 'active', next_fire_at = ?, error_message = ?, updated_at = ?
                         WHERE schedule_id = ? AND status = 'firing'
                        """, ts(nextFireAt), truncate(reason, 500), ts(now), scheduleId) == 1);
    }

    @Override
    public boolean markSkipped(String scheduleId, String reason, LocalDateTime now) {
        return markTerminal(scheduleId, "skipped", reason, now);
    }

    @Override
    public boolean markEnded(String scheduleId, String reason, LocalDateTime now) {
        return markTerminal(scheduleId, "ended", reason, now);
    }

    private boolean markTerminal(String scheduleId, String status, String reason, LocalDateTime now) {
        return retryOnContention("mark " + status + " schedule " + scheduleId, () ->
                jdbc.update("""
                        UPDATE agent_schedule
                           SET status = ?, error_message = ?, updated_at = ?
                         WHERE schedule_id = ? AND status = 'firing'
                        """, status, truncate(reason, 500), ts(now), scheduleId) == 1);
    }

    @Override
    public boolean cancel(String scheduleId, LocalDateTime now) {
        return retryOnContention("cancel schedule " + scheduleId, () ->
                jdbc.update("""
                        UPDATE agent_schedule
                           SET status = 'cancelled', updated_at = ?
                         WHERE schedule_id = ? AND status IN ('active', 'firing')
                        """, ts(now), scheduleId) == 1);
    }

    @Override
    public boolean updateEditable(ScheduleRecord r, LocalDateTime now) {
        String sql = """
                UPDATE agent_schedule
                   SET description = ?, trigger_type = ?, fire_at = ?, cron_expr = ?, timezone = ?,
                       next_fire_at = ?, request_json = ?, status = 'active',
                       error_message = NULL, updated_at = ?
                 WHERE schedule_id = ? AND status <> 'firing'
                """;
        return retryOnContention("edit schedule " + r.getScheduleId(), () ->
                jdbc.update(sql,
                        r.getDescription(), r.getTriggerType().wire(), ts(r.getFireAt()), r.getCronExpr(),
                        r.getTimezone(), ts(r.getNextFireAt()), r.getRequestJson(), ts(now),
                        r.getScheduleId()) == 1);
    }

    @Override
    public long countByStatus(ScheduleStatus status) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_schedule WHERE status = ?", Long.class, status.wire());
        return count == null ? 0L : count;
    }

    @Override
    public List<ScheduleRecord> findAll(int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM agent_schedule"
                        + " ORDER BY created_at DESC LIMIT ?", MAPPER, Math.max(1, limit));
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

    private static String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }
}
