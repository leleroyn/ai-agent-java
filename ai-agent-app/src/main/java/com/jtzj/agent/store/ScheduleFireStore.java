package com.jtzj.agent.store;

import com.jtzj.agent.core.model.ScheduleFireOutcome;
import com.jtzj.agent.core.model.ScheduleFireRecord;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Append-only history of scheduled triggers. One row per planned instant: a retried (deferred)
 * instant keeps a single row, its {@code outcome} is replaced by the latest verdict and its
 * {@code attempts} counter grows. Task execution results are joined live from {@code agent_task},
 * never copied here.
 */
public interface ScheduleFireStore {

    /**
     * Upsert the verdict for one planned instant. Repeated calls for the same
     * {@code (scheduleId, dueAt)} increment {@code attempts} — this is what records a queue-full
     * retry that eventually fires (or is finally skipped).
     */
    void record(String scheduleId, LocalDateTime dueAt, String taskId,
                ScheduleFireOutcome outcome, String reason, LocalDateTime now);

    /** Newest planned instant first. */
    List<ScheduleFireRecord> findBySchedule(String scheduleId, int limit);

    /** Cross-schedule feed, newest settled instant first. */
    List<ScheduleFireRecord> findAll(int limit);
}
