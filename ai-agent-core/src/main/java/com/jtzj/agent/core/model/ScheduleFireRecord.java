package com.jtzj.agent.core.model;

import java.time.LocalDateTime;

/**
 * One planned trigger of a schedule, as appended to {@code agent_schedule_fire}.
 *
 * <p>{@code dueAt} is the planned wall-clock instant (the same value used to derive the taskId);
 * {@code createdAt}/{@code updatedAt} are when the scanner first tried / last settled it. The
 * {@code task*} fields are not stored in this table — they are joined live from {@code agent_task}
 * on read so the task's final status is always current.
 */
public class ScheduleFireRecord {

    private long id;
    private String scheduleId;
    private LocalDateTime dueAt;
    private String taskId;
    private ScheduleFireOutcome outcome;
    private int attempts;
    private String reason;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** Joined from agent_task; null when no task was submitted (skipped/deferred/failed). */
    private String taskStatus;
    private LocalDateTime taskCompletedAt;
    private Long taskDurationMs;
    private String taskErrorMessage;

    public long getId() {
        return id;
    }

    public void setId(long id) {
        this.id = id;
    }

    public String getScheduleId() {
        return scheduleId;
    }

    public void setScheduleId(String scheduleId) {
        this.scheduleId = scheduleId;
    }

    public LocalDateTime getDueAt() {
        return dueAt;
    }

    public void setDueAt(LocalDateTime dueAt) {
        this.dueAt = dueAt;
    }

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    public ScheduleFireOutcome getOutcome() {
        return outcome;
    }

    public void setOutcome(ScheduleFireOutcome outcome) {
        this.outcome = outcome;
    }

    public int getAttempts() {
        return attempts;
    }

    public void setAttempts(int attempts) {
        this.attempts = attempts;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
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

    public String getTaskStatus() {
        return taskStatus;
    }

    public void setTaskStatus(String taskStatus) {
        this.taskStatus = taskStatus;
    }

    public LocalDateTime getTaskCompletedAt() {
        return taskCompletedAt;
    }

    public void setTaskCompletedAt(LocalDateTime taskCompletedAt) {
        this.taskCompletedAt = taskCompletedAt;
    }

    public Long getTaskDurationMs() {
        return taskDurationMs;
    }

    public void setTaskDurationMs(Long taskDurationMs) {
        this.taskDurationMs = taskDurationMs;
    }

    public String getTaskErrorMessage() {
        return taskErrorMessage;
    }

    public void setTaskErrorMessage(String taskErrorMessage) {
        this.taskErrorMessage = taskErrorMessage;
    }
}
