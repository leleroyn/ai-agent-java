package com.jtzj.agent.core.model;

import java.time.LocalDateTime;

/**
 * Persisted schedule row (mutable, updated in place across its lifecycle).
 *
 * <p>All timestamps are {@link LocalDateTime} wall-clock values in the schedule's own
 * {@code timezone}: cron is a calendar concept, so keeping it as a wall clock avoids the
 * UTC/local drift that {@code Instant} would introduce against a MySQL {@code DATETIME} column.
 * JSON-bearing fields are text so the store does not depend on column JSON types.
 */
public class ScheduleRecord {

    private String scheduleId;
    private ScheduleStatus status;
    private TriggerType triggerType;

    /** Human-readable label for operator-facing lists. Pure metadata: never used by the scanner. */
    private String description;

    /** ONCE: the wall-clock moment to fire. CRON: null (nextFireAt drives the scan). */
    private LocalDateTime fireAt;
    /** CRON: Spring 6-field cron expression "sec min hour day month weekday". */
    private String cronExpr;
    /** IANA zone id, e.g. Asia/Shanghai; used to derive the deterministic taskId suffix. */
    private String timezone;
    /** The moment the scanner compares against; unified for both trigger types. */
    private LocalDateTime nextFireAt;

    /** Full AgentTaskRequest snapshot, serialised as text with the HTTP-side (Jackson 3) mapper. */
    private String requestJson;

    /** Last submitted agent task, for tracing from a schedule to its runs. */
    private String lastTaskId;
    private LocalDateTime lastFiredAt;
    private int fireCount;

    /** Human-readable reason when the scanner could not submit (e.g. queue full on final attempt). */
    private String errorMessage;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public String getScheduleId() {
        return scheduleId;
    }

    public void setScheduleId(String scheduleId) {
        this.scheduleId = scheduleId;
    }

    public ScheduleStatus getStatus() {
        return status;
    }

    public void setStatus(ScheduleStatus status) {
        this.status = status;
    }

    public TriggerType getTriggerType() {
        return triggerType;
    }

    public void setTriggerType(TriggerType triggerType) {
        this.triggerType = triggerType;
    }

    public LocalDateTime getFireAt() {
        return fireAt;
    }

    public void setFireAt(LocalDateTime fireAt) {
        this.fireAt = fireAt;
    }

    public String getCronExpr() {
        return cronExpr;
    }

    public void setCronExpr(String cronExpr) {
        this.cronExpr = cronExpr;
    }

    public String getTimezone() {
        return timezone;
    }

    public void setTimezone(String timezone) {
        this.timezone = timezone;
    }

    public LocalDateTime getNextFireAt() {
        return nextFireAt;
    }

    public void setNextFireAt(LocalDateTime nextFireAt) {
        this.nextFireAt = nextFireAt;
    }

    public String getRequestJson() {
        return requestJson;
    }

    public void setRequestJson(String requestJson) {
        this.requestJson = requestJson;
    }

    public String getLastTaskId() {
        return lastTaskId;
    }

    public void setLastTaskId(String lastTaskId) {
        this.lastTaskId = lastTaskId;
    }

    public LocalDateTime getLastFiredAt() {
        return lastFiredAt;
    }

    public void setLastFiredAt(LocalDateTime lastFiredAt) {
        this.lastFiredAt = lastFiredAt;
    }

    public int getFireCount() {
        return fireCount;
    }

    public void setFireCount(int fireCount) {
        this.fireCount = fireCount;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }
}
