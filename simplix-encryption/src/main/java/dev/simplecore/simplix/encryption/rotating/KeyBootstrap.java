package dev.simplecore.simplix.encryption.rotating;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * What a server does to the keys before it accepts requests: it makes the first key of a new
 * environment, refuses to start when data names a key the store lacks, and makes a new key in the
 * place of a lost current one that the operator has declared missing.
 *
 * <p>Several servers may do this at the same time without a lock between them: the conditional writes
 * of the {@link KeyStore} let one through. A lost or replaced key store is never taken for a new
 * environment, since a new key would hide that the data made with the old one cannot be read.
 */
public final class KeyBootstrap {

    private static final String ALLOW_MISSING = "simplix.encryption.rotating.allow-missing";

    private final KeyStore store;
    private final Map<String, DataRule> rules;
    private final Supplier<List<KeyUsage>> usages;
    private final Map<String, Set<String>> allowMissing;
    private final KeyTimings timings;
    private final Clock clock;
    private final SecureRandom random;
    private final Consumer<KeyEvent> events;

    /**
     * @param store        Store of the keys
     * @param rules        Data rule of every purpose
     * @param usages       Gives the data made with the keys, asked at every count
     * @param allowMissing Versions per purpose that the operator has declared missing
     * @param timings      Gives the switch delay
     * @param clock        Decides on the switch
     * @param random       Makes the keys
     * @param events       Told of missing and replaced keys
     */
    public KeyBootstrap(KeyStore store, Map<String, DataRule> rules, Supplier<List<KeyUsage>> usages,
                        Map<String, Set<String>> allowMissing, KeyTimings timings, Clock clock, SecureRandom random,
                        Consumer<KeyEvent> events) {
        this.store = store;
        this.rules = Map.copyOf(rules);
        this.usages = usages;
        this.allowMissing = Map.copyOf(allowMissing);
        this.timings = timings;
        this.clock = clock;
        this.random = random;
        this.events = events;
    }

    /**
     * Makes the first key and the version record of a purpose that has no record, when the store and
     * the data show a new environment. A record that exists is left as it is, readable or not.
     *
     * @throws IllegalStateException    when the store has lost keys or the record, so that no key may be
     *                                  made, or the new key reads back differently
     * @throws IllegalArgumentException when the purpose has no data rule
     */
    public void ensureFirstKey(String purpose) {
        DataRule rule = rule(purpose);
        if (store.readRecord(purpose).isPresent()) {
            return;
        }
        // Counted before the store is listed, so rows another server has just written are not taken
        // for those of a lost store
        Map<String, Long> rows = rows(purpose);
        // Rows are written under a record only, which may have come since the first read
        if (store.readRecord(purpose).isPresent()) {
            return;
        }
        List<String> versions = store.listVersions(purpose);
        requireNewEnvironment(purpose, versions, rows);
        String first = VersionRecord.first().current();
        // A name taken meanwhile holds the first key another server has made
        if (versions.isEmpty()
                && NewKeys.create(store, random, purpose, first, rule) == NewKeys.Result.READS_BACK_DIFFERENTLY) {
            throw readsBackDifferently(purpose, first);
        }
        // A record another server has written meanwhile says the same
        store.createRecord(purpose, VersionRecord.first());
    }

    /** @return per purpose, the versions that rows name and the store has no key of, with their rows */
    public Map<String, Map<String, Long>> missingVersions() {
        Map<String, Map<String, Long>> used = new TreeMap<>();
        for (KeyUsage usage : usages()) {
            add(used.computeIfAbsent(usage.purpose(), purpose -> new TreeMap<>(VersionRecord.BY_NUMBER)), usage);
        }
        // Listed after the count: a version that rows name has its key by then
        used.forEach((purpose, rows) -> rows.keySet().removeAll(store.listVersions(purpose)));
        used.values().removeIf(Map::isEmpty);
        return used;
    }

    /**
     * Reports every version that rows name and the store lacks.
     *
     * @throws IllegalStateException when one of them is not declared missing
     */
    public void requireUsedVersions() {
        StringBuilder refused = new StringBuilder();
        missingVersions().forEach((purpose, versions) -> versions.forEach((version, rows) -> {
            boolean forced = allowed(purpose, version);
            events.accept(new KeyEvent(KeyEvent.Type.KEY_MISSING, purpose, version, null, null, forced));
            if (!forced) {
                refused.append("\n  purpose '").append(purpose).append("' version ").append(version)
                        .append(" (").append(rows).append(" rows, setting ").append(ALLOW_MISSING)
                        .append('=').append(purpose).append(':').append(version).append(')');
            }
        }));
        if (!refused.isEmpty()) {
            throw new IllegalStateException("Rows name key versions that the key store does not hold. Bring the "
                    + "bucket or directory of the key store back with these keys. To start without one, which "
                    + "leaves the data made with it unreadable, set what is named with it, several separated by "
                    + "commas:" + refused);
        }
    }

