package com.jtzj.agent.api;

import com.jtzj.agent.core.model.ScheduleRecord;
import com.jtzj.agent.core.model.ScheduleRequest;
import com.jtzj.agent.service.ScheduleService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Optional;

/**
 * Schedule management API.
 *
 * <pre>
 * POST   /api/v1/agent/schedule           create a schedule
 * GET    /api/v1/agent/schedule           list recent schedules (?limit=50)
 * GET    /api/v1/agent/schedule/history   cross-schedule trigger history (?limit=50)
 * GET    /api/v1/agent/schedule/{id}      poll one schedule
 * GET    /api/v1/agent/schedule/{id}/history  trigger history of one schedule (?limit=50)
 * PUT    /api/v1/agent/schedule/{id}      edit an active schedule (description / trigger rule / payload)
 * DELETE /api/v1/agent/schedule/{id}      cancel an active schedule
 * </pre>
 *
 * <p>Same envelope and HTTP-200-for-business-outcome convention as {@link AgentController}.
 * The resulting task is submitted through the normal queue and can be polled at
 * {@code GET /task/{lastTaskId}} once the schedule has fired.
 */
@RestController
@RequestMapping("/api/v1/agent/schedule")
public class ScheduleController {

    private final ScheduleService service;

    public ScheduleController(ScheduleService service) {
        this.service = service;
    }

    /** {@code code=0} with the schedule; a repeat id returns the existing row. */
    @PostMapping
    public ApiResponse<ScheduleView> create(@Valid @RequestBody ScheduleRequest request) {
        ScheduleService.Creation creation = service.create(request);
        return ApiResponse.ok(ScheduleView.of(creation.record()));
    }

    @GetMapping("/{scheduleId}")
    public ApiResponse<ScheduleView> get(@PathVariable String scheduleId) {
        return service.find(scheduleId)
                .map(record -> ApiResponse.ok(ScheduleView.of(record)))
                .orElseGet(() -> ApiResponse.error(ApiCodes.SCHEDULE_NOT_FOUND,
                        "schedule not found: " + scheduleId));
    }

    @GetMapping
    public ApiResponse<List<ScheduleView>> list(
            @RequestParam(defaultValue = "50") int limit) {
        int bounded = Math.max(1, Math.min(limit, 200));
        List<ScheduleView> views = service.findAll(bounded).stream()
                .map(ScheduleView::of)
                .toList();
        return ApiResponse.ok(views);
    }

    /** Cross-schedule trigger history. The literal path wins over {@code /{scheduleId}}. */
    @GetMapping("/history")
    public ApiResponse<List<ScheduleFireView>> historyAll(
            @RequestParam(defaultValue = "50") int limit) {
        int bounded = Math.max(1, Math.min(limit, 200));
        return ApiResponse.ok(service.historyAll(bounded).stream()
                .map(ScheduleFireView::of)
                .toList());
    }

    /** Trigger history of one schedule, newest planned instant first. */
    @GetMapping("/{scheduleId}/history")
    public ApiResponse<List<ScheduleFireView>> history(
            @PathVariable String scheduleId,
            @RequestParam(defaultValue = "50") int limit) {
        if (service.find(scheduleId).isEmpty()) {
            return ApiResponse.error(ApiCodes.SCHEDULE_NOT_FOUND, "schedule not found: " + scheduleId);
        }
        int bounded = Math.max(1, Math.min(limit, 200));
        return ApiResponse.ok(service.history(scheduleId, bounded).stream()
                .map(ScheduleFireView::of)
                .toList());
    }

    /**
     * Edit a schedule. Same body shape as creation; {@code scheduleId} comes from the path and is
     * not editable. Validation is identical to creation, so the next fire uses the new snapshot,
     * and the row comes back as {@code active} — editing a fired / skipped / ended / cancelled
     * schedule re-arms it on the new rule. The one state that refuses an edit is {@code firing}:
     * that round is already committed to the snapshot the scanner read before the claim.
     */
    @PutMapping("/{scheduleId}")
    public ApiResponse<ScheduleView> update(@PathVariable String scheduleId,
                                            @Valid @RequestBody ScheduleRequest request) {
        Optional<ScheduleRecord> existing = service.find(scheduleId);
        if (existing.isEmpty()) {
            return ApiResponse.error(ApiCodes.SCHEDULE_NOT_FOUND, "schedule not found: " + scheduleId);
        }
        ScheduleService.Mutation mutation = service.update(scheduleId, request);
        if (!mutation.changed()) {
            return ApiResponse.error(ApiCodes.SCHEDULE_NOT_EDITABLE,
                    "a firing schedule is being submitted and cannot be edited, current status="
                            + existing.get().getStatus().wire());
        }
        return ApiResponse.ok(ScheduleView.of(mutation.current()));
    }

    @DeleteMapping("/{scheduleId}")
    public ApiResponse<ScheduleView> cancel(@PathVariable String scheduleId) {
        Optional<ScheduleRecord> existing = service.find(scheduleId);
        if (existing.isEmpty()) {
            return ApiResponse.error(ApiCodes.SCHEDULE_NOT_FOUND, "schedule not found: " + scheduleId);
        }
        if (!service.cancel(scheduleId)) {
            return ApiResponse.error(ApiCodes.SCHEDULE_NOT_CANCELABLE,
                    "schedule is already terminal, nothing to cancel (status="
                            + existing.get().getStatus().wire() + ")");
        }
        return service.find(scheduleId)
                .map(record -> ApiResponse.ok(ScheduleView.of(record)))
                .orElseGet(() -> ApiResponse.ok());
    }
}
