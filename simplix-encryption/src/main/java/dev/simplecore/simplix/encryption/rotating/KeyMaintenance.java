package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * What happens to the data and the keys of a purpose after a rotation: the rows are converted to the
 * current version, where the rule of the purpose asks for it, and the keys that no row uses any more are
 * deleted.
 *
 * <p>The jobs of the application call it, each under a lock of its own: two runs may work on one purpose at
 * once, and rotations may start at any moment. The version record is therefore read again before every
 * batch and before every deletion. No state is kept from one run to the next.
 *
 * <p>No message of an exception is logged: that of a database can quote a whole row.
 */
@Slf4j
public final class KeyMaintenance {

    private static final String CONVERSION = "conversion";
    private static final String DELETION = "deletion";
    private static final int REPORTED_IDS = 10;

    /** Reason of a missing key that is the one to write with. */
    private static final String CURRENT = "current";

    /**
     * @param deletionDelay Time after a switch before which no key is deleted
     * @param batchSize     Most rows of one batch of a conversion
     */
    public record Settings(Duration deletionDelay, int batchSize) {
    }

    /** Rows of one usage that failed for one reason: how many, and the ids of the first 10. */
    public record FailedRows(String usage, String reason, long rows, List<String> firstIds) {
    }

    /** NOT_STARTED: the switch has not passed. STOPPED: asked to stop, or `current` changed; the next run goes on. */
    public enum State {
        NOT_STARTED,
        STOPPED,
        ENDED
    }

    /**
     * What a run has done.
     *
     * @param purpose   Purpose of the run
     * @param state     How far it got
     * @param toVersion Current version of the run; null when the version record could not be read
     * @param remaining Rows per version numbered below {@code toVersion}, and those of no version as
     *                  {@code invalid}, counted after the conversion; empty also when the run did not get that
     *                  far, so it says nothing is left only when {@code state} is not NOT_STARTED and
     *                  {@code error} is null
     * @param converted Number of rows converted
     * @param failed    Rows that could not be converted
     * @param error     Simple class name of the exception that ended the run; null when none did. What the
     *                  run had done until then is reported with it
     * @param deleted   Versions whose keys were deleted
     */
    public record Report(String purpose, State state, String toVersion, Map<String, Long> remaining, int converted,
                         List<FailedRows> failed, String error, List<String> deleted) {
    }

    private final KeyStore store;
    private final Map<String, DataRule> rules;
    private final Supplier<List<KeyUsage>> usages;
    private final Settings settings;
    private final Clock clock;
    private final Consumer<KeyEvent> events;

    /**
     * @param store    Store of the keys
     * @param rules    Data rule of every purpose
     * @param usages   Gives the data made with the keys, asked at every count
     * @param settings When keys are deleted and how many rows a batch takes
     * @param clock    Decides on the switch and on the age of it
     * @param events   Told of missing and deleted keys and of failures
     */
    public KeyMaintenance(KeyStore store, Map<String, DataRule> rules, Supplier<List<KeyUsage>> usages,
                          Settings settings, Clock clock, Consumer<KeyEvent> events) {
        this.store = store;
        this.rules = Map.copyOf(rules);
        this.usages = usages;
        this.settings = settings;
        this.clock = clock;
        this.events = events;
    }

    /**
     * @param usages Gives the data made with the keys, asked at every count
     * @param events Told of missing and deleted keys and of failures
     * @throws IllegalArgumentException when a setting is missing or wrong
     */
    public static KeyMaintenance create(Rotating settings, KeyStore store, Supplier<List<KeyUsage>> usages,
                                        Consumer<KeyEvent> events) {
        return new KeyMaintenance(store, KeySettings.of(settings).rules(), usages,
                new Settings(settings.getDeletionDelay(), settings.getBatchSize()), Clock.systemUTC(), events);
    }

    /**
     * Converts the data of a purpose and then deletes its unused keys.
     *
     * @param purpose Purpose to work on
     * @param stop    Asked before every batch of the conversion; true ends the run there
     * @return what was done, also when an exception ended the run
     * @throws IllegalArgumentException when the purpose has no data rule
     * @throws IllegalStateException    when a usage is of a purpose without a data rule
     */
    public Report run(String purpose, BooleanSupplier stop) {
        DataRule rule = rules.get(purpose);
        if (rule == null) {
            throw new IllegalArgumentException("No data rule for key purpose '" + purpose + "'");
        }
        // A usage without a rule is refused before anything is read or changed
        usagesOf(purpose);
        return new Run(purpose, rule).run(stop);
    }

