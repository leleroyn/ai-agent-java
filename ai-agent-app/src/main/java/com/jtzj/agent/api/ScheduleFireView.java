package com.jtzj.agent.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.jtzj.agent.core.model.ScheduleFireRecord;

import java.time.LocalDateTime;

/**
 * One row of a schedule's trigger history. The {@code task*} fields are joined live from
 * {@code agent_task} so the reported status is never stale.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ScheduleFireView(
        String scheduleId,
        LocalDateTime dueAt,
        String taskId,
        String outcome,
        int attempts,
        String reason,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        String taskStatus,
        LocalDateTime taskCompletedAt,
        Long taskDurationMs,
        String taskErrorMessage) {

    public static ScheduleFireView of(ScheduleFireRecord r) {
        return new ScheduleFireView(
                r.getScheduleId(),
                r.getDueAt(),
                r.getTaskId(),
                r.getOutcome().wire(),
                r.getAttempts(),
                r.getReason(),
                r.getCreatedAt(),
                r.getUpdatedAt(),
                r.getTaskStatus(),
                r.getTaskCompletedAt(),
                r.getTaskDurationMs(),
                r.getTaskErrorMessage());
    }
}
