package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.rotating.KeyRotation.Change;
import dev.simplecore.simplix.encryption.rotating.KeyRotationException.Reason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class KeyRotationTest {

    private static final String PURPOSE = "encryption";
    private static final String HASH = "member-hash";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration AGE = Duration.ofDays(90);
    private static final Duration DELAY = Duration.ofSeconds(60);
    private static final Map<String, DataRule> RULES = Map.of(PURPOSE, DataRule.CONVERT, HASH, DataRule.KEEP);

    @TempDir
    Path temp;

    private final SettableClock clock = new SettableClock(START);
    private FileKeyStore store;
    private KeyRotation rotation;

    @BeforeEach
    void setUp() {
        store = new FileKeyStore(temp.resolve("store"), Duration.ofDays(30), clock);
        rotation = rotation(store);
    }

    @Test
    void rotateWritesTheNextKeyAndSwitchesSixtySecondsLater() {
        firstKey(PURPOSE);

        VersionRecord record = rotation.rotate(rotation.next(PURPOSE, "v1"));

        assertThat(record).isEqualTo(new VersionRecord("v1", "v2", START.plus(DELAY)));
        assertThat(stored(PURPOSE)).isEqualTo(record);
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
        assertThat(key(PURPOSE, "v2")).hasSize(32).isNotEqualTo(key(PURPOSE, "v1")).isNotEqualTo(new byte[32]);
    }

    @Test
    void nextIsRefusedUntilTheSwitchHasPassed() {
        firstKey(PURPOSE);
        rotation.rotate(rotation.next(PURPOSE, "v1"));
        clock.set(START.plus(DELAY).minusMillis(1));

        KeyRotationException refused = catchThrowableOfType(KeyRotationException.class,
                () -> rotation.next(PURPOSE, "v2"));

        assertThat(refused.reason()).isEqualTo(Reason.SWITCH_PENDING);
        assertThat(refused.switchAt()).isEqualTo(START.plus(DELAY));
        clock.set(START.plus(DELAY));
        assertThat(rotation.next(PURPOSE, "v2")).isEqualTo(new Change(PURPOSE, "v2", "v3"));
    }

    @Test
    void anotherExpectedVersionComesBeforeAPendingSwitch() {
        firstKey(PURPOSE);
        rotation.rotate(rotation.next(PURPOSE, "v1"));

        assertRefused(() -> rotation.next(PURPOSE, "v1"), Reason.UNEXPECTED_VERSION);
    }

    @Test
    void aKeyLeftByAFailedRunIsNotUsed() {
        firstKey(PURPOSE);
        store.createKey(PURPOSE, "v2", new byte[32], DataRule.CONVERT);

        Change change = rotation.next(PURPOSE, "v1");

        assertThat(change).isEqualTo(new Change(PURPOSE, "v1", "v3"));
        assertThat(rotation.rotate(change).current()).isEqualTo("v3");
        assertThat(key(PURPOSE, "v2")).isEqualTo(new byte[32]);
    }

    @Test
    void theNumberOfALostKeyIsNotUsedAgain() {
        store.createRecord(PURPOSE, new VersionRecord("v7", "v4", START));

        assertThat(rotation.next(PURPOSE, "v4").to()).isEqualTo("v8");
    }

    @Test
    void aVersionNumberBeyondALongIsCountedOn() {
        store.createRecord(PURPOSE, new VersionRecord(null, "v99999999999999999999", null));
        store.createKey(PURPOSE, "v100", new byte[32], DataRule.CONVERT);

        assertThat(rotation.next(PURPOSE, null).to()).isEqualTo("v100000000000000000000");
    }

    @Test
    void nextWritesNothing() {
        firstKey(PURPOSE);
        KeyStore.StoredRecord before = store.readRecord(PURPOSE).orElseThrow();
        clock.advance(Duration.ofDays(1));

        rotation.next(PURPOSE, "v1");

        assertThat(store.readRecord(PURPOSE)).contains(before);
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1");
    }

    @Test
    void aRecordChangedInItsPreviousAloneIsWrittenAgain() {
        firstKey(PURPOSE);
        rotation.rotate(rotation.next(PURPOSE, "v1"));
        clock.advance(DELAY);
        Change change = rotation.next(PURPOSE, "v2");
        clearPrevious(PURPOSE);

        VersionRecord record = rotation.rotate(change);

        assertThat(record).isEqualTo(new VersionRecord("v2", "v3", START.plus(DELAY).plus(DELAY)));
        assertThat(stored(PURPOSE)).isEqualTo(record);
    }

    @Test
    void aPreviousClearedDuringTheWriteIsWrittenAgainWithANewSwitch() {
        firstKey(PURPOSE);
        rotation.rotate(rotation.next(PURPOSE, "v1"));
        clock.advance(DELAY);
        Change change = rotation.next(PURPOSE, "v2");
        WrappingStore wrapping = new WrappingStore(store) {
            private boolean cleared;

            @Override
            public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
                if (!cleared) {
                    cleared = true;
                    clearPrevious(purpose);
                    clock.advance(Duration.ofSeconds(5));
                }
                return super.replaceRecord(purpose, record, etag);
            }
        };

        VersionRecord record = rotation(wrapping).rotate(change);

        assertThat(record).isEqualTo(
                new VersionRecord("v2", "v3", START.plus(DELAY).plusSeconds(5).plus(DELAY)));
        assertThat(stored(PURPOSE)).isEqualTo(record);
    }

    @Test
    void aWriteWhoseAnswerWasLostSucceeds() {
        firstKey(PURPOSE);
        WrappingStore wrapping = new WrappingStore(store) {
            @Override
            public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
                assertThat(super.replaceRecord(purpose, record, etag)).isTrue();
                clock.advance(Duration.ofSeconds(5));
                return false;
            }
        };

        VersionRecord record = rotation(wrapping).rotate(rotation.next(PURPOSE, "v1"));

        assertThat(record).isEqualTo(new VersionRecord("v1", "v2", START.plus(DELAY)));
        assertThat(stored(PURPOSE)).isEqualTo(record);
    }

    @Test
    void aRotationThatStoppedBeforeItPublishedGoesOnWithTheNextChange() {
        firstKey(PURPOSE);
        Change change = rotation.next(PURPOSE, "v1");
        WrappingStore failing = new WrappingStore(store) {
            @Override
            public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
                throw new KeyStoreException("No answer");
            }
        };
        assertThatThrownBy(() -> rotation(failing).rotate(change)).isInstanceOf(KeyStoreException.class);

        // The key is there, and nobody else has rotated
        assertThatThrownBy(() -> rotation.rotate(change))
                .isInstanceOfSatisfying(KeyRotationException.class,
                        refused -> assertThat(refused.reason()).isEqualTo(Reason.CHANGED_BY_ANOTHER))
                .hasMessageContaining("'encryption'")
                .hasMessageContaining("v2")
                .hasMessageContaining("stopped before")
                .hasMessageContaining("next change");
        assertThat(stored(PURPOSE)).isEqualTo(VersionRecord.first());

        Change next = rotation.next(PURPOSE, null);
        assertThat(next).isEqualTo(new Change(PURPOSE, "v1", "v3"));
        assertThat(rotation.rotate(next)).isEqualTo(new VersionRecord("v1", "v3", START.plus(DELAY)));
        assertThat(stored(PURPOSE).current()).isEqualTo("v3");
    }

    @Test
    void aRecordWithAnotherCurrentAfterTheWriteIsLeftAlone() {
        firstKey(PURPOSE);
        Change change = rotation.next(PURPOSE, "v1");
        VersionRecord other = new VersionRecord("v1", "v9", START);
        WrappingStore wrapping = new WrappingStore(store) {
            @Override
            public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
                super.replaceRecord(purpose, other, etag);
                return super.replaceRecord(purpose, record, etag);
            }
        };

        assertRefused(() -> rotation(wrapping).rotate(change), Reason.CHANGED_BY_ANOTHER);
        assertThat(stored(PURPOSE)).isEqualTo(other);
    }

    @Test
    void aStaleChangeCreatesNoKey() {
        firstKey(PURPOSE);
        Change change = rotation.next(PURPOSE, "v1");
        store.replaceRecord(PURPOSE, new VersionRecord("v1", "v3", START),
                store.readRecord(PURPOSE).orElseThrow().etag());

        assertRefused(() -> rotation.rotate(change), Reason.CHANGED_BY_ANOTHER);
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1");
    }

    @Test
    void aKeyThatReadsBackDifferentlyIsNotPublished() {
        firstKey(PURPOSE);
        WrappingStore wrapping = new WrappingStore(store) {
            @Override
            public Optional<StoredKey> readKey(String purpose, String version) {
                return super.readKey(purpose, version)
                        .map(key -> new StoredKey(new byte[32], key.createdAt()));
            }
        };

        assertRefused(() -> rotation(wrapping).rotate(rotation.next(PURPOSE, "v1")), Reason.READ_BACK_DIFFERS);
        assertThat(stored(PURPOSE)).isEqualTo(VersionRecord.first());
    }

    @Test
    void twoRotationsAtOnceGiveOneNewVersion() throws Exception {
        firstKey(PURPOSE);
        Change change = rotation.next(PURPOSE, "v1");
        // Both have read the record before either makes its key
        CyclicBarrier both = new CyclicBarrier(2);
        WrappingStore wrapping = new WrappingStore(store) {
            @Override
            public boolean createKey(String purpose, String version, byte[] value, DataRule rule) {
                try {
                    both.await(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return super.createKey(purpose, version, value, rule);
            }
        };
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            List<Future<Object>> results = threads.invokeAll(List.of(
                    () -> outcome(rotation(wrapping), change),
                    () -> outcome(rotation(wrapping), change)));

            assertThat(List.of(results.get(0).get(), results.get(1).get())).containsExactlyInAnyOrder(
                    new VersionRecord("v1", "v2", START.plus(DELAY)), Reason.CHANGED_BY_ANOTHER);
        } finally {
            threads.shutdownNow();
        }
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
        assertThat(stored(PURPOSE).current()).isEqualTo("v2");
    }

    @Test
    void dueUsesTheAgeOfTheCurrentKey() {
        firstKey(PURPOSE);

        clock.set(START.plus(Duration.ofDays(89)));
        assertThat(rotation.due(PURPOSE)).isEmpty();
        clock.set(START.plus(AGE).minusMillis(1));
        assertThat(rotation.due(PURPOSE)).isEmpty();
        clock.set(START.plus(AGE));
        assertThat(rotation.due(PURPOSE)).contains(new Change(PURPOSE, "v1", "v2"));
    }

    @Test
    void nothingIsDueWhileTheStoreHoldsNoKeyForCurrent() {
        store.createRecord(PURPOSE, VersionRecord.first());
        clock.advance(AGE);

        assertThat(rotation.due(PURPOSE)).isEmpty();
    }

    @Test
    void anotherExpectedVersionIsRefused() {
        store.createRecord(PURPOSE, new VersionRecord(null, "v3", null));

        assertThatThrownBy(() -> rotation.next(PURPOSE, "v2"))
                .isInstanceOfSatisfying(KeyRotationException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.UNEXPECTED_VERSION))
                .hasMessageContaining(PURPOSE)
                .hasMessageContaining("v3");
    }

    @Test
    void noExpectationRotatesWhateverIsCurrent() {
        store.createRecord(PURPOSE, new VersionRecord(null, "v3", null));

        assertThat(rotation.next(PURPOSE, null)).isEqualTo(new Change(PURPOSE, "v3", "v4"));
    }

    @Test
    void theNewKeyCarriesTheTagOfItsRule() {
        firstKey(PURPOSE);
        firstKey(HASH);

        rotation.rotate(rotation.next(PURPOSE, null));
        rotation.rotate(rotation.next(HASH, null));

        assertThat(store.readRuleTag(PURPOSE, "v2")).contains("convert");
        assertThat(store.readRuleTag(HASH, "v2")).contains("keep");
    }

    @Test
    void aStoreWithoutARecordIsRefused() {
        assertRefused(() -> rotation.next(PURPOSE, null), Reason.NO_RECORD);
        assertRefused(() -> rotation.due(PURPOSE), Reason.NO_RECORD);

        assertThat(store.readRecord(PURPOSE)).isEmpty();
        assertThat(store.listVersions(PURPOSE)).isEmpty();
    }

    @Test
    void aPurposeWithoutADataRuleIsRefused() {
        firstKey("unknown");

        for (Runnable call : List.<Runnable>of(
                () -> rotation.due("unknown"),
                () -> rotation.next("unknown", null),
                () -> rotation.rotate(new Change("unknown", "v1", "v2")))) {
            assertThatThrownBy(call::run)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("unknown");
        }
        assertThat(store.listVersions("unknown")).containsExactly("v1");
    }

    private KeyRotation rotation(KeyStore keyStore) {
        return new KeyRotation(keyStore, RULES, KeyTimings.defaults(), AGE, clock, new SecureRandom());
    }

    private void firstKey(String purpose) {
        byte[] value = new byte[32];
        value[0] = 1;
        store.createKey(purpose, "v1", value, DataRule.CONVERT);
        store.createRecord(purpose, VersionRecord.first());
    }

    private void clearPrevious(String purpose) {
        KeyStore.StoredRecord read = store.readRecord(purpose).orElseThrow();
        VersionRecord record = read.parsed();
        assertThat(store.replaceRecord(purpose,
                new VersionRecord(null, record.current(), record.switchAt()), read.etag())).isTrue();
    }

    private VersionRecord stored(String purpose) {
        return store.readRecord(purpose).orElseThrow().parsed();
    }

    private byte[] key(String purpose, String version) {
        return store.readKey(purpose, version).orElseThrow().value();
    }

    private static Object outcome(KeyRotation rotation, Change change) {
        try {
            return rotation.rotate(change);
        } catch (KeyRotationException e) {
            return e.reason();
        }
    }

    private static void assertRefused(Runnable call, Reason reason) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(KeyRotationException.class,
                e -> assertThat(e.reason()).isEqualTo(reason));
    }

    /** Passes every call on, for a test to change one of them. */
    private static class WrappingStore implements KeyStore {

        private final KeyStore target;

        WrappingStore(KeyStore target) {
            this.target = target;
        }

        @Override
        public void verify() {
            target.verify();
        }

        @Override
        public Optional<StoredRecord> readRecord(String purpose) {
            return target.readRecord(purpose);
        }

        @Override
        public boolean createRecord(String purpose, VersionRecord record) {
            return target.createRecord(purpose, record);
        }

        @Override
        public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
            return target.replaceRecord(purpose, record, etag);
        }

        @Override
        public List<String> listVersions(String purpose) {
            return target.listVersions(purpose);
        }

        @Override
        public Optional<StoredKey> readKey(String purpose, String version) {
            return target.readKey(purpose, version);
        }

        @Override
        public boolean createKey(String purpose, String version, byte[] value, DataRule rule) {
            return target.createKey(purpose, version, value, rule);
        }

        @Override
        public Optional<String> readRuleTag(String purpose, String version) {
            return target.readRuleTag(purpose, version);
        }

        @Override
        public void deleteKey(String purpose, String version) {
            target.deleteKey(purpose, version);
        }

        @Override
        public List<byte[]> retainedValues(String purpose, String version) {
            return target.retainedValues(purpose, version);
        }

        @Override
        public List<String> retainedRecords(String purpose) {
            return target.retainedRecords(purpose);
        }
    }
}
