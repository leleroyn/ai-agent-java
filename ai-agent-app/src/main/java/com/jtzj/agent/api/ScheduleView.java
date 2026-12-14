package com.jtzj.agent.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.jtzj.agent.core.model.ScheduleRecord;

import java.time.LocalDateTime;

/**
 * Response for the schedule endpoints. The stored request payload is intentionally not echoed —
 * callers already own it; only the schedule's own state and fire history are exposed.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ScheduleView(
        String scheduleId,
        String status,
        String triggerType,
        String description,
        LocalDateTime fireAt,
        String cron,
        String timezone,
        LocalDateTime nextFireAt,
        String lastTaskId,
        LocalDateTime lastFiredAt,
        int fireCount,
        String errorMessage,
        LocalDateTime createdAt) {

    public static ScheduleView of(ScheduleRecord r) {
        return new ScheduleView(
                r.getScheduleId(),
                r.getStatus().wire(),
                r.getTriggerType().wire(),
                r.getDescription(),
                r.getFireAt(),
                r.getCronExpr(),
                r.getTimezone(),
                r.getNextFireAt(),
                r.getLastTaskId(),
                r.getLastFiredAt(),
                r.getFireCount(),
                r.getErrorMessage(),
                r.getCreatedAt());
    }
}
