package com.chetan.discovery;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** Verifies invalid timeout settings fail before applications are launched. */
class SmokeTestSettingsTest {
    /** Valid short and long waits retain their configured duration. */
    @ParameterizedTest
    @ValueSource(strings = {"1", "180", "600", "900"})
    void acceptsPositiveWholeSeconds(String value) {
        assertEquals(Duration.ofSeconds(Long.parseLong(value)), SmokeTestSettings.seconds("smoke.test", value));
    }

    /** Zero, negative, malformed and overflowing durations produce an actionable property-specific error. */
    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "", "abc", "1.5", "9223372036854775807", "9223372036854775808"})
    void rejectsInvalidTimeouts(String value) {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> SmokeTestSettings.seconds("smoke.test", value));
        assertTrue(failure.getMessage().contains("smoke.test"));
        assertTrue(failure.getMessage().contains("received: " + value));
    }

    /** Missing values are rejected instead of becoming an unbounded wait. */
    @Test
    void rejectsNull() {
        assertThrows(IllegalArgumentException.class, () -> SmokeTestSettings.seconds("smoke.test", null));
    }
}
