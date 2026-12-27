package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import lombok.extern.slf4j.Slf4j;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * What a server does to the keys before it accepts requests: it makes the first key of a new
 * environment, refuses to start when data names a key the store lacks, and makes a new key in the
 * place of a lost current one that the operator has declared missing, also when the store is lost with
 * all keys and records.
 *
 * <p>Several servers may do this at the same time without a lock between them: the conditional writes
 * of the {@link KeyStore} let one through. A lost or replaced key store is never taken for a new
 * environment, since a new key would hide that the data made with the old one cannot be read.
 */
@Slf4j
public final class KeyBootstrap {

    /** Stands for every version text of a row that is no version: it may be anything, personal data too. */
    static final String INVALID = "invalid";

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
     * @param usages Gives the data made with the keys, asked at every count
     * @param events Told of missing and replaced keys. What it throws ends the start; for the events a refusal
     *               sends, it is only logged, without its message
     * @throws IllegalArgumentException when a setting is missing or wrong
     */
    public static KeyBootstrap create(Rotating settings, KeyStore store, Supplier<List<KeyUsage>> usages,
                                      Consumer<KeyEvent> events) {
        KeySettings checked = KeySettings.of(settings);
        return new KeyBootstrap(store, checked.rules(), usages, checked.allowMissing(), checked.timings(),
                Clock.systemUTC(), new SecureRandom(), events);
    }

    /**
     * Everything a server has to do before it accepts requests: first keys are made, the keys that data
     * names are looked for, a lost current key that is declared missing is replaced, and the switch to
     * its replacement is waited for. Afterwards every purpose has a key to write with.
     *
     * <p>A start that is refused for lack of a key first sends a {@link KeyEvent.Type#KEY_MISSING} for every
     * version it has found missing: those that rows name and, when none of them stops the start, the keys to
     * write with. A previous version that is declared missing and that no row names sends no event, although the
     * text of the refusal can name it. Each event is sent on its own: neither a listener nor a count that fails
     * takes the place of the refusal, which says what to do.
     *
     * <p>One exception: when the lost keys that rows name are all declared missing, the start goes on after their
     * events. A listener that fails for one of these, or for the event of a key made in the place of a lost one,
     * ends the start, also one that would be refused afterwards.
     *
     * @param ring Ring of the server, by the same clock
     * @throws IllegalStateException when keys are lost, a purpose is left without a key to write with, or
     *                               the thread is interrupted while it waits
     */
    public void start(KeyRing ring) {
        warnOfPurposesWithoutUsage();
        makeFirstKeys();
        requireUsedVersions();
        allowMissing.keySet().stream()
                .map(this::replaceMissingCurrent)
                .flatMap(Optional::stream)
                .max(Comparator.naturalOrder())
                .ifPresent(this::awaitSwitch);
        ring.poll();
        requireAvailable(ring);
    }

    private void warnOfPurposesWithoutUsage() {
        Set<String> uncounted = new TreeSet<>(rules.keySet());
        usages().forEach(usage -> uncounted.remove(usage.purpose()));
        uncounted.forEach(purpose -> log.warn("⚠ No KeyUsage is registered for key purpose '{}': a lost or wrong key "
                + "store cannot be told from a new environment, and no key of the purpose is ever deleted", purpose));
    }

    private void makeFirstKeys() {
        try {
            rules.keySet().forEach(this::ensureFirstKey);
        } catch (LostStoreException refusal) {
            // Ends the start before the check of the rows, which would have reported what every purpose lacks
            Map<String, Map<String, Long>> missing = new TreeMap<>();
            try {
                missing.putAll(missingVersions());
            } catch (RuntimeException e) {
                // The message of a database can quote a whole row
                log.error("✖ Only the missing keys of purpose '{}' are reported, since the search for others "
                        + "failed: {}", refusal.purpose, KeyMaintenance.traceWithoutMessages(e));
            }
            missing.put(refusal.purpose, refusal.missing);
            reportMissing(missing, this::sendBeforeRefusal);
            throw refusal;
        }
    }

