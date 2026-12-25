package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.rotating.KeyRestoreException.Reason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class KeyRestoreTest {

    private static final String PURPOSE = "encryption";
    private static final String HASH = "member-hash";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration RECOVERY = Duration.ofDays(30);
    private static final Map<String, DataRule> RULES = Map.of(PURPOSE, DataRule.CONVERT, HASH, DataRule.KEEP);
    private static final VersionRecord SECOND = new VersionRecord("v1", "v2", START);

    @TempDir
    Path temp;

    private final SettableClock clock = new SettableClock(START);
    private FileKeyStore store;
    private KeyRestore restore;

    @BeforeEach
    void setUp() {
        store = new FileKeyStore(directory(), RECOVERY, clock);
        restore = new KeyRestore(store, RULES);
    }

    @Test
    void restoresTheRetainedBytesWithTheRuleTag() {
        store.createRecord(HASH, VersionRecord.first());
        store.createKey(HASH, "v1", value(1), DataRule.KEEP);
        store.deleteKey(HASH, "v1");

        restore.restore(HASH, "v1");

        assertThat(store.readKey(HASH, "v1").orElseThrow().value()).isEqualTo(value(1));
        assertThat(store.readRuleTag(HASH, "v1")).contains("keep");
    }

    @Test
    void restoresAfterASecondDeletionOfTheSameBytes() {
        twoKeys();
        store.deleteKey(PURPOSE, "v1");
        restore.restore(PURPOSE, "v1");
        clock.advance(Duration.ofHours(1));
        store.deleteKey(PURPOSE, "v1");

        restore.restore(PURPOSE, "v1");

        assertThat(store.retainedValues(PURPOSE, "v1")).hasSize(2);
        assertThat(store.readKey(PURPOSE, "v1").orElseThrow().value()).isEqualTo(value(1));
    }

    @Test
    void refusesWhenRetainedValuesDiffer() {
        twoKeys();
        store.deleteKey(PURPOSE, "v1");
        clock.advance(Duration.ofHours(1));
        store.createKey(PURPOSE, "v1", value(9), DataRule.CONVERT);
        store.deleteKey(PURPOSE, "v1");

        assertRefused(() -> restore.restore(PURPOSE, "v1"), Reason.VALUES_DIFFER);
    }

    @Test
    void refusesAnExistingKey() {
        twoKeys();

        assertRefused(() -> restore.restore(PURPOSE, "v1"), Reason.KEY_EXISTS);

        store.deleteKey(PURPOSE, "v1");
        store.createKey(PURPOSE, "v1", value(9), DataRule.CONVERT);
        assertRefused(() -> restore.restore(PURPOSE, "v1"), Reason.KEY_EXISTS);
    }

    @Test
    void refusesAKeyStoredByAnotherMeanwhile() {
        twoKeys();
        store.deleteKey(PURPOSE, "v1");
        KeyStore late = new FileKeyStore(directory(), RECOVERY, clock) {
            @Override
            public boolean createKey(String purpose, String version, byte[] value, DataRule rule) {
                store.createKey(purpose, version, value(9), rule);
                return super.createKey(purpose, version, value, rule);
            }
        };

        assertThat(refusal(() -> new KeyRestore(late, RULES).restore(PURPOSE, "v1"))).isEqualTo(Reason.KEY_EXISTS);
    }

    @Test
    void aRestoreCutOffBeforeTheRecordCanBeRepeated() {
        twoKeys();
        store.deleteKey(PURPOSE, "v1");
        KeyStore failingOnce = new FileKeyStore(directory(), RECOVERY, clock) {
            private boolean failed;

            @Override
            public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
                if (!failed) {
                    failed = true;
                    throw new KeyStoreException("The store does not answer");
                }
                return super.replaceRecord(purpose, record, etag);
            }
        };
        KeyRestore cutOff = new KeyRestore(failingOnce, RULES);
        assertThatThrownBy(() -> cutOff.restore(PURPOSE, "v1")).isInstanceOf(KeyStoreException.class);
        Instant madeAt = store.readKey(PURPOSE, "v1").orElseThrow().createdAt();
        clock.advance(Duration.ofHours(1));

        cutOff.restore(PURPOSE, "v1");

        KeyStore.StoredRecord stored = store.readRecord(PURPOSE).orElseThrow();
        assertThat(stored.parsed()).isEqualTo(SECOND);
        assertThat(stored.writtenAt()).isEqualTo(START.plus(Duration.ofHours(1)));
        assertThat(store.readKey(PURPOSE, "v1").orElseThrow().createdAt()).isEqualTo(madeAt);
    }

    @Test
    void aLostAnswerOfTheKeyWriteIsNoRefusal() {
        twoKeys();
        store.deleteKey(PURPOSE, "v1");
        clock.advance(Duration.ofHours(1));
        KeyStore answerLost = new FileKeyStore(directory(), RECOVERY, clock) {
            @Override
            public boolean createKey(String purpose, String version, byte[] value, DataRule rule) {
                super.createKey(purpose, version, value, rule);
                return false;
            }
        };

        new KeyRestore(answerLost, RULES).restore(PURPOSE, "v1");

        assertThat(store.readKey(PURPOSE, "v1").orElseThrow().value()).isEqualTo(value(1));
        assertThat(store.readRecord(PURPOSE).orElseThrow().writtenAt())
                .isEqualTo(START.plus(Duration.ofHours(1)));
    }

    @Test
    void refusesWhenNothingIsRetained() {
        twoKeys();

        assertRefused(() -> restore.restore(PURPOSE, "v3"), Reason.NOTHING_RETAINED);
    }

    @Test
    void aRestoreWritesTheRecordAgainUnchanged() {
        twoKeys();
        store.deleteKey(PURPOSE, "v1");
        clock.advance(Duration.ofHours(1));

        restore.restore(PURPOSE, "v1");

        KeyStore.StoredRecord stored = store.readRecord(PURPOSE).orElseThrow();
        assertThat(stored.parsed()).isEqualTo(SECOND);
        assertThat(stored.writtenAt()).isEqualTo(START.plus(Duration.ofHours(1)));
    }

    @Test
    void aRotationMeanwhileDoesNotFailTheRestore() {
        twoKeys();
        store.deleteKey(PURPOSE, "v1");
        KeyRotation rotation = new KeyRotation(store, RULES, KeyTimings.defaults(), Duration.ofDays(90), clock,
                new SecureRandom());
        KeyStore rotatedMeanwhile = new FileKeyStore(directory(), RECOVERY, clock) {
            private boolean rotated;

            @Override
            public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
                if (!rotated) {
                    rotated = true;
                    rotation.rotate(rotation.next(purpose, "v2"));
                }
                return super.replaceRecord(purpose, record, etag);
            }
        };

        new KeyRestore(rotatedMeanwhile, RULES).restore(PURPOSE, "v1");

        assertThat(stored(PURPOSE)).isEqualTo(
                new VersionRecord("v2", "v3", START.plus(KeyTimings.defaults().switchDelay())));
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2", "v3");
    }

    @Test
    void aKeyIsRestoredWithoutARecord() {
        store.createKey(PURPOSE, "v1", value(1), DataRule.CONVERT);
        store.deleteKey(PURPOSE, "v1");

        restore.restore(PURPOSE, "v1");

        assertThat(store.listVersions(PURPOSE)).containsExactly("v1");
        assertThat(store.readRecord(PURPOSE)).isEmpty();
    }

    @Test
    void aKeyIsRestoredBesideAnUnreadableRecord() {
        twoKeys();
        store.deleteKey(PURPOSE, "v1");
        corrupt(PURPOSE, "not a record");

        restore.restore(PURPOSE, "v1");

        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
        assertThat(store.readRecord(PURPOSE).orElseThrow().json()).isEqualTo("not a record");
    }

    @Test
    void aRunningRingHoldsARestoredKeyAfterOnePoll() {
        twoKeys();
        try (KeyRing ring = new KeyRing(store, List.of(PURPOSE), KeyTimings.defaults(), clock, Map.of())) {
            ring.poll();
            store.deleteKey(PURPOSE, "v1");
            // The ring lets the key go once the record is written and names it no longer
            clock.advance(Duration.ofSeconds(30));
            store.replaceRecord(PURPOSE, new VersionRecord(null, "v2", null),
                    store.readRecord(PURPOSE).orElseThrow().etag());
            ring.poll();
            assertThat(ring.retained(PURPOSE)).containsOnlyKeys("v2");

            clock.advance(Duration.ofSeconds(30));
            restore.restore(PURPOSE, "v1");
            ring.poll();

            assertThat(ring.retained(PURPOSE)).containsOnlyKeys("v1", "v2");
            assertThat(ring.retained(PURPOSE).get("v1").getEncoded()).isEqualTo(value(1));
        }
    }

    @Test
    void restoresTheNewestRetainedRecord() {
        store.createRecord(PURPOSE, VersionRecord.first());
        replace(PURPOSE, SECOND);
        replace(PURPOSE, new VersionRecord("v2", "v3", START));
        removeRecord(PURPOSE);

        VersionRecord restored = restore.restoreRecord(PURPOSE);

        assertThat(restored).isEqualTo(SECOND);
        assertThat(stored(PURPOSE)).isEqualTo(SECOND);
    }

    @Test
    void passesARetainedRecordThatCannotBeRead() {
        store.createRecord(PURPOSE, VersionRecord.first());
        replace(PURPOSE, SECOND);
        corrupt(PURPOSE, "{");
        replace(PURPOSE, new VersionRecord("v2", "v3", START));
        removeRecord(PURPOSE);

        assertThat(restore.restoreRecord(PURPOSE)).isEqualTo(VersionRecord.first());
        assertThat(store.retainedRecords(PURPOSE)).first().isEqualTo("{");
    }

    @Test
    void replacesAnUnreadableRecord() {
        store.createRecord(PURPOSE, VersionRecord.first());
        replace(PURPOSE, SECOND);
        corrupt(PURPOSE, "{}");

        assertThat(restore.restoreRecord(PURPOSE)).isEqualTo(VersionRecord.first());
        assertThat(stored(PURPOSE)).isEqualTo(VersionRecord.first());
    }

    @Test
    void refusesAReadableRecord() {
        twoKeys();
        replace(PURPOSE, new VersionRecord(null, "v2", null));

        assertRefused(() -> restore.restoreRecord(PURPOSE), Reason.RECORD_EXISTS);
    }

    @Test
    void makesARecordOfTheHighestKeyWhenNoneIsRetained() {
        store.createKey(PURPOSE, "v1", value(1), DataRule.CONVERT);
        store.createKey(PURPOSE, "v3", value(3), DataRule.CONVERT);

        VersionRecord record = restore.restoreRecord(PURPOSE);

        assertThat(record).isEqualTo(new VersionRecord(null, "v3", null));
        assertThat(store.readRecord(PURPOSE).orElseThrow().json()).isEqualTo("{\"current\":\"v3\"}");
    }

    @Test
    void refusesAStoreWithoutAnyKey() {
        assertRefused(() -> restore.restoreRecord(PURPOSE), Reason.NOTHING_RETAINED);
    }

    @Test
    void refusesARecordWithoutAnyKeyAndKeepsItUnreadable() {
        store.createRecord(PURPOSE, VersionRecord.first());
        corrupt(PURPOSE, "{");

        assertRefused(() -> restore.restoreRecord(PURPOSE), Reason.NOTHING_RETAINED);
    }

    @Test
    void aWriteWhoseAnswerWasLostSucceeds() {
        store.createKey(PURPOSE, "v1", value(1), DataRule.CONVERT);
        KeyStore answerLost = new FileKeyStore(directory(), RECOVERY, clock) {
            @Override
            public boolean createRecord(String purpose, VersionRecord record) {
                super.createRecord(purpose, record);
                return false;
            }
        };

        assertThat(new KeyRestore(answerLost, RULES).restoreRecord(PURPOSE)).isEqualTo(VersionRecord.first());
    }

    @Test
    void aRecordWrittenByAnotherMeanwhileStays() {
        store.createKey(PURPOSE, "v1", value(1), DataRule.CONVERT);
        KeyStore late = new FileKeyStore(directory(), RECOVERY, clock) {
            @Override
            public boolean createRecord(String purpose, VersionRecord record) {
                store.createRecord(purpose, SECOND);
                return super.createRecord(purpose, record);
            }
        };

        assertThat(refusal(() -> new KeyRestore(late, RULES).restoreRecord(PURPOSE)))
                .isEqualTo(Reason.CHANGED_BY_ANOTHER);
        assertThat(stored(PURPOSE)).isEqualTo(SECOND);
    }

    @Test
    void aMessageRepeatsNothingOfAnUnreadableRecordOrAKey() {
        store.createRecord(PURPOSE, VersionRecord.first());
        corrupt(PURPOSE, "secret-content");

        assertThatThrownBy(() -> restore.restoreRecord(PURPOSE))
                .hasMessageContaining(PURPOSE)
                .hasMessageNotContaining("secret-content");
    }

    @Test
    void anUnknownPurposeOrAnotherTextAsVersionIsRefusedBeforeTheStoreIsAsked() {
        InMemoryKeyStore watched = new InMemoryKeyStore(clock);
        KeyRestore watching = new KeyRestore(watched, RULES);

        assertThatThrownBy(() -> watching.restore("other", "v1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> watching.restoreRecord("other")).isInstanceOf(IllegalArgumentException.class);
        for (String version : new String[] {"v0", "v01", "1", "../v1", "v1.data-rule"}) {
            assertThatThrownBy(() -> watching.restore(PURPOSE, version))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(watched.calls()).isEmpty();
    }

    /** A record at {@link #SECOND} with the keys v1 and v2. */
    private void twoKeys() {
        store.createRecord(PURPOSE, SECOND);
        store.createKey(PURPOSE, "v1", value(1), DataRule.CONVERT);
        store.createKey(PURPOSE, "v2", value(2), DataRule.CONVERT);
    }

    private static byte[] value(int fill) {
        byte[] value = new byte[32];
        Arrays.fill(value, (byte) fill);
        return value;
    }

    private Path directory() {
        return temp.resolve("store");
    }

    private VersionRecord stored(String purpose) {
        return store.readRecord(purpose).orElseThrow().parsed();
    }

    private void replace(String purpose, VersionRecord record) {
        clock.advance(Duration.ofMinutes(1));
        store.replaceRecord(purpose, record, store.readRecord(purpose).orElseThrow().etag());
    }

    private void corrupt(String purpose, String content) {
        try {
            Files.writeString(directory().resolve("keys").resolve(purpose).resolve("version"), content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void removeRecord(String purpose) {
        try {
            Files.delete(directory().resolve("keys").resolve(purpose).resolve("version"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Every file of the store with its time of writing and its content. */
    private Map<String, String> files() {
        Map<String, String> files = new TreeMap<>();
        if (Files.notExists(directory())) {
            return files;
        }
        try (Stream<Path> paths = Files.walk(directory())) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                files.put(directory().relativize(path).toString(), Files.getLastModifiedTime(path) + " "
                        + HexFormat.of().formatHex(Files.readAllBytes(path)));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return files;
    }

    private static Reason refusal(Runnable call) {
        return catchThrowableOfType(KeyRestoreException.class, call::run).reason();
    }

    /** The call is refused for the reason and the store stays as it is. */
    private void assertRefused(Runnable call, Reason reason) {
        clock.advance(Duration.ofMinutes(1));
        Map<String, String> before = files();

        assertThat(refusal(call)).isEqualTo(reason);

        assertThat(files()).isEqualTo(before);
    }
}
