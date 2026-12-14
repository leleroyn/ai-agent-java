package com.jtzj.agent.core.model;

import java.util.Locale;

/**
 * How a schedule fires.
 *
 * <ul>
 *   <li>{@code ONCE} — a single wall-clock moment ({@code fire_at}); terminal after one fire.</li>
 *   <li>{@code CRON} — a Spring 6-field cron expression evaluated in the schedule's timezone;
 *       re-armed to the next occurrence after every fire.</li>
 * </ul>
 */
public enum TriggerType {
    ONCE,
    CRON;

    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static TriggerType fromWire(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("trigger type must not be blank");
        }
        return TriggerType.valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}