    private List<KeyUsage> usagesOf(String purpose) {
        return KeyBootstrap.requireRules(usages.get(), rules).stream()
                .filter(usage -> usage.purpose().equals(purpose))
                .toList();
    }

    private static Map<String, Long> count(List<KeyUsage> counted) {
        Map<String, Long> rows = new TreeMap<>(VersionRecord.BY_NUMBER);
        counted.forEach(usage -> KeyBootstrap.add(rows, usage));
        return rows;
    }

    private void send(KeyEvent event) {
        try {
            events.accept(event);
        } catch (RuntimeException e) {
            log.error("✖ The listener failed for {}: {}", event, traceWithoutMessages(e));
        }
    }

    /** The class names of an exception and its causes with their stack frames. */
    static String traceWithoutMessages(Throwable error) {
        StringBuilder trace = new StringBuilder();
        // A chain of causes may lead back to one of its own
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            trace.append(cause == error ? "" : "\nCaused by: ").append(cause.getClass().getName());
            for (StackTraceElement frame : cause.getStackTrace()) {
                trace.append("\n\tat ").append(frame);
            }
        }
        return trace.toString();
    }

    private static boolean below(String version, String current) {
        return VersionRecord.BY_NUMBER.compare(version, current) < 0;
    }

    /** One run over one purpose and what it has done so far. */
    private final class Run {

        private final String purpose;
        private final DataRule rule;
        private final Map<Cause, Rows> failed = new LinkedHashMap<>();
        private final List<String> deleted = new ArrayList<>();
        private Map<String, Long> remaining = Map.of();
        private String toVersion;
        private int converted;
        /** What an exception is reported as a failure of. */
        private String job;
        /** The version whose key is being deleted, which an exception is then about; null otherwise. */
        private String deleting;

        Run(String purpose, DataRule rule) {
            this.purpose = purpose;
            this.rule = rule;
            this.job = rule == DataRule.CONVERT ? CONVERSION : DELETION;
        }

        Report run(BooleanSupplier stop) {
            State state = State.ENDED;
            String error = null;
            try {
                state = maintain(stop);
            } catch (RuntimeException e) {
                log.error("✖ The {} of the keys of purpose '{}' ended with an error, current version {}, key being "
                                + "deleted {}: {}", job, purpose, toVersion == null ? "unknown" : toVersion,
                        deleting == null ? "none" : deleting, traceWithoutMessages(e));
                // The message stays out of the report: that of a database can quote a stored value
                error = e.getClass().getSimpleName();
            }
            List<FailedRows> failures = failed.entrySet().stream()
                    .map(group -> new FailedRows(group.getKey().usage(), group.getKey().reason(),
                            group.getValue().count, List.copyOf(group.getValue().firstIds)))
                    .toList();
            if (!failures.isEmpty()) {
                jobFailed(null, CONVERSION, failures.stream()
                        .map(FailedRows::reason)
                        .distinct()
                        .collect(Collectors.joining(",")));
            }
            if (error != null) {
                jobFailed(deleting, job, error);
            }
            return new Report(purpose, state, toVersion, Collections.unmodifiableMap(remaining), converted,
                    failures, error, List.copyOf(deleted));
        }

        private State maintain(BooleanSupplier stop) {
            KeyStore.StoredRecord stored = storedRecord();
            VersionRecord record = stored.parsed();
            toVersion = record.current();
            if (record.switchAt() != null && clock.instant().isBefore(record.switchAt())) {
                return State.NOT_STARTED;
            }
            // Data moved to a lost key would be unreadable, and the older keys are the last ones there are
            if (!reportMissing().contains(toVersion)) {
                // The servers keep the current and the previous key alone, so a second rotation drops the lost one
                log.error("✖ The key store has lost the current key {} of purpose '{}'. Restart nothing, deploy "
                        + "nothing and rotate nothing: the running servers may hold the last copy of the key. Restore "
                        + "the key (KeyRestore.restore). Only when it cannot be restored, rotate the purpose once, and "
                        + "neither restart nor rotate again until the data has been moved", toVersion, purpose);
                throw new KeyStoreException("The key " + toVersion + " of purpose '" + purpose
                        + "' is not in the key store");
            }
            boolean complete = rule != DataRule.CONVERT || convert(stop);
            countRemaining();
            if (!complete) {
                return State.STOPPED;
            }
            job = DELETION;
            delete(stored, record);
            return State.ENDED;
        }

        private KeyStore.StoredRecord storedRecord() {
            return store.readRecord(purpose)
                    .orElseThrow(() -> new KeyStoreException("Purpose '" + purpose + "' has no version record"));
        }

        /** @return the versions the store has keys of */
        private List<String> reportMissing() {
            Set<String> needed = new TreeSet<>(VersionRecord.BY_NUMBER);
            needed.addAll(count(usagesOf(purpose)).keySet());
            // The servers write with it, also while no row names it yet
            needed.add(toVersion);
            // Listed after the count: a version that rows name has its key by then
            List<String> versions = store.listVersions(purpose);
            needed.removeAll(versions);
            needed.forEach(version -> send(new KeyEvent(KeyEvent.Type.KEY_MISSING, purpose, version, null,
                    version.equals(toVersion) ? CURRENT : null, false)));
            return versions;
        }

        /** @return false when the run has to stop before all rows were looked at */
        private boolean convert(BooleanSupplier stop) {
            for (KeyUsage usage : usagesOf(purpose)) {
                String afterId = null;
                do {
                    // After another rotation the rows would go to a key that is no longer the newest
                    if (stop.getAsBoolean() || !storedRecord().parsed().current().equals(toVersion)) {
                        return false;
                    }
                    KeyUsage.Batch batch = usage.convert(toVersion, afterId, settings.batchSize());
                    converted += batch.converted();
                    batch.failures().forEach(failure -> failed
                            .computeIfAbsent(new Cause(usage.name(), failure.reason()), cause -> new Rows())
                            .add(failure.rowId()));
                    afterId = batch.lastId();
                } while (afterId != null);
            }
            return true;
        }

        private void countRemaining() {
            Map<String, Long> rows = count(usagesOf(purpose));
            rows.keySet().removeIf(version -> !KeyBootstrap.INVALID.equals(version) && !below(version, toVersion));
            remaining = rows;
        }

        /**
         * @param stored The version record as read at the start of the run
         * @param record Its content
         */
        private void delete(KeyStore.StoredRecord stored, VersionRecord record) {
            // A restored record may have no switch: the time it was written stands for it
            Instant switched = record.switchAt() != null ? record.switchAt() : stored.writtenAt();
            // Nobody knows which key a row of no version needs
            if (Duration.between(switched, clock.instant()).compareTo(settings.deletionDelay()) < 0
                    || usagesOf(purpose).isEmpty() || remaining.containsKey(KeyBootstrap.INVALID)) {
                return;
            }
            VersionRecord expected = record;
            for (String version : store.listVersions(purpose)) {
                if (!below(version, toVersion) || remaining.containsKey(version)) {
                    continue;
                }
                deleting = version;
                Optional<String> tag = store.readRuleTag(purpose, version);
                // Another run may have deleted the key since it was listed
                if (tag.isEmpty() && store.readKey(purpose, version).isEmpty()) {
                    continue;
                }
                if (tag.filter(rule.tag()::equals).isEmpty()) {
                    jobFailed(version, DELETION, "data-rule");
                    continue;
                }
                if (version.equals(expected.previous())) {
                    VersionRecord cleared = new VersionRecord(null, expected.current(), expected.switchAt());
                    if (!store.replaceRecord(purpose, cleared, stored.etag())) {
                        return;
                    }
                    expected = cleared;
                }
                if (!storedRecord().parsed().equals(expected)) {
                    return;
                }
                if (unused(version)) {
                    store.deleteKey(purpose, version);
                    deleted.add(version);
                    send(new KeyEvent(KeyEvent.Type.KEY_DELETED, purpose, version, null, null, false));
                }
            }
            deleting = null;
        }

        /** Counts again, right before a deletion. */
        private boolean unused(String version) {
            List<KeyUsage> counted = usagesOf(purpose);
            Map<String, Long> rows = count(counted);
            return !counted.isEmpty() && !rows.containsKey(version) && !rows.containsKey(KeyBootstrap.INVALID);
        }

        private void jobFailed(String version, String failedJob, String reason) {
            send(new KeyEvent(KeyEvent.Type.JOB_FAILED, purpose, version, failedJob, reason, false));
        }
    }

    private record Cause(String usage, String reason) {
    }

    private static final class Rows {

        private long count;
        private final List<String> firstIds = new ArrayList<>();

        void add(String id) {
            count++;
            if (firstIds.size() < REPORTED_IDS) {
                firstIds.add(id);
            }
        }
    }
}
