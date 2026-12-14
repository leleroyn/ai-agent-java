package com.jtzj.agent.service;

import com.jtzj.agent.core.config.AgentProperties;
import com.jtzj.agent.core.error.AgentException;
import com.jtzj.agent.core.error.ErrorCodes;
import com.jtzj.agent.core.model.AgentTaskRequest;
import com.jtzj.agent.core.model.ScheduleFireRecord;
import com.jtzj.agent.core.model.ScheduleRecord;
import com.jtzj.agent.core.model.ScheduleRequest;
import com.jtzj.agent.core.model.ScheduleStatus;
import com.jtzj.agent.core.model.TriggerType;
import com.jtzj.agent.runtime.TaskWorkspaceFactory;
import com.jtzj.agent.store.ScheduleFireStore;
import com.jtzj.agent.store.ScheduleStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Creation / lookup / cancellation of schedules.
 *
 * <p>The task payload is validated once here (so a bad snapshot is rejected at creation, not at
 * fire time) and stored verbatim as text via the HTTP-side Jackson 3 mapper. The scanner reads it
 * back with the same mapper and hands it to {@link AgentTaskService#submit}.
 */
@Service
public class ScheduleService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleService.class);

    private final ScheduleStore store;
    private final ScheduleFireStore fireStore;
    private final AgentTaskService taskService;
    private final AgentProperties props;
    /** Jackson 3 (HTTP-side) mapper — the same library that produced AgentTaskRequest. */
    private final ObjectMapper httpMapper;

    public ScheduleService(ScheduleStore store, ScheduleFireStore fireStore, AgentTaskService taskService,
                           AgentProperties props, ObjectMapper httpMapper) {
        this.store = store;
        this.fireStore = fireStore;
        this.taskService = taskService;
        this.props = props;
        this.httpMapper = httpMapper;
    }

    public record Creation(ScheduleRecord record, boolean created) {
    }

    /**
     * Result of an edit. {@code changed=false} means the row was not {@code active} when the update
     * ran, so nothing was written; {@code current} is the re-read row, null when nothing changed.
     */
    public record Mutation(boolean changed, ScheduleRecord current) {
    }

    /** Validate and persist a schedule. A repeat id returns the existing row (idempotent). */
    public Creation create(ScheduleRequest request) {
        if (request == null) {
            throw invalid("request body is required");
        }
        String scheduleId = resolveScheduleId(request.scheduleId());
        ScheduleRecord candidate = prepare(request);
        candidate.setScheduleId(scheduleId);
        candidate.setStatus(ScheduleStatus.ACTIVE);
        candidate.setCreatedAt(LocalDateTime.now());

        boolean created = store.insertIfAbsent(candidate);
        if (!created) {
            ScheduleRecord existing = store.find(scheduleId)
                    .orElseThrow(() -> new AgentException(ErrorCodes.AGENT_EXECUTION_FAILED,
                            "schedule row vanished between insert and read: " + scheduleId, true));
            log.info("schedule {} replay, status={}", scheduleId, existing.getStatus().wire());
            return new Creation(existing, false);
        }

        log.info("schedule {} created type={} nextFireAt={} zone={}",
                scheduleId, candidate.getTriggerType().wire(), candidate.getNextFireAt(), candidate.getTimezone());
        return new Creation(candidate, true);
    }

    /**
     * Replace the mutable definition of one schedule: description, trigger rule, timezone and the
     * task payload snapshot. Validated exactly like {@link #create} so an edit cannot store a
     * snapshot that the scanner would later refuse to submit.
     *
     * <p>The id is not editable — it is the idempotency key the deterministic taskId is derived
     * from. Every state except {@code firing} is editable and comes back as {@code active}
     * (see {@link ScheduleStore#updateEditable}) — editing a fired / cancelled row re-arms it.
     * A {@code once} rule whose {@code fireAt} has already passed is claimed at once and then
     * marked {@code skipped} by the miss-grace sweep, which is the honest outcome: the caller
     * asked to fire in the past.
     */
    public Mutation update(String scheduleId, ScheduleRequest request) {
        if (request == null) {
            throw invalid("request body is required");
        }
        String id = scheduleId == null ? "" : scheduleId.trim();
        if (id.isEmpty()) {
            throw invalid("scheduleId is required");
        }
        if (!TaskWorkspaceFactory.isValidTaskId(id) || id.length() > 34) {
            throw invalid("scheduleId must match [A-Za-z0-9][A-Za-z0-9._+-]{0,31}"
                    + " (kept short so the derived taskId fits the 64-char taskId limit)");
        }
        ScheduleRecord candidate = prepare(request);
        candidate.setScheduleId(id);
        boolean changed = store.updateEditable(candidate, LocalDateTime.now());
        log.info("schedule {} edit (changed={}) type={} nextFireAt={}",
                id, changed, candidate.getTriggerType().wire(), candidate.getNextFireAt());
        if (!changed) {
            return new Mutation(false, null);
        }
        ScheduleRecord current = store.find(id)
                .orElseThrow(() -> new AgentException(ErrorCodes.AGENT_EXECUTION_FAILED,
                        "schedule row vanished after update: " + id, true));
        return new Mutation(true, current);
    }

    /**
     * Validate one request and build the mutable columns it maps to. No id, status, description of
     * its own lifecycle or timestamps — the caller owns those.
     */
    private ScheduleRecord prepare(ScheduleRequest request) {
        TriggerType type = parseTriggerType(request.triggerType());
        ZoneId zone = resolveZone(request.timezone());

        LocalDateTime fireAt = null;
        String cronExpr = null;
        LocalDateTime nextFireAt;

        if (type == TriggerType.ONCE) {
            fireAt = parseFireAt(request.fireAt());
            nextFireAt = fireAt;
        } else {
            cronExpr = parseCron(request.cron());
            nextFireAt = nextOccurrence(cronExpr, zone, LocalDateTime.now(zone));
        }

        AgentTaskRequest task = request.toTaskRequest();
        taskService.validateRequest(task);

        ScheduleRecord candidate = new ScheduleRecord();
        candidate.setDescription(trimToNull(request.description()));
        candidate.setTriggerType(type);
        candidate.setFireAt(fireAt);
        candidate.setCronExpr(cronExpr);
        candidate.setTimezone(zone.getId());
        candidate.setNextFireAt(nextFireAt);
        candidate.setRequestJson(serialise(task));
        return candidate;
    }

    public Optional<ScheduleRecord> find(String scheduleId) {
        return store.find(scheduleId);
    }

    public List<ScheduleRecord> findAll(int limit) {
        return store.findAll(limit);
    }

    public boolean cancel(String scheduleId) {
        boolean moved = store.cancel(scheduleId, LocalDateTime.now());
        log.info("schedule {} cancel requested (moved={})", scheduleId, moved);
        return moved;
    }

    public long activeCount() {
        return store.countByStatus(ScheduleStatus.ACTIVE);
    }

    /** Trigger history for one schedule, newest planned instant first. */
    public List<ScheduleFireRecord> history(String scheduleId, int limit) {
        return fireStore.findBySchedule(scheduleId, Math.max(1, limit));
    }

    /** Cross-schedule trigger history, newest settled instant first. */
    public List<ScheduleFireRecord> historyAll(int limit) {
        return fireStore.findAll(Math.max(1, limit));
    }

    /** Deserialise a stored snapshot; corrupt text is surfaced to the scanner, not swallowed. */
    public AgentTaskRequest deserialize(String requestJson) {
        try {
            return httpMapper.readValue(requestJson, AgentTaskRequest.class);
        } catch (Exception e) {
            throw new AgentException(ErrorCodes.INVALID_REQUEST,
                    "stored requestJson could not be parsed: " + e.getMessage(), false, e);
        }
    }

    /** Determine the next wall-clock occurrence via Spring's cron parser (no Quartz dependency). */
    public LocalDateTime nextOccurrence(String cronExpr, ZoneId zone, LocalDateTime after) {
        try {
            org.springframework.scheduling.support.CronExpression cron =
                    org.springframework.scheduling.support.CronExpression.parse(cronExpr);
            return cron.next(after);
        } catch (Exception e) {
            throw invalid("invalid cron expression: " + e.getMessage());
        }
    }

    private String serialise(AgentTaskRequest task) {
        try {
            return httpMapper.writeValueAsString(task);
        } catch (Exception e) {
            throw new AgentException(ErrorCodes.INVALID_REQUEST,
                    "task payload could not be serialised: " + e.getMessage(), false, e);
        }
    }

    private TriggerType parseTriggerType(String value) {
        try {
            return TriggerType.fromWire(value);
        } catch (Exception e) {
            throw invalid("triggerType must be 'once' or 'cron'");
        }
    }

    private ZoneId resolveZone(String value) {
        String id = value == null || value.isBlank() ? props.getSchedule().getDefaultTimezone() : value.trim();
        if (id == null || id.isBlank()) {
            throw invalid("timezone must not be blank");
        }
        try {
            return ZoneId.of(id);
        } catch (DateTimeException e) {
            throw invalid("unknown timezone '" + id + "'");
        }
    }

    private LocalDateTime parseFireAt(String value) {
        if (value == null || value.isBlank()) {
            throw invalid("fireAt is required for triggerType=once");
        }
        try {
            return LocalDateTime.parse(value.trim(), DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } catch (DateTimeParseException e) {
            throw invalid("fireAt must be an ISO local date-time like 2026-12-15T09:30:00");
        }
    }

    private String parseCron(String value) {
        if (value == null || value.isBlank()) {
            throw invalid("cron is required for triggerType=cron");
        }
        String expr = value.trim();
        try {
            org.springframework.scheduling.support.CronExpression.parse(expr);
            return expr;
        } catch (Exception e) {
            throw invalid("invalid cron expression: " + e.getMessage());
        }
    }

    private String resolveScheduleId(String provided) {
        if (provided != null && !provided.isBlank()) {
            String id = provided.trim();
            if (!TaskWorkspaceFactory.isValidTaskId(id) || id.length() > 34) {
                throw invalid("scheduleId must match [A-Za-z0-9][A-Za-z0-9._+-]{0,31}"
                        + " (kept short so the derived taskId fits the 64-char taskId limit)");
            }
            return id;
        }
        return UUID.randomUUID().toString().replace("-", "");
    }

    /** Blank description text is stored as NULL, not as an empty string. */
    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static AgentException invalid(String message) {
        return new AgentException(ErrorCodes.INVALID_REQUEST, message, false);
    }
}
