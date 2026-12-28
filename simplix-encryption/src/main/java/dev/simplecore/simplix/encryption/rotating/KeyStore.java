package dev.simplecore.simplix.encryption.rotating;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Keys and version records of the key purposes. A purpose has one version record and a key per
 * version. An empty answer means that the thing asked for does not exist; every other failure is a
 * {@link KeyStoreException}.
 */
public interface KeyStore {

    /**
     * A version record as stored.
     *
     * @param json      Content, which may be unreadable
     * @param etag      Identifies the content, for {@link #replaceRecord}
     * @param writtenAt Time of the last write, also of one that left the content unchanged
     */
    record StoredRecord(String json, String etag, Instant writtenAt) {

        /**
         * @return the record
         * @throws KeyStoreException when the content cannot be read
         */
        public VersionRecord parsed() {
            return VersionRecord.fromJson(json);
        }
    }

    /**
     * A key as stored.
     *
     * @param value     Key material
     * @param createdAt Time the key was stored
     */
    record StoredKey(byte[] value, Instant createdAt) {

        @Override
        public String toString() {
            return "StoredKey[createdAt=" + createdAt + "]";
        }
    }

    /**
     * @throws KeyStoreException when the store is unreadable or unsafe to keep keys in
     */
    void verify();

    Optional<StoredRecord> readRecord(String purpose);

    /** @return false when a record exists already */
    boolean createRecord(String purpose, VersionRecord record);

    /**
     * @param etag Etag of the record being replaced
     * @return false when the record has changed since it was read
     */
    boolean replaceRecord(String purpose, VersionRecord record, String etag);

    /** @return the versions that have a key, ascending by number */
    List<String> listVersions(String purpose);

    Optional<StoredKey> readKey(String purpose, String version);

    /**
     * Stores a key under a name that is free. An existing key and its rule are never changed.
     *
     * @return false when a key of this version exists already
     */
    boolean createKey(String purpose, String version, byte[] value, DataRule rule);

    /** @return the rule tag as stored with the key */
    Optional<String> readRuleTag(String purpose, String version);

    /** Deletes a key so that its value can still be recovered. Does nothing when there is no key. */
    void deleteKey(String purpose, String version);

    /** @return the values of deleted keys of this version that are still recoverable */
    List<byte[]> retainedValues(String purpose, String version);

    /** @return the contents of earlier and deleted version records, newest first */
    List<String> retainedRecords(String purpose);
}
