package dev.simplecore.simplix.encryption.rotating;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeyTimingsTest {

    @Test
    void acceptsTheDefaults() {
        assertThat(KeyTimings.defaults()).isEqualTo(timings(35, 60));
    }

    @Test
    void refusesASwitchDelayBelowReferenceTimeAndClockMargin() {
        assertThatThrownBy(() -> timings(35, 59))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("60s");
    }

    @Test
    void refusesAReferenceTimeBelowPollIntervalAndTimeout() {
        assertThatThrownBy(() -> timings(32, 60))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("33s");
    }

    @Test
    void acceptsBothLowerBounds() {
        assertThat(timings(33, 58).switchDelay()).isEqualTo(Duration.ofSeconds(58));
    }

    private static KeyTimings timings(long reference, long switchDelay) {
        return new KeyTimings(Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(3),
                Duration.ofSeconds(reference), Duration.ofSeconds(switchDelay), Duration.ofSeconds(25),
                Duration.ofSeconds(60));
    }
}
