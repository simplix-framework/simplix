package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.rotating.KeyRestoreException.Reason;
import dev.simplecore.simplix.encryption.rotating.KeyStore.StoredRecord;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Brings back a deleted key or a lost version record from what the {@link KeyStore} retains. Stored
 * data is not touched. Both may run while servers poll the store and keys are rotated.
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

    /**
     * Stores a deleted key again under its version, with the data rule of the purpose. The version
     * record, when it can be read, is then written again as it is: running servers list the keys only
     * after a write of it.
     *
     * @throws KeyRestoreException      when the key exists, or the store retains no value of it or
     *                                  different ones
     * @throws IllegalArgumentException when the purpose has no data rule or the text is not a version
     */
    public void restore(String purpose, String version) {
        DataRule rule = rule(purpose);
        if (!VersionRecord.VERSION.matcher(version).matches()) {
            // Anything can stand in the place of a version, so the text is not repeated
            throw new IllegalArgumentException("Not a key version, asked for purpose '" + purpose + "'");
        }
        if (store.readKey(purpose, version).isPresent()) {
            throw keyExists(purpose, version);
        }
        if (!store.createKey(purpose, version, retainedValue(purpose, version), rule)) {
            throw keyExists(purpose, version);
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
