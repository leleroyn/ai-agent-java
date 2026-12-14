package com.jtzj.agent.service;

import com.jtzj.agent.core.config.AgentProperties;
import com.jtzj.agent.core.error.ErrorCodes;
import com.jtzj.agent.core.model.AgentTaskRequest;
import com.jtzj.agent.core.model.ScheduleFireOutcome;
import com.jtzj.agent.core.model.ScheduleRecord;
import com.jtzj.agent.core.model.ScheduleStatus;
import com.jtzj.agent.core.model.TriggerType;
import com.jtzj.agent.store.ScheduleFireStore;
import com.jtzj.agent.store.ScheduleStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Scans {@code agent_schedule} for due rows and submits their stored task payloads into the normal
 * queue. A single daemon thread with guarded claims keeps multi-instance firing safe: exactly one
 * instance wins {@code active -> firing}, and submission is idempotent via a deterministic taskId.
 *
 * <p>No catch-up burst: a row whose due instant predates the grace window is treated as missed —
 * ONCE becomes {@code skipped}, CRON rolls forward to its next future occurrence. A scanner that
 * dies mid-claim leaves a {@code firing} row, reclaimed by the stale-firing sweep (re-submission
 * is safe because the derived taskId is a function of the schedule id and the due instant).
 */
@Component
public class ScheduleScanner implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(ScheduleScanner.class);

    private final ScheduleStore store;
    private final ScheduleFireStore fireStore;
    private final ScheduleService schedules;
    private final AgentTaskService tasks;
    private final AgentProperties props;
    private final String workerId = "sched-" + UUID.randomUUID().toString().substring(0, 8);

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "agent-schedule-scanner");
        t.setDaemon(true);
        return t;
    });

    public ScheduleScanner(ScheduleStore store, ScheduleFireStore fireStore, ScheduleService schedules,
                           AgentTaskService tasks, AgentProperties props) {
        this.store = store;
        this.fireStore = fireStore;
        this.schedules = schedules;
        this.tasks = tasks;
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        AgentProperties.Schedule cfg = props.getSchedule();
        if (!cfg.isEnabled()) {
            log.info("schedule scanner disabled (agent.schedule.enabled=false)");
            return;
        }
        reclaimStale();
        long intervalMs = Math.max(200L, cfg.getScanIntervalMs());
        scheduler.scheduleWithFixedDelay(this::scanQuietly, 0, intervalMs, TimeUnit.MILLISECONDS);
        log.info("schedule scanner started workerId={} interval={}ms grace={}s stale={}s zone={}",
                workerId, intervalMs, cfg.getMissGraceSeconds(), cfg.getStaleFiringSeconds(),
                cfg.getDefaultTimezone());
    }

    private void scanQuietly() {
        try {
            scan();
        } catch (Exception e) {
            log.warn("schedule scan failed: {}", e.toString());
        }
    }

    void scan() {
        AgentProperties.Schedule cfg = props.getSchedule();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime graceCutoff = now.minusSeconds(Math.max(0, cfg.getMissGraceSeconds()));

        reclaimStale();

        int batch = Math.max(1, cfg.getBatchSize());
        List<ScheduleRecord> due = store.findDue(now, batch);
        for (ScheduleRecord row : due) {
            if (!store.claim(row.getScheduleId(), now)) {
                continue; // another instance won this row
            }
            try {
                dispatch(row, now, graceCutoff);
            } catch (Exception e) {
                String reason = "dispatch error: " + e.getMessage();
                log.warn("schedule {} failed: {}", row.getScheduleId(), e.toString());
                store.releaseToActive(row.getScheduleId(), reason, now);
                recordFire(row.getScheduleId(), row.getNextFireAt(), null,
                        ScheduleFireOutcome.FAILED, reason, now);
            }
        }
    }

    private void dispatch(ScheduleRecord row, LocalDateTime now, LocalDateTime graceCutoff) {
        String id = row.getScheduleId();
        ZoneId zone = resolveZone(row.getTimezone());
        LocalDateTime dueAt = row.getNextFireAt();

        // Missed while the service was down: no catch-up.
        if (dueAt.isBefore(graceCutoff)) {
            if (row.getTriggerType() == TriggerType.CRON) {
                LocalDateTime next = nextFuture(row, zone, now);
                if (next == null) {
                    String reason = "cron has no future occurrence after miss";
                    store.markEnded(id, reason, now);
                    recordFire(id, dueAt, null, ScheduleFireOutcome.ENDED, reason, now);
                } else {
                    String reason = "missed while service down";
                    store.rollForward(id, next, reason, now);
                    recordFire(id, dueAt, null, ScheduleFireOutcome.SKIPPED, reason, now);
                }
                log.info("schedule {} missed, rolled forward to {}", id, next);
            } else {
                String reason = "missed while service down (due " + dueAt + ")";
                store.markSkipped(id, reason, now);
                recordFire(id, dueAt, null, ScheduleFireOutcome.SKIPPED, reason, now);
                log.info("schedule {} skipped (missed due {})", id, dueAt);
            }
            return;
        }

        String taskId = deriveTaskId(id, dueAt, zone);
        AgentTaskRequest payload = schedules.deserialize(row.getRequestJson());
        AgentTaskRequest forced = forceAsync(payload, taskId);

        try {
            AgentTaskService.Submission submission = tasks.submit(forced);
            if (row.getTriggerType() == TriggerType.ONCE) {
                store.markFired(id, ScheduleStatus.FIRED, dueAt, taskId, now);
            } else {
                LocalDateTime next = nextFuture(row, zone, now);
                // Terminal ENDED but fire_count/last_task_id still recorded; null next means the
                // expression has no further occurrence in its supported range.
                store.markFired(id, next == null ? ScheduleStatus.ENDED : ScheduleStatus.ACTIVE,
                        next == null ? dueAt : next, taskId, now);
            }
            log.info("schedule {} fired task={} type={} created={}", id, taskId,
                    row.getTriggerType().wire(), submission.created());
            recordFire(id, dueAt, taskId, ScheduleFireOutcome.FIRED,
                    submission.created() ? null : "idempotent replay of same due instant", now);
        } catch (com.jtzj.agent.core.error.AgentException e) {
            if (ErrorCodes.CONCURRENCY_LIMITED.equals(e.getCode())) {
                String reason = "queue full, retry next tick";
                store.releaseToActive(id, reason, now);
                recordFire(id, dueAt, null, ScheduleFireOutcome.DEFERRED, reason, now);
                log.info("schedule {} deferred (queue full)", id);
            } else {
                // Invalid stored payload: never let a poison row spin every tick.
                String reason = e.getCode() + ": " + e.getMessage();
                store.markSkipped(id, reason, now);
                recordFire(id, dueAt, null, ScheduleFireOutcome.SKIPPED, reason, now);
                log.warn("schedule {} skipped on submit error {} {}", id, e.getCode(), e.getMessage());
            }
        }
    }

    /** History is observational: a failed write must never break scheduling. */
    private void recordFire(String scheduleId, LocalDateTime dueAt, String taskId,
                            ScheduleFireOutcome outcome, String reason, LocalDateTime now) {
        try {
            fireStore.record(scheduleId, dueAt, taskId, outcome, reason, now);
        } catch (Exception e) {
            log.warn("schedule {} fire-history write failed ({}): {}", scheduleId, outcome.wire(), e.toString());
        }
    }

    /**
     * Deterministic taskId: schedule id + the due instant's epoch millis. Replaying the same due
     * instant after a crash yields the same id, so {@code submit}'s idempotency prevents a second
     * run. scheduleId is capped at 34 chars, so the 1+13 char suffix keeps us under the 64-char
     * taskId limit.
     */
    static String deriveTaskId(String scheduleId, LocalDateTime dueAt, ZoneId zone) {
        long epochMillis = dueAt.atZone(zone).toInstant().toEpochMilli();
        return scheduleId + "-" + epochMillis;
    }

    /** options.sync is forced off: a scheduled run has no caller blocked in HTTP. */
    private static AgentTaskRequest forceAsync(AgentTaskRequest payload, String taskId) {
        return new AgentTaskRequest(taskId, payload.instruction(), payload.outputSchema(),
                payload.skills(), payload.model(), null, payload.metadata(), payload.callbackUrl());
    }

    private LocalDateTime nextFuture(ScheduleRecord row, ZoneId zone, LocalDateTime now) {
        return schedules.nextOccurrence(row.getCronExpr(), zone, now);
    }

    private ZoneId resolveZone(String value) {
        String id = value == null || value.isBlank() ? props.getSchedule().getDefaultTimezone() : value;
        try {
            return ZoneId.of(id);
        } catch (Exception e) {
            return ZoneId.of(props.getSchedule().getDefaultTimezone());
        }
    }

    private void reclaimStale() {
        int staleSeconds = Math.max(30, props.getSchedule().getStaleFiringSeconds());
        LocalDateTime before = LocalDateTime.now().minusSeconds(staleSeconds);
        int batch = Math.max(1, props.getSchedule().getBatchSize());
        List<ScheduleRecord> stale = store.findStaleFiring(before, batch);
        for (ScheduleRecord row : stale) {
            if (store.releaseToActive(row.getScheduleId(), "reclaimed stale firing", LocalDateTime.now())) {
                log.warn("schedule {} reclaimed from stale firing", row.getScheduleId());
            }
        }
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
        log.info("schedule scanner stopped; firing rows will be reclaimed after the stale window");
    }
}
