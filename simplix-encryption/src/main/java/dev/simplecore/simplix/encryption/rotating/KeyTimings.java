package dev.simplecore.simplix.encryption.rotating;

import java.time.Duration;

/**
 * Times by which the servers sharing a {@link KeyStore} agree on the version to write with. A server
 * without a good poll within the reference time stops writing, and a switch comes later than that
 * after its publication, so no server writes with the old version once another has switched.
 *
 * @param poll              From the start of a poll to the start of the next
 * @param retry             The same while a purpose is in error
 * @param pollTimeout       Longest a request of a poll may take
 * @param reference         How long after the start of its last good poll a purpose is usable
 * @param switchDelay       From the publication of a version to its first use for writing
 * @param clockMargin       How far the clocks of two servers may be apart
 * @param unavailableNotice How long a purpose is in error before it is reported
 */
public record KeyTimings(Duration poll, Duration retry, Duration pollTimeout, Duration reference,
                         Duration switchDelay, Duration clockMargin, Duration unavailableNotice) {

    /** @throws IllegalArgumentException when the switch delay or the reference time is too short */
    public KeyTimings {
        // Named as in the settings
        requireAtLeast("switch-delay", switchDelay, reference.plus(clockMargin),
                "reference-time and clock-margin");
        requireAtLeast("reference-time", reference, poll.plus(pollTimeout), "poll-interval and poll-timeout");
    }

    public static KeyTimings defaults() {
        return new KeyTimings(Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(3),
                Duration.ofSeconds(35), Duration.ofSeconds(60), Duration.ofSeconds(25), Duration.ofSeconds(60));
    }

    private static void requireAtLeast(String name, Duration value, Duration minimum, String parts) {
        if (value.compareTo(minimum) < 0) {
            throw new IllegalArgumentException("The " + name + " of " + text(value) + " is below the "
                    + text(minimum) + " that " + parts + " make together");
        }
    }

    private static String text(Duration duration) {
        long millis = duration.toMillis();
        return millis % 1000 == 0 ? millis / 1000 + "s" : millis + "ms";
    }
}
