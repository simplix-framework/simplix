package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.rotating.KeyRotationException.Reason;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Makes the next key of a purpose and publishes it. The servers that poll the version record switch to
 * it together, the switch delay after its publication.
 *
 * <p>Several machines may rotate one purpose at the same time without a lock between them: the
 * conditional writes of the {@link KeyStore} let one through.
 */
public final class KeyRotation {

    private static final int KEY_BYTES = 32;

    private final KeyStore store;
    private final Map<String, DataRule> rules;
    private final KeyTimings timings;
    private final Duration rotationAge;
    private final Clock clock;
    private final SecureRandom random;

    /**
     * @param store       Store of the keys
     * @param rules       Data rule of every purpose
     * @param timings     Gives the switch delay
     * @param rotationAge Age of the current key from which a rotation is due
     * @param clock       Decides on the switch and on the age of a key
     * @param random      Makes the keys
     */
    public KeyRotation(KeyStore store, Map<String, DataRule> rules, KeyTimings timings, Duration rotationAge,
                       Clock clock, SecureRandom random) {
        this.store = store;
        this.rules = Map.copyOf(rules);
        this.timings = timings;
        this.rotationAge = rotationAge;
        this.clock = clock;
        this.random = random;
    }

    /**
     * What a rotation would do.
     *
     * @param purpose Purpose to rotate
     * @param from    Current version
     * @param to      Version to make
     */
    public record Change(String purpose, String from, String to) {
    }

    /**
     * The rotation that the age of the current key asks for. Nothing is written.
     *
     * @return empty while the current key is younger than the rotation age, or not in the store
     * @throws KeyRotationException     when there is no version record, or a rotation is due and the switch
     *                                  to the current version is still to come
     * @throws IllegalArgumentException when the purpose has no data rule
     */
    public Optional<Change> due(String purpose) {
        rule(purpose);
        VersionRecord record = record(purpose);
        Instant now = clock.instant();
        return store.readKey(purpose, record.current())
                .filter(key -> Duration.between(key.createdAt(), now).compareTo(rotationAge) >= 0)
                .map(key -> change(purpose, record));
    }

    /**
     * What a rotation would do. Nothing is written.
     *
     * @param expectedCurrent Version the caller takes to be current; null when any will do
     * @throws KeyRotationException     when there is no version record, the current version is not the
     *                                  expected one, or the switch to it is still to come
     * @throws IllegalArgumentException when the purpose has no data rule
     */
    public Change next(String purpose, String expectedCurrent) {
        rule(purpose);
        VersionRecord record = record(purpose);
        if (expectedCurrent != null && !expectedCurrent.equals(record.current())) {
            throw new KeyRotationException(Reason.UNEXPECTED_VERSION, "The current version of purpose '"
                    + purpose + "' is " + record.current() + ", not the expected one");
        }
        return change(purpose, record);
    }

    /**
     * Makes the key of {@link Change#to()}, and publishes it once it reads back as written.
     *
     * @param change Answer of {@link #next} or {@link #due}
     * @return the version record as written
     * @throws KeyRotationException     when another rotation got ahead or the key reads back differently
     * @throws IllegalArgumentException when the purpose has no data rule
     */
    public VersionRecord rotate(Change change) {
        String purpose = change.purpose();
        DataRule rule = rule(purpose);
        // A change that has grown old must not bring back the number of a key deleted meanwhile
        requireCurrent(store.readRecord(purpose).map(KeyStore.StoredRecord::parsed), change);
        createKey(change, rule);
        return publish(change);
    }

    private void createKey(Change change, DataRule rule) {
        byte[] value = new byte[KEY_BYTES];
        random.nextBytes(value);
        if (!store.createKey(change.purpose(), change.to(), value, rule)) {
            throw changedByAnother(change);
        }
        boolean same = store.readKey(change.purpose(), change.to())
                .map(stored -> MessageDigest.isEqual(value, stored.value()))
                .orElse(false);
        if (!same) {
            throw new KeyRotationException(Reason.READ_BACK_DIFFERS, "The key " + change.to() + " of purpose '"
                    + change.purpose() + "' does not read back as it was written");
        }
    }

    private VersionRecord publish(Change change) {
        String purpose = change.purpose();
        boolean tried = false;
        while (true) {
            Optional<KeyStore.StoredRecord> stored = store.readRecord(purpose);
            Optional<VersionRecord> record = stored.map(KeyStore.StoredRecord::parsed);
            // Only the maker of a key publishes it: the write went through and its answer was lost
            if (tried && record.map(VersionRecord::current).filter(change.to()::equals).isPresent()) {
                return record.get();
            }
            requireCurrent(record, change);
            VersionRecord published = new VersionRecord(change.from(), change.to(),
                    clock.instant().plus(timings.switchDelay()));
            if (store.replaceRecord(purpose, published, stored.get().etag())) {
                return published;
            }
            tried = true;
        }
    }

    private void requireCurrent(Optional<VersionRecord> record, Change change) {
        if (record.isEmpty() || !record.get().current().equals(change.from())) {
            throw changedByAnother(change);
        }
    }

    private Change change(String purpose, VersionRecord record) {
        Instant switchAt = record.switchAt();
        if (switchAt != null && clock.instant().isBefore(switchAt)) {
            throw new KeyRotationException(Reason.SWITCH_PENDING, "Purpose '" + purpose + "' switches to "
                    + record.current() + " at " + switchAt + " only", switchAt);
        }
        return new Change(purpose, record.current(), nextVersion(purpose, record));
    }

    /** Above every key in the store and above the versions of the record, whose keys may be lost. */
    private String nextVersion(String purpose, VersionRecord record) {
        List<String> taken = new ArrayList<>(store.listVersions(purpose));
        taken.add(record.current());
        if (record.previous() != null) {
            taken.add(record.previous());
        }
        String highest = taken.stream().max(VersionRecord.BY_NUMBER).orElseThrow();
        return "v" + new BigInteger(highest.substring(1)).add(BigInteger.ONE);
    }

    private VersionRecord record(String purpose) {
        return store.readRecord(purpose)
                .orElseThrow(() -> new KeyRotationException(Reason.NO_RECORD,
                        "Purpose '" + purpose + "' has no version record"))
                .parsed();
    }

    private DataRule rule(String purpose) {
        DataRule rule = rules.get(purpose);
        if (rule == null) {
            throw new IllegalArgumentException("No data rule for key purpose '" + purpose + "'");
        }
        return rule;
    }

    private static KeyRotationException changedByAnother(Change change) {
        return new KeyRotationException(Reason.CHANGED_BY_ANOTHER, "Another rotation of purpose '"
                + change.purpose() + "' got ahead of the one from " + change.from() + " to " + change.to());
    }
}