    private void awaitSwitch(Instant switchAt) {
        log.info("ℹ The start waits until {} for the switch to the keys made in the place of lost ones", switchAt);
        try {
            for (Instant now = clock.instant(); now.isBefore(switchAt); now = clock.instant()) {
                TimeUnit.NANOSECONDS.sleep(Duration.between(now, switchAt).toNanos());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The start was interrupted while it waited for the switch of the "
                    + "keys at " + switchAt, e);
        }
    }

    /**
     * Refuses the start while a purpose has no key to write with. A key the store loses after the first poll of
     * the ring, which goes on holding it, is not noticed here: the next start or maintenance run reports it.
     */
    private void requireAvailable(KeyRing ring) {
        StringBuilder refused = new StringBuilder();
        List<KeyEvent> missing = new ArrayList<>();
        for (String purpose : new TreeSet<>(rules.keySet())) {
            ring.problem(purpose).ifPresent(found -> {
                refused.append("\n  purpose '").append(purpose).append("': ");
                KeyRing.Problem problem = found;
                String declared = "";
                if (found.missingKey() != null && allowed(purpose, found.missingKey())) {
                    // Declared missing, so this previous version is not why the start is refused
                    VersionRecord record = ring.record(purpose).orElseThrow();
                    if (ring.holds(purpose, record.current())) {
                        // Published by another server after this one had looked for a switch to wait for
                        refused.append(found.reason()).append(", and the switch to ").append(record.current())
                                .append(" is at ").append(record.switchAt()).append(". Start again after that");
                        return;
                    }
                    problem = KeyRing.Problem.missing(record.current());
                    declared = purpose + ":" + found.missingKey() + ",";
                }
                refused.append(problem.reason());
                if (problem.missingKey() != null) {
                    missing.add(missing(purpose, problem.missingKey()));
                    refused.append(". Restore the key. To start without it, which leaves the data made with it "
                            + "unreadable, add ").append(declared).append(purpose).append(':')
                            .append(problem.missingKey()).append(" to the setting ")
                            .append(KeySettings.ALLOW_MISSING);
                }
            });
        }
        if (!refused.isEmpty()) {
            missing.forEach(this::sendBeforeRefusal);
            throw new IllegalStateException("No request can be accepted without a key to write with:" + refused);
        }
    }

