package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The settings of the rotating key store, checked as a whole and in the form in which the classes of
 * this package take them. A message names the property that is wrong and never a credential.
 *
 * @param rules        Data rule of every purpose
 * @param allowMissing Versions per purpose that the operator has declared missing
 * @param timings      Times by which the servers agree on the version to write with
 */
record KeySettings(Map<String, DataRule> rules, Map<String, Set<String>> allowMissing, KeyTimings timings) {

    private static final String PREFIX = "simplix.encryption.rotating.";
    static final String ALLOW_MISSING = PREFIX + "allow-missing";

    /** @throws IllegalArgumentException when a setting is missing or wrong, also one the caller does not need */
    static KeySettings of(Rotating settings) {
        requireStore(settings);
        if (settings.getBatchSize() < 1) {
            throw new IllegalArgumentException(PREFIX + "batch-size is " + settings.getBatchSize()
                    + ", which is below 1");
        }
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

    private static Map<String, DataRule> rules(Rotating settings) {
        settings.getPurposes().forEach((purpose, rule) -> {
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
                    + e.getMessage(), e);
        }
    }
}
