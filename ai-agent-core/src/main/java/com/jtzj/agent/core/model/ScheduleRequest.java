package com.jtzj.agent.core.model;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * Schedule creation payload.
 *
 * <p>Carries a full {@link AgentTaskRequest} snapshot plus the trigger rule. The task is
 * submitted verbatim when the schedule fires — with the taskId overridden by a deterministic
 * derived id and {@code options.sync} forced off (see ScheduleService). HTTP-side types are
 * Jackson 3 / plain strings, matching {@link AgentTaskRequest}.
 *
 * @param scheduleId  caller-supplied idempotency key. Must match the taskId allowlist since a
 *                    derived taskId is built from it. Generated when absent.
 * @param triggerType {@code once} or {@code cron}, case-insensitive
 * @param fireAt      ONCE only: wall-clock moment in ISO local date-time, e.g.
 *                    {@code 2026-12-15T09:30:00}; parsed in the schedule's timezone
 * @param cron        CRON only: Spring 6-field expression "sec min hour day month weekday"
 * @param timezone    IANA zone id for fireAt / cron / derived taskId; default Asia/Shanghai
 * @param instruction  the instruction to run, required (same semantics as AgentTaskRequest)
 * @param outputSchema optional JSON Schema, same as AgentTaskRequest
 * @param skills       optional skill names, same as AgentTaskRequest
 * @param model        optional model profile, same as AgentTaskRequest
 * @param metadata     optional opaque business context, echoed on the scheduled task
 * @param callbackUrl  optional terminal-state callback, same as AgentTaskRequest
 * @param description  optional human-readable label for operator-facing lists. Pure metadata:
 *                    it never reaches the submitted task and does not affect the trigger rule
 */
public record ScheduleRequest(
        String scheduleId,
        @NotBlank(message = "triggerType must not be blank") String triggerType,
        String fireAt,
        String cron,
        String timezone,
        @NotBlank(message = "instruction must not be blank") String instruction,
        JsonNode outputSchema,
        List<String> skills,
        String model,
        JsonNode metadata,
        String callbackUrl,
        @Size(max = 256, message = "description must be at most 256 characters") String description) {

    /** Rebuild the exact task payload this schedule will submit. */
    public AgentTaskRequest toTaskRequest() {
        return new AgentTaskRequest(null, instruction, outputSchema, skills, model, null, metadata, callbackUrl);
    }
}