    /**
     * Makes and publishes a new key when the key of the current version is lost and declared missing.
     * Its version is above every one in the store, the record and the rows. The record keeps the lost
     * version as {@code previous} until the switch, since servers that still run may hold its key.
     *
     * @return the instant of the switch the start has to wait for, also when another server has made
     *         the key already; empty when there is nothing to wait for
     * @throws IllegalStateException    when the new key reads back differently
     * @throws IllegalArgumentException when the purpose has no data rule
     */
    public Optional<Instant> replaceMissingCurrent(String purpose) {
        DataRule rule = rule(purpose);
        String made = null;
        while (true) {
            Optional<KeyStore.StoredRecord> stored = store.readRecord(purpose);
            if (stored.isEmpty()) {
                return Optional.empty();
            }
            VersionRecord record = stored.get().parsed();
            // Only the maker of a key publishes it: the write went through and its answer was lost
            if (record.current().equals(made)) {
                return replaced(purpose, record);
            }
            if (store.readKey(purpose, record.current()).isPresent()) {
                return pendingReplacement(purpose, record);
            }
            if (!allowed(purpose, record.current())) {
                return Optional.empty();
            }
            String version = NewKeys.nextVersion(store, purpose, record, rows(purpose).keySet());
            NewKeys.Result result = NewKeys.create(store, random, purpose, version, rule);
            if (result == NewKeys.Result.READS_BACK_DIFFERENTLY) {
                throw readsBackDifferently(purpose, version);
            }
            if (result == NewKeys.Result.MADE) {
                VersionRecord replacement = new VersionRecord(record.current(), version,
                        clock.instant().plus(timings.switchDelay()));
                if (store.replaceRecord(purpose, replacement, stored.get().etag())) {
                    return replaced(purpose, replacement);
                }
                made = version;
            }
        }
    }

    private Optional<Instant> replaced(String purpose, VersionRecord record) {
        events.accept(new KeyEvent(KeyEvent.Type.KEY_REPLACED, purpose, record.current(), null, null, true));
        return Optional.of(record.switchAt());
    }

    /** The switch to a key that another server has made in the place of a lost one, while it is to come. */
    private Optional<Instant> pendingReplacement(String purpose, VersionRecord record) {
        String previous = record.previous();
        Instant switchAt = record.switchAt();
        boolean pending = previous != null && switchAt != null && clock.instant().isBefore(switchAt)
                && allowed(purpose, previous) && store.readKey(purpose, previous).isEmpty();
        return pending ? Optional.of(switchAt) : Optional.empty();
    }

    private void requireNewEnvironment(String purpose, List<String> versions, Map<String, Long> rows) {
        boolean firstOnly = versions.isEmpty() || versions.equals(List.of(VersionRecord.first().current()));
        if (rows.isEmpty() && firstOnly) {
            return;
        }
        String named = rows.isEmpty() ? "no row names a key of it" : "rows name keys of it: " + rows.entrySet()
                .stream()
                .map(row -> row.getKey() + " (" + row.getValue() + " rows)")
                .collect(Collectors.joining(", "));
        String found = "Purpose '" + purpose + "' has no version record, the key store holds "
                + (versions.isEmpty() ? "no key" : "the keys " + String.join(", ", versions)) + " of it, and "
                + named + ". ";
        if (versions.isEmpty()) {
            throw new IllegalStateException(found + "The key store is lost or has been replaced, and a new key "
                    + "could not read these rows. Bring the bucket or directory of the key store back.");
        }
        throw new IllegalStateException(found + "Restore the version record.");
    }

    private Map<String, Long> rows(String purpose) {
        Map<String, Long> rows = new TreeMap<>(VersionRecord.BY_NUMBER);
        usages().stream()
                .filter(usage -> usage.purpose().equals(purpose))
                .forEach(usage -> add(rows, usage));
        return rows;
    }

    private static void add(Map<String, Long> rows, KeyUsage usage) {
        usage.countByVersion().forEach((version, count) -> rows.merge(version, count, Long::sum));
    }

    private List<KeyUsage> usages() {
        List<KeyUsage> all = usages.get();
        for (KeyUsage usage : all) {
            if (!rules.containsKey(usage.purpose())) {
                throw new IllegalStateException("The key usage '" + usage.name() + "' is of purpose '"
                        + usage.purpose() + "', which has no data rule");
            }
        }
        return all;
    }

    private boolean allowed(String purpose, String version) {
        return allowMissing.getOrDefault(purpose, Set.of()).contains(version);
    }

    private DataRule rule(String purpose) {
        DataRule rule = rules.get(purpose);
        if (rule == null) {
            throw new IllegalArgumentException("No data rule for key purpose '" + purpose + "'");
        }
        return rule;
    }

    private static IllegalStateException readsBackDifferently(String purpose, String version) {
        return new IllegalStateException("The new key " + version + " of purpose '" + purpose + "' does not "
                + "read back as it was written, so no version record names it. Check the key store.");
    }
}
