package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import dev.simplecore.simplix.encryption.rotating.KeyRestoreException.Reason;
import dev.simplecore.simplix.encryption.rotating.KeyStore.StoredKey;
import dev.simplecore.simplix.encryption.rotating.KeyStore.StoredRecord;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Brings back a deleted key or a lost version record from what the {@link KeyStore} retains. Stored
 * data is not touched. Both may run while servers poll the store and keys are rotated.
 *
 * <p>The module never restores a key by itself: a command of the application calls it, which has to work while the
 * application refuses to start. {@link #create} needs no bean for that.
 */
public final class KeyRestore {

    private final KeyStore store;
    private final Map<String, DataRule> rules;

    /**
     * @param store Store of the keys
     * @param rules Data rule of every purpose
     */
    public KeyRestore(KeyStore store, Map<String, DataRule> rules) {
        this.store = store;
        this.rules = Map.copyOf(rules);
    }

    /** @throws IllegalArgumentException when a setting is missing or wrong */
    public static KeyRestore create(Rotating settings, KeyStore store) {
        return new KeyRestore(store, KeySettings.of(settings).rules());
    }

    /**
     * Stores a deleted key again under its version, with the data rule of the purpose. The version
     * record, when it can be read, is then written again as it is: running servers list the keys only
     * after a write of it.
     *
     * <p>A restore that was cut off before that write is finished by calling this again: a key that
     * equals every value retained of it counts as restored and is left as it is.
     *
     * @throws KeyRestoreException      when there is a key that is not the retained one, or the store
     *                                  retains no value of a missing key or different ones
     * @throws IllegalArgumentException when the purpose has no data rule or the text is not a version
     */
    public void restore(String purpose, String version) {
        DataRule rule = rule(purpose);
        if (!VersionRecord.VERSION.matcher(version).matches()) {
            // Anything can stand in the place of a version, so the text is not repeated
            throw new IllegalArgumentException("Not a key version, asked for purpose '" + purpose + "'");
        }
        Optional<StoredKey> held = store.readKey(purpose, version);
        if (held.isPresent()) {
            if (!restoredBefore(purpose, version, held.get().value())) {
                throw keyExists(purpose, version);
            }
        } else {
            byte[] value = retainedValue(purpose, version);
            // Refused also when the answer of the write was lost, or another one restores the same key
            if (!store.createKey(purpose, version, value, rule) && !holds(purpose, version, value)) {
                throw keyExists(purpose, version);
            }
        }
        writeRecordAgain(purpose);
    }

    /**
     * Writes a version record where there is none or one that cannot be read: the newest retained one
     * that can be read, or else one that names the highest key of the store as current.
     *
     * @return the record as written
     * @throws KeyRestoreException      when there is a record that can be read, the store holds neither
     *                                  a retained record nor a key, or another one wrote the record
     *                                  meanwhile
     * @throws IllegalArgumentException when the purpose has no data rule
     */
    public VersionRecord restoreRecord(String purpose) {
        rule(purpose);
        Optional<StoredRecord> stored = store.readRecord(purpose);
        if (stored.flatMap(present -> readable(present.json())).isPresent()) {
            throw new KeyRestoreException(Reason.RECORD_EXISTS,
                    "Purpose '" + purpose + "' has a version record that can be read");
        }
        VersionRecord record = store.retainedRecords(purpose).stream()
                .map(KeyRestore::readable)
                .flatMap(Optional::stream)
                .findFirst()
                .orElseGet(() -> recordOfHighestKey(purpose));
        boolean written = stored.isPresent()
                ? store.replaceRecord(purpose, record, stored.get().etag())
                : store.createRecord(purpose, record);
        // A write that went through can be refused when its answer was lost
        if (!written && !Objects.equals(record, store.readRecord(purpose)
                .flatMap(present -> readable(present.json()))
                .orElse(null))) {
            throw new KeyRestoreException(Reason.CHANGED_BY_ANOTHER,
                    "The version record of purpose '" + purpose + "' was written by another one meanwhile");
        }
        return record;
    }

    private byte[] retainedValue(String purpose, String version) {
        List<byte[]> values = store.retainedValues(purpose, version);
        if (values.isEmpty()) {
            throw new KeyRestoreException(Reason.NOTHING_RETAINED,
                    "No deleted key " + version + " of purpose '" + purpose + "' is retained");
        }
        byte[] value = values.get(0);
        if (!values.stream().allMatch(other -> Arrays.equals(value, other))) {
            throw new KeyRestoreException(Reason.VALUES_DIFFER, "The deleted keys " + version
                    + " of purpose '" + purpose + "' are not all the same");
        }
        return value;
    }

    private boolean restoredBefore(String purpose, String version, byte[] held) {
        List<byte[]> values = store.retainedValues(purpose, version);
        return !values.isEmpty() && values.stream().allMatch(value -> Arrays.equals(held, value));
    }

    private boolean holds(String purpose, String version, byte[] value) {
        return store.readKey(purpose, version)
                .map(key -> Arrays.equals(value, key.value()))
                .orElse(false);
    }

    /** Leaves a record that is missing or cannot be read, which {@link #restoreRecord} is for. */
    private void writeRecordAgain(String purpose) {
        while (true) {
            Optional<StoredRecord> stored = store.readRecord(purpose);
            Optional<VersionRecord> record = stored.flatMap(present -> readable(present.json()));
            // Refused when another write came between, whose content is then the one to keep
            if (record.isEmpty() || store.replaceRecord(purpose, record.get(), stored.get().etag())) {
                return;
            }
        }
    }

    private VersionRecord recordOfHighestKey(String purpose) {
        List<String> versions = store.listVersions(purpose);
        if (versions.isEmpty()) {
            throw new KeyRestoreException(Reason.NOTHING_RETAINED,
                    "Purpose '" + purpose + "' has neither a retained version record nor a key");
        }
        return new VersionRecord(null, versions.get(versions.size() - 1), null);
    }

    private DataRule rule(String purpose) {
        DataRule rule = rules.get(purpose);
        if (rule == null) {
            throw new IllegalArgumentException("No data rule for key purpose '" + purpose + "'");
        }
        return rule;
    }

    private static Optional<VersionRecord> readable(String json) {
        try {
            return Optional.of(VersionRecord.fromJson(json));
        } catch (KeyStoreException e) {
            return Optional.empty();
        }
    }

    private static KeyRestoreException keyExists(String purpose, String version) {
        return new KeyRestoreException(Reason.KEY_EXISTS,
                "Purpose '" + purpose + "' has a key " + version + " already");
    }
}
