package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import dev.simplecore.simplix.encryption.provider.VersionedKey;
import dev.simplecore.simplix.encryption.rotating.KeyStore.StoredRecord;
import lombok.extern.slf4j.Slf4j;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Keys of a server and the version it writes with, kept in memory and brought up to date by polling
 * the version records of a {@link KeyStore}.
 *
 * <p>A purpose is in error when its last poll failed, when its last good poll began longer ago than
 * the reference time, or when the key to write with is not held. It then gives out no key at all: a
 * server that may have missed a rotation must not write with the version it knows.
 *
 * <p>A key is read when the ring does not hold it, and every listed one again when the version record
 * has been written: a store that was lost and made anew holds other keys under the same numbers.
 *
 * <p>Only {@link #poll()} asks the store, so a caller of the other methods never waits for it. The one
 * exception is {@link #current} of a purpose that has no version record yet. The store has to limit
 * the time its requests take.
 */
@Slf4j
public final class KeyRing implements AutoCloseable {

    private static final String THREAD_PREFIX = "simplix-key-";

    private final KeyStore store;
    private final KeyTimings timings;
    private final Clock clock;
    private final Map<String, Set<String>> allowMissing;
    private final Map<String, Purpose> purposes = new LinkedHashMap<>();
    private final ExecutorService readers;
    private final Thread poller;
    private final CountDownLatch closed = new CountDownLatch(1);

    private volatile Consumer<String> bootstrap;
    private volatile Consumer<KeyEvent> listener = event -> { };

    /**
     * Asks the store for nothing yet: every purpose is in error until the first {@link #poll()}.
     *
     * @param store        Store of the keys
     * @param purposes     Purposes to hold the keys of
     * @param timings      Poll intervals and time limits
     * @param clock        Decides on the switch and on the age of a poll
     * @param allowMissing Versions per purpose that the operator has declared missing
     */
    public KeyRing(KeyStore store, List<String> purposes, KeyTimings timings, Clock clock,
                   Map<String, Set<String>> allowMissing) {
        this.store = store;
        this.timings = timings;
        this.clock = clock;
        this.allowMissing = allowMissing.entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> Set.copyOf(entry.getValue())));
        purposes.forEach(name -> this.purposes.put(name, new Purpose(name)));
        AtomicInteger readerNumber = new AtomicInteger();
        this.readers = Executors.newCachedThreadPool(
                task -> daemon(task, "read-" + readerNumber.incrementAndGet()));
        this.poller = daemon(this::pollUntilClosed, "poll");
    }

    /**
     * Makes the ring of a server. The store is verified and read once before the polling starts.
     *
     * @param bootstrap Makes the first key of a purpose that {@link #current} is asked for before
     *                  {@link KeyBootstrap#start}
     * @param events    Told of a purpose that stays in error, except for lack of a key that is declared missing.
     *                  Runs in the thread that polls, which waits for it
     * @throws IllegalArgumentException when a setting is missing or wrong
     * @throws KeyStoreException        when the store is unreadable or unsafe to keep keys in
     */
    public static KeyRing create(Rotating settings, KeyStore store, KeyBootstrap bootstrap,
                                 Consumer<KeyEvent> events) {
        KeySettings checked = KeySettings.of(settings);
        store.verify();
        KeyRing ring = new KeyRing(store, List.copyOf(checked.rules().keySet()), checked.timings(),
                Clock.systemUTC(), checked.allowMissing());
        ring.onMissingRecord(bootstrap::ensureFirstKey);
        ring.onEvent(events);
        ring.poll();
        ring.start();
        return ring;
    }

    /**
     * Reads the version records of all purposes at the same time, and the keys that are new or, with a
     * record written since, listed. A purpose that cannot be read is in error at once and leaves the
     * others alone.
     *
     * @return the time to wait until the next call
     */
    public synchronized Duration poll() {
        Instant start = clock.instant();
        readAll();
        boolean error = false;
        for (Purpose purpose : purposes.values()) {
            error |= reportError(purpose, start);
        }
        Duration interval = error ? timings.retry() : timings.poll();
        Duration elapsed = Duration.between(start, clock.instant());
        if (elapsed.isNegative()) {
            // The clock was set back meanwhile, which must not put the next poll off
            return interval;
        }
        return elapsed.compareTo(interval) < 0 ? interval.minus(elapsed) : Duration.ZERO;
    }

    /** Polls in a daemon thread from now on until {@link #close()}. Called once. */
    public void start() {
        poller.start();
    }

    /** Ends the polling, also a poll under way. */
    @Override
    public void close() {
        closed.countDown();
        poller.interrupt();
        readers.shutdownNow();
    }

    /**
     * The version to write with now and its key. While the purpose has no version record, the hook that
     * makes the first key runs in this call, and what it throws is passed on.
     *
     * @throws KeyUnavailableException while the purpose is in error or has no version record
     */
    public VersionedKey current(String purpose) {
        Purpose target = purpose(purpose);
        // A hook that asks for the key it is to make gets the error below
        if (bootstrap != null && target.state.withoutRecord() && !target.bootstrapping.isHeldByCurrentThread()) {
            makeFirstKey(target);
        }
        State state = target.state;
        Instant now = clock.instant();
        requireAvailable(target, state, now);
        String version = state.record().writeVersion(now);
        return new VersionedKey(version, state.keys().get(version));
    }

    /**
     * A key by its version. A version that may exist without being held, since it was restored, is
     * asked for in the next poll.
     *
     * @throws IllegalArgumentException    when the version is not held
     * @throws KeyDeclaredMissingException when the version is not held and declared missing
     * @throws KeyUnavailableException     while the purpose is in error or has no version record
     */
    public SecretKey key(String purpose, String version) {
        Purpose target = purpose(purpose);
        State state = availableState(target);
        SecretKey key = state.keys().get(version);
        if (key != null) {
            return key;
        }
        if (!VersionRecord.VERSION.matcher(version).matches()) {
            // Anything can stand in the place of a version, so the text is not repeated
            throw new IllegalArgumentException("Not a key version, asked for purpose '" + purpose + "'");
        }
        if (VersionRecord.BY_NUMBER.compare(version, state.record().current()) <= 0) {
            target.missing.add(version);
        }
        if (declaredMissing(purpose, version)) {
            throw new KeyDeclaredMissingException(purpose, version);
        }
        throw new IllegalArgumentException("No key " + version + " for purpose '" + purpose + "'");
    }

    /**
     * Every key held, by version and ascending by number.
     *
     * @throws KeyUnavailableException while the purpose is in error or has no version record
     */
    public Map<String, SecretKey> retained(String purpose) {
        return availableState(purpose(purpose)).keys();
    }

    /** @return the version record as last read, also while the purpose is in error */
    public Optional<VersionRecord> record(String purpose) {
        return Optional.ofNullable(purpose(purpose).state.record());
    }

    /** @return false while the purpose is in error or has no version record */
    public boolean available(String purpose) {
        return problem(purpose(purpose).state, clock.instant()) == null;
    }

    /** @return the version to write with now by the record as last read, also while the purpose is in error */
    Optional<String> writeVersion(String purpose) {
        return record(purpose).map(record -> record.writeVersion(clock.instant()));
    }

    /** @return whether the key of a version is held, also while the purpose is in error */
    boolean holds(String purpose, String version) {
        return purpose(purpose).state.keys().containsKey(version);
    }

    /** @return why the purpose gives out no key; empty when it does */
    Optional<Problem> problem(String purpose) {
        return Optional.ofNullable(problem(purpose(purpose).state, clock.instant()));
    }

    /**
     * Why a purpose gives out no key.
     *
     * @param reason     Text without details of the store
     * @param missingKey Version to write with when it is its key that is not held; null for every other reason
     */
    record Problem(String reason, String missingKey) {

        private Problem(String reason) {
            this(reason, null);
        }

        static Problem missing(String version) {
            return new Problem("the key " + version + " is not in the key store", version);
        }
    }

    /**
     * @param bootstrap Makes the first key and the version record of the purpose it is given. Called by
     *                  {@link #current} as long as the store has shown no record of the purpose, by one
     *                  thread at a time per purpose
     */
    void onMissingRecord(Consumer<String> bootstrap) {
        this.bootstrap = bootstrap;
    }

    /** @param listener Called by {@link #poll()}, which waits for it */
    void onEvent(Consumer<KeyEvent> listener) {
        this.listener = listener;
    }

    private void pollUntilClosed() {
        try {
            Duration wait = Duration.ZERO;
            while (!closed.await(wait.toNanos(), TimeUnit.NANOSECONDS)) {
                wait = pollLogged();
            }
        } catch (InterruptedException e) {
            // close() interrupts the wait
        }
    }

    private Duration pollLogged() {
        try {
            return poll();
        } catch (RuntimeException | Error e) {
            // Without this thread every purpose would stay in error until a restart
            if (closed.getCount() > 0) {
                log.error("✖ A poll of the key store ended with an error", e);
            }
            return timings.retry();
        }
    }

    private void readAll() {
        List<Callable<Object>> reads = purposes.values().stream()
                .map(purpose -> Executors.callable(() -> read(purpose)))
                .toList();
        try {
            for (Future<Object> read : readers.invokeAll(reads)) {
                read.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new KeyStoreException("The poll of the key store was interrupted", e);
        } catch (ExecutionException e) {
            throw new KeyStoreException("The poll of the key store ended with an error", e.getCause());
        }
    }

    /**
     * Runs the hook and reads the purpose. The lock is another one than that of a read, so a poll of the
     * purpose does not wait for the hook.
     */
    private void makeFirstKey(Purpose purpose) {
        purpose.bootstrapping.lock();
        try {
            if (purpose.state.withoutRecord()) {
                bootstrap.accept(purpose.name);
                read(purpose);
            }
        } finally {
            purpose.bootstrapping.unlock();
        }
    }

    /** The reads of a purpose follow each other, so an older answer never replaces a newer one. */
    private void read(Purpose purpose) {
        purpose.reading.lock();
        try {
            purpose.state = nextState(purpose);
            logChange(purpose);
        } finally {
            purpose.reading.unlock();
        }
    }

    private State nextState(Purpose purpose) {
        State before = purpose.state;
        // Taken before the request, since the answer may be as old as that
        Instant start = clock.instant();
        try {
            Optional<StoredRecord> stored = store.readRecord(purpose.name);
            if (stored.isPresent()) {
                purpose.recordSeen = true;
                return loaded(purpose, before, stored.get(), start);
            }
            if (purpose.recordSeen) {
                throw new KeyStoreException("The version record of purpose '" + purpose.name + "' is gone");
            }
            return new State(start, null, null, Map.of(), null);
        } catch (Throwable e) {
            // An Error too: it must neither go unreported nor end the round of the other purposes
            return before.failed(e);
        }
    }

    private State loaded(Purpose purpose, State before, StoredRecord stored, Instant start) {
        boolean written = !stored.equals(before.stored());
        VersionRecord record = written ? stored.parsed() : before.record();
        Map<String, SecretKey> keys = new TreeMap<>(VersionRecord.BY_NUMBER);
        keys.putAll(before.keys());

        Set<String> missing = Set.copyOf(purpose.missing);
        Set<String> wanted = new TreeSet<>(missing);
        // Asked for in every poll until it is there. key() cannot remember it, since it gives no answer
        // once the purpose is in error for lack of this key
        wanted.add(record.current());
        List<String> listed = List.of();
        if (written) {
            listed = store.listVersions(purpose.name);
            wanted.addAll(listed);
            // A server that holds a key the store has lost goes on with it as long as the record names it
            keys.keySet().removeIf(version ->
                    !version.equals(record.current()) && !version.equals(record.previous()));
        }
        for (String version : wanted) {
            // What the store lists replaces what is held
            if (listed.contains(version) || !keys.containsKey(version)) {
                store.readKey(purpose.name, version)
                        .ifPresent(key -> keys.put(version, new SecretKeySpec(key.value(), "AES")));
            }
        }
        purpose.missing.removeAll(missing);
        return new State(start, stored, record, Collections.unmodifiableMap(keys), null);
    }

    /** Logs what is wrong with a purpose when a read finds it, and that it is available again. */
    private void logChange(Purpose purpose) {
        Problem problem = error(purpose.state);
        String error = problem == null ? null : problem.reason();
        if (Objects.equals(error, purpose.loggedError) || closed.getCount() == 0) {
            return;
        }
        if (error != null) {
            log.warn("⚠ The keys of purpose '{}' are unavailable: {}", purpose.name, error, purpose.state.failure());
        } else if (!purpose.state.withoutRecord()) {
            log.info("✔ The keys of purpose '{}' are available again", purpose.name);
        }
        purpose.loggedError = error;
    }

    /**
     * Reports a purpose once when it has been in error for long. The lack of a key to write with that is
     * declared missing does not count: the operator knows of it, and the switch to its replacement ends it.
     *
     * @param round Start of the poll
     * @return whether the purpose is in error
     */
    private boolean reportError(Purpose purpose, Instant round) {
        Problem problem = error(purpose.state);
        if (problem == null || declaredMissing(purpose.name, problem.missingKey())) {
            purpose.errorSince = null;
            purpose.errorReported = false;
            return problem != null;
        }
        if (purpose.errorSince == null) {
            purpose.errorSince = round;
        }
        if (!purpose.errorReported && !round.isBefore(purpose.errorSince.plus(timings.unavailableNotice()))) {
            purpose.errorReported = true;
            send(new KeyEvent(KeyEvent.Type.STORE_UNAVAILABLE, purpose.name, null, null, problem.reason(), false));
        }
        return true;
    }

    private void send(KeyEvent event) {
        try {
            listener.accept(event);
        } catch (RuntimeException e) {
            // The message of a database can quote a whole row
            log.error("✖ The listener failed for {}: {}", event, KeyMaintenance.traceWithoutMessages(e));
        }
    }

    private boolean declaredMissing(String purpose, String version) {
        return version != null && allowMissing.getOrDefault(purpose, Set.of()).contains(version);
    }

    private Purpose purpose(String name) {
        Purpose purpose = purposes.get(name);
        if (purpose == null) {
            throw new IllegalArgumentException("Unknown key purpose '" + name + "'");
        }
        return purpose;
    }

    private State availableState(Purpose purpose) {
        State state = purpose.state;
        requireAvailable(purpose, state, clock.instant());
        return state;
    }

    private void requireAvailable(Purpose purpose, State state, Instant now) {
        Problem problem = problem(state, now);
        if (problem != null) {
            throw new KeyUnavailableException(purpose.name, problem.reason());
        }
    }

    /** @return why the purpose is in error; null when it is not, also while it has no version record yet */
    private Problem error(State state) {
        return state.withoutRecord() ? null : problem(state, clock.instant());
    }

    /** @return why no key is given out; null when nothing is wrong */
    private Problem problem(State state, Instant now) {
        if (state.failure() != null) {
            return new Problem("the last poll of the key store failed");
        }
        if (state.pollStart() == null) {
            return new Problem("the key store has not been polled yet");
        }
        if (state.record() == null) {
            return new Problem("it has no version record yet");
        }
        if (now.isAfter(state.pollStart().plus(timings.reference()))) {
            return new Problem("the last good poll of the key store is too long ago");
        }
        String version = state.record().writeVersion(now);
        return state.keys().containsKey(version) ? null : Problem.missing(version);
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, THREAD_PREFIX + name);
        thread.setDaemon(true);
        return thread;
    }

    /** What the ring knows of one purpose. */
    private static final class Purpose {

        private final String name;
        private final Lock reading = new ReentrantLock();
        private final ReentrantLock bootstrapping = new ReentrantLock();

        /** Versions asked for in vain since the last good poll. */
        private final Set<String> missing = ConcurrentHashMap.newKeySet();

        /** Written under {@link #reading} only. */
        private volatile State state = new State(null, null, null, Map.of(), null);

        /** Whether the store has ever shown a record, a readable one or not; used under {@link #reading} only. */
        private boolean recordSeen;

        /** The error last logged; null when the purpose was not in error. Used under {@link #reading} only. */
        private String loggedError;

        /** Start of the first poll that found an error to report; used by {@link KeyRing#poll()} only. */
        private Instant errorSince;
        private boolean errorReported;

        private Purpose(String name) {
            this.name = name;
        }
    }

    /**
     * Result of the polls so far, replaced as a whole.
     *
     * @param pollStart Start of the last good poll; null before the first
     * @param stored    Version record of the last good poll as stored; null when there was none
     * @param record    The same, parsed
     * @param keys      Keys held, by version
     * @param failure   Why the last poll failed; null when it was good
     */
    private record State(Instant pollStart, StoredRecord stored, VersionRecord record,
                         Map<String, SecretKey> keys, Throwable failure) {

        /** The store has been read and has never shown a version record. */
        boolean withoutRecord() {
            return pollStart != null && record == null && failure == null;
        }

        State failed(Throwable e) {
            return new State(pollStart, stored, record, keys, e);
        }
    }
}
