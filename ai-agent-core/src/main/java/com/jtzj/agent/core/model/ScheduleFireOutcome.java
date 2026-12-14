package com.jtzj.agent.core.model;

import java.util.Locale;

/**
 * Final outcome of one scheduled (planned) trigger, as recorded in {@code agent_schedule_fire}.
 *
 * <p>One row per planned instant — a deferred row that eventually fires keeps a single row whose
 * {@code outcome} is replaced by the latest verdict and whose {@code attempts} counter grows.
 *
 * <ul>
 *   <li>{@code fired}   — submission into the normal queue succeeded (a taskId exists)</li>
 *   <li>{@code skipped} — missed while down, or a poison payload refused at submit time</li>
 *   <li>{@code ended}   — cron exhausted its future occurrences</li>
 *   <li>{@code deferred}— queue full; the same instant will be retried on the next tick</li>
 *   <li>{@code failed}  — unexpected dispatch error</li>
 * </ul>
 */
public enum ScheduleFireOutcome {
    FIRED,
    SKIPPED,
    ENDED,
    DEFERRED,
    FAILED;

    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static ScheduleFireOutcome fromWire(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("outcome must not be blank");
        }
        return ScheduleFireOutcome.valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}
