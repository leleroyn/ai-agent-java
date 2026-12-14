package com.jtzj.agent.store;

import com.jtzj.agent.core.model.ScheduleRecord;
import com.jtzj.agent.core.model.ScheduleStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Persistence for schedule definitions. {@code agent_schedule} is a definition table, not a work
 * queue — the work queue remains {@code agent_task}. Every state transition is a guarded update so
 * several service instances can scan the same table without double-firing a row.
 */
public interface ScheduleStore {

    /**
     * Insert only when the id is new — the idempotency primitive for schedule creation.
     *
     * @return true when this call created the row, false when the id already existed
     */
    boolean insertIfAbsent(ScheduleRecord record);

    Optional<ScheduleRecord> find(String scheduleId);

    /** Due rows for this tick: active and past their due instant, oldest first, bounded. */
    List<ScheduleRecord> findDue(LocalDateTime now, int limit);

    /** Firing rows abandoned by a dead scanner, eligible for reclaim. */
    List<ScheduleRecord> findStaleFiring(LocalDateTime before, int limit);

    /**
     * Atomically take one active row into {@code firing}. Exactly one scanner instance wins.
     *
     * @return true when this instance won the claim
     */
    boolean claim(String scheduleId, LocalDateTime now);

    /** Give a claimed row back to {@code active}, e.g. when submission hit a transient limit. */
    boolean releaseToActive(String scheduleId, String errorMessage, LocalDateTime now);

    /**
     * Record a successful submission. For ONCE the row goes terminal ({@code fired}); for CRON it
     * goes back to {@code active} with the next due instant. The transition is guarded by
     * {@code status='firing'} so a late/replayed scanner cannot write twice.
     */
    boolean markFired(String scheduleId, ScheduleStatus nextStatus, LocalDateTime nextFireAt,
                      String taskId, LocalDateTime now);

    /**
     * A CRON row was missed while the service was down: advance its due instant to a future
     * occurrence and keep it {@code active}, without counting it as a fire.
     */
    boolean rollForward(String scheduleId, LocalDateTime nextFireAt, String reason, LocalDateTime now);

    /** ONCE row fired too late — mark terminal {@code skipped} with a reason. */
    boolean markSkipped(String scheduleId, String reason, LocalDateTime now);

    /** CRON row with no further occurrence — mark terminal {@code ended}. */
    boolean markEnded(String scheduleId, String reason, LocalDateTime now);

    /**
     * Replace the mutable definition of one schedule: description, trigger rule, timezone and the
     * task payload snapshot, and moves the row back to {@code status='active'} so a terminal row
     * (fired / skipped / ended / cancelled) starts firing again on the new rule. {@code firing} is
     * the only excluded state: that row is being submitted from the snapshot the scanner read
     * before the claim, so an edit landing now would be silently ignored for that fire.
     *
     * @return true when the row existed, was not firing, and got rewritten
     */
    boolean updateEditable(ScheduleRecord record, LocalDateTime now);

    /** @return true when an active/firing row was moved to {@code cancelled} */
    boolean cancel(String scheduleId, LocalDateTime now);

    long countByStatus(ScheduleStatus status);

    List<ScheduleRecord> findAll(int limit);
}