    /**
     * Makes the first key and the version record of a purpose that has no record, when the store and
     * the data show a new environment. A record that exists is left as it is, readable or not. Nothing is
     * made either when the store holds no key and every version the rows name is declared missing:
     * {@link #replaceMissingCurrent} answers that.
     *
     * <p>A refusal is reported by {@link #start} alone. A bean that needs a key while it is created gets here
     * before that, when no {@code @EventListener} method of the application receives events yet.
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
        if (versions.isEmpty() && allAllowed(purpose, rows)) {
            return;
        }
        requireNewEnvironment(purpose, versions, rows);
        String first = VersionRecord.first().current();
        if (versions.isEmpty()) {
            NewKeys.Result result = NewKeys.create(store, random, purpose, first, rule);
            if (result == NewKeys.Result.READS_BACK_DIFFERENTLY) {
                throw readsBackDifferently(purpose, first);
            }
            // A name taken meanwhile holds the first key another server has made
            if (result == NewKeys.Result.MADE) {
                log.info("ℹ Made the first key {} of purpose '{}', since the key store holds none and no registered "
                        + "KeyUsage counts a row that names one", first, purpose);
            }
        }
        // A record another server has written meanwhile says the same
        store.createRecord(purpose, VersionRecord.first());
    }

    /**
     * @return per purpose, the versions that rows name and the store has no key of, with their rows; the
     *         rows whose version text is no version are summed as {@code invalid}
     */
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
        Map<String, Map<String, Long>> missing = missingVersions();
        StringBuilder refused = new StringBuilder();
        missing.forEach((purpose, versions) -> versions.forEach((version, rows) -> {
            if (!allowed(purpose, version)) {
                refused.append("\n  purpose '").append(purpose).append("' version ").append(version)
                        .append(" (").append(rows).append(" rows, ")
                        .append(INVALID.equals(version)
                                ? "whose version is no key version: no setting starts without them"
                                : "setting " + KeySettings.ALLOW_MISSING + "=" + purpose + ":" + version)
                        .append(')');
            }
        }));
        if (!refused.isEmpty()) {
            reportMissing(missing, this::sendBeforeRefusal);
            throw new IllegalStateException("Rows name key versions that the key store does not hold. "
                    + "Restore a key that was deleted within the recovery time (KeyRestore.restore). Otherwise bring "
                    + "the bucket or directory of the key store back that holds it. When neither is possible, start "
                    + "without the key: the data made with it stays unreadable. For that, set what is named with it, "
                    + "several separated by commas:" + refused);
        }
        reportMissing(missing, events);
    }

    private void reportMissing(Map<String, Map<String, Long>> missing, Consumer<KeyEvent> listener) {
        missing.forEach((purpose, versions) ->
                versions.keySet().forEach(version -> listener.accept(missing(purpose, version))));
    }

    private KeyEvent missing(String purpose, String version) {
        return new KeyEvent(KeyEvent.Type.KEY_MISSING, purpose, version, null, null, allowed(purpose, version));
    }

    /** Sends an event of a start that is refused, whether its listener fails or not. */
    private void sendBeforeRefusal(KeyEvent event) {
        try {
            events.accept(event);
        } catch (RuntimeException e) {
            // The message of a database can quote a whole row
            log.error("✖ The listener failed for {}: {}", event, KeyMaintenance.traceWithoutMessages(e));
        }
    }

    /**
     * Makes and publishes a new key when the key of the current version is lost and declared missing.
     * Its version is above every one in the store, the record and the rows. The record keeps the lost
     * version as {@code previous} until the switch, since servers that still run may hold its key.
     *
     * <p>A store that is lost whole has no record. When rows name keys and all of them are declared
     * missing, the record is made, with the highest version the rows name as the lost one.
     *
     * <p>{@link #requireUsedVersions} has to have passed: for a purpose with a record only the current
     * version is looked at here, not what else rows name.
     *
     * @return the instant of the switch the start has to wait for, also when another server has made
     *         the key already; empty when there is nothing to wait for
     * @throws IllegalStateException    when the new key reads back differently, or the store holds keys
     *                                  of the purpose and no record
     * @throws IllegalArgumentException when the purpose has no data rule
     */
    public Optional<Instant> replaceMissingCurrent(String purpose) {
        DataRule rule = rule(purpose);
        // The key this call has made, and the version it was made to replace
        String made = null;
        String lost = null;
        // Another server was found to be at it: keys without a record are then the ones being made
        boolean contested = false;
        while (true) {
            Optional<KeyStore.StoredRecord> stored = store.readRecord(purpose);
            VersionRecord record = stored.map(KeyStore.StoredRecord::parsed).orElse(null);
            if (record != null) {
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
            }
            // A key made already is published as long as what it replaces is still current
            if (made == null || record != null && !record.current().equals(lost)) {
                Map<String, Long> rows = rows(purpose);
                VersionRecord replacedRecord = record;
                if (record == null) {
                    if (!allAllowed(purpose, rows)) {
                        return Optional.empty();
                    }
                    List<String> versions = contested ? List.of() : store.listVersions(purpose);
                    if (!versions.isEmpty()) {
                        // Another server may have published since the record was read
                        if (store.readRecord(purpose).isPresent()) {
                            continue;
                        }
                        requireNewEnvironment(purpose, versions, rows);
                    }
                    // Stands for the lost record
                    replacedRecord = new VersionRecord(null,
                            Collections.max(rows.keySet(), VersionRecord.BY_NUMBER), null);
                }
                String version = NewKeys.nextVersion(store, purpose, replacedRecord, rows.keySet());
                NewKeys.Result result = NewKeys.create(store, random, purpose, version, rule);
                if (result == NewKeys.Result.READS_BACK_DIFFERENTLY) {
                    throw readsBackDifferently(purpose, version);
                }
                if (result == NewKeys.Result.NAME_TAKEN) {
                    contested = true;
                    continue;
                }
                made = version;
                lost = replacedRecord.current();
            }
            VersionRecord replacement = new VersionRecord(lost, made, clock.instant().plus(timings.switchDelay()));
            boolean written = record != null
                    ? store.replaceRecord(purpose, replacement, stored.get().etag())
                    : store.createRecord(purpose, replacement);
            if (written) {
                return replaced(purpose, replacement);
            }
            contested |= record == null;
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
        Map<String, Long> missing = new TreeMap<>(VersionRecord.BY_NUMBER);
        missing.putAll(rows);
        missing.keySet().removeAll(versions);
        if (versions.isEmpty()) {
            throw new LostStoreException(purpose, missing, found + "The key store is lost or has been replaced, and "
                    + "a new key could not read these rows. Restore the keys when they were deleted within the "
                    + "recovery time (KeyRestore.restore for each, then KeyRestore.restoreRecord). Otherwise bring "
                    + "the bucket or directory of the key store back. " + startWithout(purpose, rows));
        }
        throw new LostStoreException(purpose, missing, found + "Restore the version record "
                + "(KeyRestore.restoreRecord), or bring the bucket or directory of the key store back that holds it.");
    }

    private static String startWithout(String purpose, Map<String, Long> rows) {
        if (rows.containsKey(INVALID)) {
            return "No setting starts without the rows whose version is no key version.";
        }
        return "When neither is possible, start without these keys: the data made with them stays unreadable. For "
                + "that, set " + KeySettings.ALLOW_MISSING + "=" + rows.keySet().stream()
                .map(version -> purpose + ":" + version)
                .collect(Collectors.joining(",")) + ".";
    }

    private Map<String, Long> rows(String purpose) {
        Map<String, Long> rows = new TreeMap<>(VersionRecord.BY_NUMBER);
        usages().stream()
                .filter(usage -> usage.purpose().equals(purpose))
                .forEach(usage -> add(rows, usage));
        return rows;
    }

    /** Adds the rows of a usage per version, those of a version text that is no version as {@code invalid}. */
    static void add(Map<String, Long> rows, KeyUsage usage) {
        usage.countByVersion().forEach((version, count) -> rows.merge(
                version != null && VersionRecord.VERSION.matcher(version).matches() ? version : INVALID,
                count, Long::sum));
    }

    private List<KeyUsage> usages() {
        return requireRules(usages.get(), rules);
    }

    /**
     * @return the usages as given
     * @throws IllegalStateException when the purpose of one has no data rule
     */
    static List<KeyUsage> requireRules(List<KeyUsage> all, Map<String, DataRule> rules) {
        for (KeyUsage usage : all) {
            if (!rules.containsKey(usage.purpose())) {
                throw new IllegalStateException("The key usage '" + usage.name() + "' is of purpose '"
                        + usage.purpose() + "', which has no data rule");
            }
        }
        return all;
    }

    private boolean allowed(String purpose, String version) {
        return !INVALID.equals(version) && allowMissing.getOrDefault(purpose, Set.of()).contains(version);
    }

    /** Whether rows name keys and every one of them is declared missing. */
    private boolean allAllowed(String purpose, Map<String, Long> rows) {
        return !rows.isEmpty() && rows.keySet().stream().allMatch(version -> allowed(purpose, version));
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

    /** The store has lost the version record of a purpose, and maybe its keys, so that no key may be made. */
    private static final class LostStoreException extends IllegalStateException {

        private final String purpose;
        /** The versions rows name and the store has no key of, with their rows. */
        private final Map<String, Long> missing;

        private LostStoreException(String purpose, Map<String, Long> missing, String message) {
            super(message);
            this.purpose = purpose;
            this.missing = missing;
        }
    }
}
