package dev.simplecore.simplix.encryption.rotating;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Key store in memory that notes the calls that read from it, such as {@code readKey encryption v1},
 * and fails when told to. It retains nothing that was deleted or replaced.
 */
class InMemoryKeyStore implements KeyStore {

    private record Entry(StoredKey key, DataRule rule) {
    }

    private final Clock clock;
    private final Map<String, StoredRecord> records = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Entry>> keys = new ConcurrentHashMap<>();
    private final Map<String, RuntimeException> failures = new ConcurrentHashMap<>();
    private final List<String> calls = new CopyOnWriteArrayList<>();

    /** @param clock Gives the time of writes */
    InMemoryKeyStore(Clock clock) {
        this.clock = clock;
    }

    /** @return the calls that read, in their order */
    List<String> calls() {
        return List.copyOf(calls);
    }

    void clearCalls() {
        calls.clear();
    }

    /**
     * Makes calls fail until {@link #recover}.
     *
     * @param target A purpose, for every call that reads from it, or one call as it is noted
     */
    void fail(String target, RuntimeException failure) {
        failures.put(target, failure);
    }

    void recover(String target) {
        failures.remove(target);
    }

    /** Puts {@code json} as the version record of a purpose, whatever is there. */
    void writeRawRecord(String purpose, String json) {
        records.put(purpose, new StoredRecord(json, json, clock.instant()));
    }

    void writeRecord(String purpose, VersionRecord record) {
        writeRawRecord(purpose, record.toJson());
    }

    void removeRecord(String purpose) {
        records.remove(purpose);
    }

    @Override
    public void verify() {
        // Nothing can be wrong with it
    }

    @Override
    public Optional<StoredRecord> readRecord(String purpose) {
        read("readRecord " + purpose, purpose);
        return Optional.ofNullable(records.get(purpose));
    }

    @Override
    public boolean createRecord(String purpose, VersionRecord record) {
        String json = record.toJson();
        return records.putIfAbsent(purpose, new StoredRecord(json, json, clock.instant())) == null;
    }

    @Override
    public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
        String json = record.toJson();
        StoredRecord replacement = new StoredRecord(json, json, clock.instant());
        return records.computeIfPresent(purpose,
                (name, stored) -> stored.etag().equals(etag) ? replacement : stored) == replacement;
    }

    @Override
    public List<String> listVersions(String purpose) {
        read("listVersions " + purpose, purpose);
        return keys(purpose).keySet().stream().sorted(VersionRecord.BY_NUMBER).toList();
    }

    @Override
    public Optional<StoredKey> readKey(String purpose, String version) {
        read("readKey " + purpose + " " + version, purpose);
        return Optional.ofNullable(keys(purpose).get(version)).map(Entry::key);
    }

    @Override
    public boolean createKey(String purpose, String version, byte[] value, DataRule rule) {
        Entry entry = new Entry(new StoredKey(value.clone(), clock.instant()), rule);
        return keys(purpose).putIfAbsent(version, entry) == null;
    }

    @Override
    public Optional<String> readRuleTag(String purpose, String version) {
        read("readRuleTag " + purpose + " " + version, purpose);
        return Optional.ofNullable(keys(purpose).get(version)).map(entry -> entry.rule().tag());
    }

    @Override
    public void deleteKey(String purpose, String version) {
        keys(purpose).remove(version);
    }

    @Override
    public List<byte[]> retainedValues(String purpose, String version) {
        return List.of();
    }

    @Override
    public List<String> retainedRecords(String purpose) {
        return List.of();
    }

    private void read(String call, String purpose) {
        calls.add(call);
        for (String target : List.of(purpose, call)) {
            RuntimeException failure = failures.get(target);
            if (failure != null) {
                throw failure;
            }
        }
    }

    private Map<String, Entry> keys(String purpose) {
        return keys.computeIfAbsent(purpose, name -> new ConcurrentHashMap<>());
    }
}
