package com.chetan.discovery;

import java.time.Duration;

/** Validated Maven/JVM settings for startup and eventual-consistency waits. */
final class SmokeTestSettings {
    private SmokeTestSettings() { }

    static Duration startupTimeout() {
        return seconds("smoke.startup.timeout.seconds", System.getProperty("smoke.startup.timeout.seconds", "600"));
    }

    static Duration checkTimeout() {
        return seconds("smoke.check.timeout.seconds", System.getProperty("smoke.check.timeout.seconds", "180"));
    }

    /** Rejects typos, non-positive waits and durations that cannot safely be converted to nanoseconds. */
    static Duration seconds(String property, String value) {
        try {
            long seconds = Long.parseLong(value);
            if (seconds <= 0) throw new IllegalArgumentException("must be positive");
            Duration duration = Duration.ofSeconds(seconds);
            duration.toNanos();
            return duration;
        } catch (IllegalArgumentException | ArithmeticException failure) {
            throw new IllegalArgumentException(property + " must be a positive whole number of seconds"
                    + " representable in nanoseconds; received: " + value, failure);
        }
    }
}
