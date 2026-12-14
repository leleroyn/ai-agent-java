package com.jtzj.agent.core.model;

import java.util.Locale;

/**
 * Schedule lifecycle. Wire form is lowercase, e.g. {@code active}.
 *
 * <pre>
 * active ──认领──► firing ──到点提交成功──► fired       (once, 终态)
 *                            ├──到点提交成功──► active  (cron, 计算下次)
 *                            ├──已过期────────► skipped (终态)
 *                            ├──无下次────────► ended   (终态)
 *                            └──崩溃残留──────► active  (reaper 回退)
 *
 * active ──DELETE──► cancelled (终态)
 * </pre>
 */
public enum ScheduleStatus {
    ACTIVE,
    FIRING,
    FIRED,
    SKIPPED,
    ENDED,
    CANCELLED;

    public boolean isTerminal() {
        return this == FIRED || this == SKIPPED || this == ENDED || this == CANCELLED;
    }

    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static ScheduleStatus fromWire(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("status must not be blank");
        }
        return ScheduleStatus.valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}
