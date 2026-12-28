package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The settings of the rotating key store, checked as a whole and in the form in which the classes of
 * this package take them. A message names the property that is wrong and never a credential.
 *
 * @param rules        Data rule of every purpose
 * @param allowMissing Versions per purpose that the operator has declared missing
 * @param timings      Times by which the servers agree on the version to write with
 */
record KeySettings(Map<String, DataRule> rules, Map<String, Set<String>> allowMissing, KeyTimings timings) {

    static final String ROOT = "simplix.encryption.rotating";
    private static final String PREFIX = ROOT + ".";
    static final String ALLOW_MISSING = PREFIX + "allow-missing";

    private static final Pattern PURPOSE = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    private static final Duration SHORTEST_INTERVAL = Duration.ofMillis(100);
    private static final String WITHOUT_A_UNIT = ". A number without a unit is read as milliseconds";

    /** @throws IllegalArgumentException when a setting is missing or wrong, also one the caller does not need */
    static KeySettings of(Rotating settings) {
        requireStore(settings);
        if (settings.getBatchSize() < 1) {
            throw new IllegalArgumentException(PREFIX + "batch-size is " + settings.getBatchSize()
                    + ", which is below 1");
        }
        requireTimes(settings);
        Map<String, DataRule> rules = rules(settings);
        return new KeySettings(rules, allowMissing(settings, rules.keySet()), timings(settings));
    }

    private static void requireStore(Rotating settings) {
        if (settings.getStore() == null) {
            throw new IllegalArgumentException(PREFIX + "store is not set. It is file or s3");
        }
        List<String> missing = new ArrayList<>();
        if (settings.getStore() == Rotating.Store.FILE) {
            require("file.directory", settings.getFile().getDirectory(), missing);
        } else {
            requireS3(settings.getS3(), missing);
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Not set, and required with " + PREFIX + "store="
                    + settings.getStore().name().toLowerCase(Locale.ROOT) + ": " + String.join(", ", missing));
        }
    }

    private static void requireS3(Rotating.S3 s3, List<String> missing) {
        require("s3.bucket", s3.getBucket(), missing);
        require("s3.region", s3.getRegion(), missing);
        if (s3.getCredentials() == Rotating.Credentials.CHAIN) {
            if (StringUtils.hasText(s3.getAccessKey()) || StringUtils.hasText(s3.getSecretKey())) {
                throw new IllegalArgumentException(PREFIX + "s3.access-key and " + PREFIX
                        + "s3.secret-key are not used with " + PREFIX + "s3.credentials=chain. Set neither");
            }
        } else {
            require("s3.access-key", s3.getAccessKey(), missing);
            require("s3.secret-key", s3.getSecretKey(), missing);
        }
    }

    private static void require(String property, String value, List<String> missing) {
        if (!StringUtils.hasText(value)) {
            missing.add(PREFIX + property);
        }
    }

    /**
     * Refuses what a unit left out or a typing error makes of a time. {@link KeyTimings} checks how the
     * times of the switch fit together, but not that of a job: with a deletion delay of 24ms it would
     * delete a key that another server still writes with.
     */
    private static void requireTimes(Rotating settings) {
        requireInterval("poll-interval", settings.getPollInterval());
        requireInterval("retry-interval", settings.getRetryInterval());
        requireAboveZero("poll-timeout", settings.getPollTimeout());
        requireAboveZero("reference-time", settings.getReferenceTime());
        requireAboveZero("switch-delay", settings.getSwitchDelay());
        requireNotNegative("clock-margin", settings.getClockMargin());
        requireNotNegative("unavailable-notice-after", settings.getUnavailableNoticeAfter());
        requireSwitchDelay("rotation-age", settings.getRotationAge(), settings.getSwitchDelay());
        requireSwitchDelay("deletion-delay", settings.getDeletionDelay(), settings.getSwitchDelay());
        requireSwitchDelay("recovery", settings.getRecovery(), settings.getSwitchDelay());
    }

    /** An interval of 30ms, meant as 30 seconds, would ask the store without a pause. */
    private static void requireInterval(String property, Duration value) {
        if (value.compareTo(SHORTEST_INTERVAL) < 0) {
            throw refused(property, value, "cannot be below " + KeyTimings.text(SHORTEST_INTERVAL));
        }
    }

    private static void requireAboveZero(String property, Duration value) {
        if (value.isZero() || value.isNegative()) {
            throw refused(property, value, "has to be above zero");
        }
    }

    private static void requireNotNegative(String property, Duration value) {
        if (value.isNegative()) {
            throw refused(property, value, "cannot be negative");
        }
    }

    private static void requireSwitchDelay(String property, Duration value, Duration switchDelay) {
        if (value.compareTo(switchDelay) < 0) {
            throw refused(property, value, "cannot be below the switch-delay of " + KeyTimings.text(switchDelay));
        }
    }

    private static IllegalArgumentException refused(String property, Duration value, String reason) {
        return new IllegalArgumentException(PREFIX + property + " is " + KeyTimings.text(value) + " and " + reason
                + WITHOUT_A_UNIT);
    }

    private static Map<String, DataRule> rules(Rotating settings) {
        settings.getPurposes().forEach((purpose, rule) -> {
            if (!PURPOSE.matcher(purpose).matches()) {
                throw new IllegalArgumentException(PREFIX + "purposes has the purpose '" + purpose
                        + "'. A name is made of lower-case letters and digits, with single hyphens between them. "
                        + "An environment variable cannot name a purpose with a hyphen: it belongs in the "
                        + "configuration file");
            }
            if (rule == null) {
                throw new IllegalArgumentException(PREFIX + "purposes." + purpose
                        + " has no rule. It is convert or keep");
            }
        });
        return new LinkedHashMap<>(settings.getPurposes());
    }

    private static Map<String, Set<String>> allowMissing(Rotating settings, Set<String> purposes) {
        Map<String, Set<String>> versions = new HashMap<>();
        for (String entry : settings.getAllowMissing()) {
            int colon = entry.indexOf(':');
            if (colon < 0 || !VersionRecord.VERSION.matcher(entry.substring(colon + 1)).matches()) {
                throw new IllegalArgumentException(ALLOW_MISSING + " has the entry '" + entry
                        + "', which is not of the form <purpose>:v<number>");
            }
            String purpose = entry.substring(0, colon);
            if (!purposes.contains(purpose)) {
                throw new IllegalArgumentException(ALLOW_MISSING + " has the entry '" + entry
                        + "', whose purpose is not one of " + PREFIX + "purposes");
            }
            versions.computeIfAbsent(purpose, name -> new HashSet<>()).add(entry.substring(colon + 1));
        }
        return versions;
    }

    private static KeyTimings timings(Rotating settings) {
        try {
            return new KeyTimings(settings.getPollInterval(), settings.getRetryInterval(), settings.getPollTimeout(),
                    settings.getReferenceTime(), settings.getSwitchDelay(), settings.getClockMargin(),
                    settings.getUnavailableNoticeAfter());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The times of " + PREFIX + "* do not fit together. "
                    + e.getMessage() + WITHOUT_A_UNIT, e);
        }
    }
}
