package dev.simplecore.simplix.encryption.rotating;

import org.assertj.core.api.AbstractThrowableAssert;
import org.assertj.core.util.Throwables;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class KeyBootstrapTest {

    private static final String PURPOSE = "encryption";
    private static final String HASH = "member-hash";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant SWITCH = START.plusSeconds(60);
    private static final Map<String, DataRule> RULES = Map.of(PURPOSE, DataRule.CONVERT, HASH, DataRule.KEEP);
    private static final String ROW = "Failing row contains (17, somebody@example.com, null)";
    private static final String ALLOW_MISSING = "simplix.encryption.rotating.allow-missing";
    private static final String SETTING = ALLOW_MISSING + "=";

    private final SettableClock clock = new SettableClock(START);
    private final InMemoryKeyStore store = new InMemoryKeyStore(clock);
    private final List<KeyUsage> usages = new ArrayList<>();
    private final List<KeyEvent> events = new CopyOnWriteArrayList<>();

    @Test
    void emptyStoreAndNoRowsCreatesV1() {
        usage("member", PURPOSE, Map.of());

        bootstrap(store).ensureFirstKey(PURPOSE);
        bootstrap(store).ensureFirstKey(HASH);

        assertThat(record(PURPOSE)).isEqualTo(VersionRecord.first());
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1");
        assertThat(store.readKey(PURPOSE, "v1").orElseThrow().value()).hasSize(32).isNotEqualTo(new byte[32]);
        assertThat(store.readRuleTag(PURPOSE, "v1")).contains("convert");
        assertThat(store.readRuleTag(HASH, "v1")).contains("keep");
        assertThat(events).isEmpty();
    }

    @Test
    void theMakingOfAFirstKeyIsLogged(CapturedOutput output) {
        keys(HASH, "v1");

        bootstrap(store).ensureFirstKey(PURPOSE);
        bootstrap(store).ensureFirstKey(PURPOSE);
        // Only the record of this one is missing
        bootstrap(store).ensureFirstKey(HASH);

        assertThat(output.getAll().lines().filter(line -> line.contains("first key"))).singleElement()
                // Without a usage nobody knows whether rows name a key
                .satisfies(line -> assertThat(line).contains("INFO").contains("'encryption'").contains("v1")
                        .contains("no registered KeyUsage counts a row"));
    }

    @Test
    void v1WithoutARecordIsCompleted() {
        keys(PURPOSE, "v1");

        bootstrap(store).ensureFirstKey(PURPOSE);

        assertThat(record(PURPOSE)).isEqualTo(VersionRecord.first());
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1");
        assertThat(store.readKey(PURPOSE, "v1").orElseThrow().value()).isEqualTo(new byte[32]);
    }

    @Test
    void emptyStoreWithRowsIsRefusedAndCreatesNothing() {
        usage("member", PURPOSE, Map.of("v1", 2L));
        usage("staff", PURPOSE, Map.of("v1", 1L, "v2", 4L));

        assertThatThrownBy(() -> bootstrap(store).ensureFirstKey(PURPOSE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(PURPOSE)
                .hasMessageContaining("v1 (3 rows)")
                .hasMessageContaining("v2 (4 rows)")
                .satisfies(refused -> assertThat(refused.getMessage()).containsSubsequence("recovery time",
                        "KeyRestore.restore", "KeyRestore.restoreRecord", "bucket or directory",
                        "stays unreadable", SETTING + "encryption:v1,encryption:v2"));

        assertThat(store.readRecord(PURPOSE)).isEmpty();
        assertThat(store.listVersions(PURPOSE)).isEmpty();
    }

    @Test
    void v2WithoutARecordIsRefused() {
        keys(PURPOSE, "v1", "v2");

        assertThatThrownBy(() -> bootstrap(store).ensureFirstKey(PURPOSE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(PURPOSE)
                .hasMessageContaining("v1, v2")
                .satisfies(refused -> assertThat(refused.getMessage()).containsSubsequence(
                        "Restore the version record", "KeyRestore.restoreRecord", "bucket or directory"));

        assertThat(store.readRecord(PURPOSE)).isEmpty();
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
    }

    @Test
    void v1WithRowsAndNoRecordIsRefused() {
        keys(PURPOSE, "v1");
        usage("member", PURPOSE, Map.of("v1", 2L));

        assertThatThrownBy(() -> bootstrap(store).ensureFirstKey(PURPOSE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Restore the version record");

        assertThat(store.readRecord(PURPOSE)).isEmpty();
    }

    @Test
    void anExistingRecordIsLeftAlone() {
        store.writeRawRecord(PURPOSE, "not a record");
        store.writeRecord(HASH, new VersionRecord("v1", "v2", SWITCH));
        usages.add(new Usage("member", PURPOSE) {
            @Override
            public Map<String, Long> countByVersion() {
                throw new AssertionError("Rows need no count");
            }
        });

        bootstrap(store).ensureFirstKey(PURPOSE);
        bootstrap(store).ensureFirstKey(HASH);

        assertThat(store.readRecord(PURPOSE).orElseThrow().json()).isEqualTo("not a record");
        assertThat(record(HASH)).isEqualTo(new VersionRecord("v1", "v2", SWITCH));
        assertThat(store.listVersions(PURPOSE)).isEmpty();
        assertThat(store.listVersions(HASH)).isEmpty();
    }

    @Test
    void twoServersAtOnceCreateOneKey() throws Exception {
        // Both have found the store empty before either makes its key
        CyclicBarrier both = new CyclicBarrier(2);
        InMemoryKeyStore shared = new InMemoryKeyStore(clock) {
            @Override
            public boolean createKey(String purpose, String version, byte[] value, DataRule rule) {
                await(both);
                return super.createKey(purpose, version, value, rule);
            }
        };
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            List<Future<Object>> results = threads.invokeAll(List.of(
                    Executors.callable(() -> bootstrap(shared).ensureFirstKey(PURPOSE)),
                    Executors.callable(() -> bootstrap(shared).ensureFirstKey(PURPOSE))));
            for (Future<Object> result : results) {
                result.get();
            }
        } finally {
            threads.shutdownNow();
        }

        assertThat(shared.listVersions(PURPOSE)).containsExactly("v1");
        assertThat(shared.readRecord(PURPOSE).orElseThrow().parsed()).isEqualTo(VersionRecord.first());
    }

    @Test
    void rowsWrittenByAnotherServerMeanwhileAreNoLostStore() {
        usages.add(new Usage("member", PURPOSE) {
            @Override
            public Map<String, Long> countByVersion() {
                // The other server makes the key and the record and writes a row
                keys(PURPOSE, "v1");
                store.createRecord(PURPOSE, VersionRecord.first());
                return Map.of("v1", 1L);
            }
        });

        bootstrap(store).ensureFirstKey(PURPOSE);

        assertThat(record(PURPOSE)).isEqualTo(VersionRecord.first());
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1");
    }

    @Test
    void aFirstKeyThatReadsBackDifferentlyIsNotNamedByARecord() {
        InMemoryKeyStore garbling = new InMemoryKeyStore(clock) {
            @Override
            public Optional<StoredKey> readKey(String purpose, String version) {
                return super.readKey(purpose, version).map(key -> new StoredKey(new byte[32], key.createdAt()));
            }
        };

        assertThatThrownBy(() -> bootstrap(garbling).ensureFirstKey(PURPOSE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("read back");

        assertThat(garbling.readRecord(PURPOSE)).isEmpty();
    }

    @Test
    void aRowNamingAMissingVersionRefusesTheStart() {
        keys(PURPOSE, "v1");
        usage("member", PURPOSE, Map.of("v1", 5L, "v3", 2L));
        usage("staff", PURPOSE, Map.of("v3", 1L));
        usage("card", HASH, Map.of("v2", 1L));

        assertThat(bootstrap(store).missingVersions())
                .isEqualTo(Map.of(PURPOSE, Map.of("v3", 3L), HASH, Map.of("v2", 1L)));
        assertThat(events).isEmpty();
        assertThatThrownBy(() -> bootstrap(store).requireUsedVersions())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'encryption' version v3 (3 rows")
                .hasMessageContaining(SETTING + "encryption:v3")
                .hasMessageContaining("'member-hash' version v2 (1 rows")
                .hasMessageContaining(SETTING + "member-hash:v2")
                .satisfies(refused -> assertThat(refused.getMessage()).containsSubsequence("recovery time",
                        "KeyRestore.restore", "bucket or directory", "stays unreadable", SETTING));
        assertThat(events).containsExactlyInAnyOrder(missing(PURPOSE, "v3", false), missing(HASH, "v2", false));
    }

    @Test
    void theRowsAreCountedBeforeTheStoreIsListed() {
        keys(PURPOSE, "v1");
        usages.add(new Usage("member", PURPOSE) {
            @Override
            public Map<String, Long> countByVersion() {
                // Another server rotates and writes a row
                keys(PURPOSE, "v2");
                return Map.of("v2", 1L);
            }
        });

        bootstrap(store).requireUsedVersions();

        assertThat(events).isEmpty();
    }

    @Test
    void aFailingCountRefusesTheStart() {
        usages.add(new Usage("member", PURPOSE) {
            @Override
            public Map<String, Long> countByVersion() {
                throw new IllegalStateException("The table cannot be read");
            }
        });

        assertThatThrownBy(() -> bootstrap(store).requireUsedVersions()).hasMessage("The table cannot be read");
        assertThatThrownBy(() -> bootstrap(store).ensureFirstKey(PURPOSE))
                .hasMessage("The table cannot be read");
        assertThat(store.listVersions(PURPOSE)).isEmpty();
    }

    @Test
    void aUsageOfAPurposeWithoutADataRuleIsRefused() {
        usage("member", "unknown", Map.of());

        assertThatThrownBy(() -> bootstrap(store).requireUsedVersions())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("member")
                .hasMessageContaining("unknown");
    }

    @Test
    void anAllowedMissingVersionStartsAndIsReported() {
        keys(PURPOSE, "v1");
        usage("member", PURPOSE, Map.of("v1", 5L, "v3", 2L));

        bootstrap(store, Map.of(PURPOSE, Set.of("v3"))).requireUsedVersions();

        assertThat(events).containsExactly(missing(PURPOSE, "v3", true));
    }

    @Test
    void allowingV3StillRefusesV4() {
        keys(PURPOSE, "v1");
        usage("member", PURPOSE, Map.of("v3", 2L, "v4", 1L));

        assertThatThrownBy(() -> bootstrap(store, Map.of(PURPOSE, Set.of("v3"))).requireUsedVersions())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(SETTING + "encryption:v4")
                .hasMessageNotContaining("v3");

        assertThat(events).containsExactly(missing(PURPOSE, "v3", true), missing(PURPOSE, "v4", false));
    }

    @Test
    void aMissingCurrentGetsTheNextNumberAboveAllRows() {
        keys(PURPOSE, "v1");
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", START));
        usage("member", PURPOSE, Map.of("v5", 1L, "v99x", 1L));

        Optional<Instant> wait = bootstrap(store, Map.of(PURPOSE, Set.of("v2"))).replaceMissingCurrent(PURPOSE);

        assertThat(wait).contains(SWITCH);
        assertThat(record(PURPOSE)).isEqualTo(new VersionRecord("v2", "v6", SWITCH));
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v6");
        assertThat(store.readKey(PURPOSE, "v6").orElseThrow().value()).hasSize(32).isNotEqualTo(new byte[32]);
        assertThat(store.readRuleTag(PURPOSE, "v6")).contains("convert");
        assertThat(events).containsExactly(replaced("v6"));
    }

    @Test
    void aSecondServerWaitsForTheKeyTheFirstOneMade() {
        keys(PURPOSE, "v1", "v6");
        store.writeRecord(PURPOSE, new VersionRecord("v2", "v6", SWITCH));
        KeyBootstrap second = bootstrap(store, Map.of(PURPOSE, Set.of("v2")));
        clock.advance(Duration.ofSeconds(20));

        assertThat(second.replaceMissingCurrent(PURPOSE)).contains(SWITCH);

        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v6");
        assertThat(record(PURPOSE)).isEqualTo(new VersionRecord("v2", "v6", SWITCH));
        assertThat(events).isEmpty();
        clock.set(SWITCH);
        assertThat(second.replaceMissingCurrent(PURPOSE)).isEmpty();
    }

    @Test
    void aHeldCurrentIsNotReplaced() {
        keys(PURPOSE, "v1", "v2");
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", SWITCH));

        // A switch of a rotation, also of one whose old version is allowed to be missing
        assertThat(bootstrap(store, Map.of(PURPOSE, Set.of("v1", "v2"))).replaceMissingCurrent(PURPOSE)).isEmpty();

        assertThat(record(PURPOSE)).isEqualTo(new VersionRecord("v1", "v2", SWITCH));
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
        assertThat(events).isEmpty();
    }

    @Test
    void aMissingCurrentThatIsNotAllowedIsNotReplaced() {
        keys(PURPOSE, "v1");
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", START));

        assertThat(bootstrap(store, Map.of(PURPOSE, Set.of("v3"), HASH, Set.of("v2")))
                .replaceMissingCurrent(PURPOSE)).isEmpty();

        assertThat(record(PURPOSE)).isEqualTo(new VersionRecord("v1", "v2", START));
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1");
        assertThat(events).isEmpty();
    }

    @Test
    void twoServersForcedAtOnceMakeOneNewCurrent() throws Exception {
        // Each has its key before either publishes
        CyclicBarrier both = new CyclicBarrier(2);
        InMemoryKeyStore shared = new InMemoryKeyStore(clock) {
            @Override
            public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
                await(both);
                return super.replaceRecord(purpose, record, etag);
            }
        };
        shared.writeRecord(PURPOSE, VersionRecord.first());
        Map<String, Set<String>> allowed = Map.of(PURPOSE, Set.of("v1"));
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            List<Future<Optional<Instant>>> results = threads.invokeAll(List.of(
                    () -> bootstrap(shared, allowed).replaceMissingCurrent(PURPOSE),
                    () -> bootstrap(shared, allowed).replaceMissingCurrent(PURPOSE)));

            assertThat(results.get(0).get()).contains(SWITCH);
            assertThat(results.get(1).get()).contains(SWITCH);
        } finally {
            threads.shutdownNow();
        }
        VersionRecord record = shared.readRecord(PURPOSE).orElseThrow().parsed();
        assertThat(record.previous()).isEqualTo("v1");
        assertThat(shared.listVersions(PURPOSE)).contains(record.current());
        assertThat(events).containsExactly(replaced(record.current()));
    }

    @Test
    void aReplacementWhoseAnswerWasLostIsReportedOnce() {
        InMemoryKeyStore silent = new InMemoryKeyStore(clock) {
            @Override
            public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
                super.replaceRecord(purpose, record, etag);
                clock.advance(Duration.ofSeconds(5));
                return false;
            }
        };
        silent.writeRecord(PURPOSE, VersionRecord.first());

        assertThat(bootstrap(silent, Map.of(PURPOSE, Set.of("v1"))).replaceMissingCurrent(PURPOSE))
                .contains(SWITCH);

        assertThat(silent.listVersions(PURPOSE)).containsExactly("v2");
        assertThat(events).containsExactly(replaced("v2"));
    }

    @Test
    void aStoreLostWholeStartsWhenEveryVersionIsAllowed() {
        usage("member", PURPOSE, Map.of("v1", 2L, "v3", 1L));
        KeyBootstrap bootstrap = bootstrap(store, Map.of(PURPOSE, Set.of("v1", "v3")));

        bootstrap.ensureFirstKey(PURPOSE);

        assertThat(store.readRecord(PURPOSE)).isEmpty();
        assertThat(store.listVersions(PURPOSE)).isEmpty();
        bootstrap.requireUsedVersions();
        assertThat(events).containsExactly(missing(PURPOSE, "v1", true), missing(PURPOSE, "v3", true));
        events.clear();

        assertThat(bootstrap.replaceMissingCurrent(PURPOSE)).contains(SWITCH);

        assertThat(record(PURPOSE)).isEqualTo(new VersionRecord("v3", "v4", SWITCH));
        assertThat(store.listVersions(PURPOSE)).containsExactly("v4");
        assertThat(store.readKey(PURPOSE, "v4").orElseThrow().value()).hasSize(32).isNotEqualTo(new byte[32]);
        assertThat(store.readRuleTag(PURPOSE, "v4")).contains("convert");
        assertThat(events).containsExactly(replaced("v4"));
    }

    @Test
    void aStoreLostWholeIsRefusedWhenOneVersionIsNotAllowed() {
        usage("member", PURPOSE, Map.of("v1", 2L, "v3", 1L));
        KeyBootstrap bootstrap = bootstrap(store, Map.of(PURPOSE, Set.of("v3")));

        assertThatThrownBy(() -> bootstrap.ensureFirstKey(PURPOSE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("v1 (2 rows)")
                .hasMessageContaining("v3 (1 rows)")
                .hasMessageContaining("bucket or directory")
                .hasMessageContaining(SETTING + "encryption:v1,encryption:v3");
        assertThat(bootstrap.replaceMissingCurrent(PURPOSE)).isEmpty();

        assertThat(store.readRecord(PURPOSE)).isEmpty();
        assertThat(store.listVersions(PURPOSE)).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void noKeyIsMadeWithoutARecordUnlessTheStoreIsLostWhole() {
        Map<String, Set<String>> allowed = Map.of(PURPOSE, Set.of("v1"), HASH, Set.of("v1"));
        // Nothing names a key: the first key is what is due
        assertThat(bootstrap(store, allowed).replaceMissingCurrent(PURPOSE)).isEmpty();
        // A key is there without a record: the record can be restored
        keys(HASH, "v2");
        usage("card", HASH, Map.of("v1", 1L));
        assertThatThrownBy(() -> bootstrap(store, allowed).ensureFirstKey(HASH))
                .hasMessageContaining("Restore the version record");
        assertThatThrownBy(() -> bootstrap(store, allowed).replaceMissingCurrent(HASH))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Restore the version record");

        assertThat(store.readRecord(PURPOSE)).isEmpty();
        assertThat(store.listVersions(PURPOSE)).isEmpty();
        assertThat(store.readRecord(HASH)).isEmpty();
        assertThat(store.listVersions(HASH)).containsExactly("v2");
    }

    @Test
    void twoServersForcedAtOnceAfterALostStoreMakeOneRecord() throws Exception {
        // Both have found the store empty before either makes its key
        CountDownLatch both = new CountDownLatch(2);
        InMemoryKeyStore shared = new InMemoryKeyStore(clock) {
            @Override
            public boolean createKey(String purpose, String version, byte[] value, DataRule rule) {
                both.countDown();
                await(both);
                return super.createKey(purpose, version, value, rule);
            }
        };
        usage("member", PURPOSE, Map.of("v3", 1L));
        Map<String, Set<String>> allowed = Map.of(PURPOSE, Set.of("v3"));
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            List<Future<Optional<Instant>>> results = threads.invokeAll(List.of(
                    () -> bootstrap(shared, allowed).replaceMissingCurrent(PURPOSE),
                    () -> bootstrap(shared, allowed).replaceMissingCurrent(PURPOSE)));

            assertThat(results.get(0).get()).contains(SWITCH);
            assertThat(results.get(1).get()).contains(SWITCH);
        } finally {
            threads.shutdownNow();
        }
        VersionRecord record = shared.readRecord(PURPOSE).orElseThrow().parsed();
        assertThat(record.previous()).isEqualTo("v3");
        assertThat(shared.listVersions(PURPOSE)).contains(record.current());
        assertThat(events).containsExactly(replaced(record.current()));
    }

    @Test
    void aNameTakenBeforeTheRecordIsThereIsPassedOver() {
        InMemoryKeyStore contested = new InMemoryKeyStore(clock) {
            private boolean taken;

            @Override
            public boolean createKey(String purpose, String version, byte[] value, DataRule rule) {
                if (!taken) {
                    // Another server has made its key and not yet written the record
                    taken = true;
                    super.createKey(purpose, version, new byte[32], rule);
                }
                return super.createKey(purpose, version, value, rule);
            }
        };
        usage("member", PURPOSE, Map.of("v3", 1L));

        assertThat(bootstrap(contested, Map.of(PURPOSE, Set.of("v3"))).replaceMissingCurrent(PURPOSE))
                .contains(SWITCH);

        assertThat(contested.readRecord(PURPOSE).orElseThrow().parsed())
                .isEqualTo(new VersionRecord("v3", "v5", SWITCH));
        assertThat(events).containsExactly(replaced("v5"));
    }

    @Test
    void aServerWaitsForARecordPublishedWhileItCounted() {
        usages.add(new Usage("member", PURPOSE) {
            @Override
            public Map<String, Long> countByVersion() {
                // The other server of a forced start makes its key and writes the record
                keys(PURPOSE, "v4");
                store.createRecord(PURPOSE, new VersionRecord("v3", "v4", SWITCH));
                return Map.of("v3", 1L);
            }
        });

        assertThat(bootstrap(store, Map.of(PURPOSE, Set.of("v3"))).replaceMissingCurrent(PURPOSE))
                .contains(SWITCH);

        assertThat(store.listVersions(PURPOSE)).containsExactly("v4");
        assertThat(events).isEmpty();
    }

    @Test
    void aLostReplaceIsRepeatedWithTheSameKey() {
        InMemoryKeyStore refusing = new InMemoryKeyStore(clock) {
            private boolean refused;

            @Override
            public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
                if (!refused) {
                    refused = true;
                    return false;
                }
                return super.replaceRecord(purpose, record, etag);
            }
        };
        refusing.writeRecord(PURPOSE, VersionRecord.first());
        AtomicInteger counts = new AtomicInteger();
        usages.add(new Usage("member", PURPOSE) {
            @Override
            public Map<String, Long> countByVersion() {
                counts.incrementAndGet();
                return Map.of("v1", 1L);
            }
        });

        assertThat(bootstrap(refusing, Map.of(PURPOSE, Set.of("v1"))).replaceMissingCurrent(PURPOSE))
                .contains(SWITCH);

        assertThat(refusing.listVersions(PURPOSE)).containsExactly("v2");
        assertThat(refusing.readRecord(PURPOSE).orElseThrow().parsed())
                .isEqualTo(new VersionRecord("v1", "v2", SWITCH));
        assertThat(counts).hasValue(1);
        assertThat(events).containsExactly(replaced("v2"));
    }

    @Test
    void aRecordThatCouldNotBeCreatedIsWrittenWithTheSameKey() {
        InMemoryKeyStore underWay = new InMemoryKeyStore(clock) {
            private boolean refused;

            @Override
            public boolean createRecord(String purpose, VersionRecord record) {
                if (!refused) {
                    // Another write is under way and leaves nothing
                    refused = true;
                    return false;
                }
                return super.createRecord(purpose, record);
            }
        };
        usage("member", PURPOSE, Map.of("v3", 1L));

        assertThat(bootstrap(underWay, Map.of(PURPOSE, Set.of("v3"))).replaceMissingCurrent(PURPOSE))
                .contains(SWITCH);

        assertThat(underWay.listVersions(PURPOSE)).containsExactly("v4");
        assertThat(underWay.readRecord(PURPOSE).orElseThrow().parsed())
                .isEqualTo(new VersionRecord("v3", "v4", SWITCH));
        assertThat(events).containsExactly(replaced("v4"));
    }

    @Test
    void rowsWithoutAVersionAreInvalid() {
        keys(PURPOSE, "v1");
        Map<String, Long> rows = new HashMap<>();
        rows.put(null, 2L);
        rows.put("none", 1L);
        usage("member", PURPOSE, rows);

        assertThat(bootstrap(store).missingVersions()).isEqualTo(Map.of(PURPOSE, Map.of("invalid", 3L)));
    }

    @Test
    void aVersionTextThatIsNoVersionIsNeverRepeated() {
        usage("member", PURPOSE, Map.of("kim@example.com", 2L, "010-1234-5678", 1L));
        KeyBootstrap bootstrap = bootstrap(store, Map.of(PURPOSE, Set.of("invalid", "kim@example.com")));

        assertThat(bootstrap.missingVersions()).isEqualTo(Map.of(PURPOSE, Map.of("invalid", 3L)));
        assertThatThrownBy(bootstrap::requireUsedVersions)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version invalid (3 rows")
                .hasMessageNotContaining("kim")
                .hasMessageNotContaining("010")
                .hasMessageNotContaining(SETTING + "encryption:invalid");
        assertThat(events).containsExactly(missing(PURPOSE, "invalid", false));
        assertThatThrownBy(() -> bootstrap.ensureFirstKey(PURPOSE))
                .hasMessageContaining("invalid (3 rows)")
                .hasMessageNotContaining("kim")
                .hasMessageNotContaining("010")
                .hasMessageNotContaining("encryption:invalid");
        assertThat(bootstrap.replaceMissingCurrent(PURPOSE)).isEmpty();
        assertThat(store.listVersions(PURPOSE)).isEmpty();
    }

    @Test
    void theStartMakesTheFirstKeysAndPollsThem() {
        usage("member", PURPOSE, Map.of());
        try (KeyRing ring = ring(Map.of())) {
            bootstrap(store).start(ring);

            assertThat(ring.current(PURPOSE).version()).isEqualTo("v1");
            assertThat(ring.current(HASH).version()).isEqualTo("v1");
        }
    }

    @Test
    void aPurposeWithoutAUsageIsWarnedOfOnceAStart(CapturedOutput output) {
        usage("member", PURPOSE, Map.of());
        try (KeyRing ring = ring(Map.of())) {
            bootstrap(store).start(ring);
        }

        assertThat(output.getAll().lines().filter(line -> line.contains("No KeyUsage is registered")))
                .singleElement()
                .satisfies(line -> assertThat(line).contains("WARN").contains("'member-hash'"));
    }

    @Test
    void theStartIsRefusedWhileAPurposeHasNoKeyToWriteWith() {
        keys(PURPOSE, "v1");
        // No row names v2, so the check of the rows finds nothing
        store.writeRecord(PURPOSE, new VersionRecord(null, "v2", null));
        keys(HASH, "v1");
        store.writeRecord(HASH, VersionRecord.first());
        store.fail("readKey member-hash v1", new KeyStoreException("The store is unreachable"));

        try (KeyRing ring = ring(Map.of())) {
            assertThatThrownBy(() -> bootstrap(store).start(ring))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("purpose 'encryption': the key v2 is not in the key store")
                    .hasMessageContaining("Restore")
                    .hasMessageContaining(addToTheSetting("encryption:v2"))
                    .hasMessageContaining("purpose 'member-hash': the last poll of the key store failed")
                    .hasMessageNotContaining("member-hash:");
        }
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1");
        // Of the other purpose nobody knows what is missing
        assertThat(events).containsExactly(missing(PURPOSE, "v2", false));
    }

    @Test
    void everyCurrentKeyThatIsLostIsReportedBeforeTheStartIsRefused() {
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", START));
        // The servers write with the previous version until the switch
        keys(HASH, "v4");
        store.writeRecord(HASH, new VersionRecord("v3", "v4", SWITCH));

        assertRefused(Map.of(), "the key v2 is not in the key store", "the key v3 is not in the key store");

        assertThat(events).containsExactlyInAnyOrder(missing(PURPOSE, "v2", false), missing(HASH, "v3", false));
    }

    @Test
    void aStoreLostWholeIsReportedForEveryPurposeBeforeTheStartIsRefused() {
        usage("member", PURPOSE, Map.of("v1", 2L, "v2", 1L));
        usage("card", HASH, Map.of("v1", 4L));

        assertRefused(Map.of(), "has no version record", "the key store holds no key of it", "KeyRestore.restore ",
                "KeyRestore.restoreRecord", "bucket or directory", SETTING);

        assertThat(events).containsExactlyInAnyOrder(missing(PURPOSE, "v1", false), missing(PURPOSE, "v2", false),
                missing(HASH, "v1", false));
        for (String purpose : RULES.keySet()) {
            assertThat(store.readRecord(purpose)).isEmpty();
            assertThat(store.listVersions(purpose)).isEmpty();
        }
    }

    @Test
    void aStoreLostWholeWithOneVersionDeclaredIsReportedAndRefused() {
        usage("member", PURPOSE, Map.of("v1", 2L, "v3", 1L));

        assertRefused(Map.of(PURPOSE, Set.of("v3")), "v1 (2 rows), v3 (1 rows)",
                SETTING + "encryption:v1,encryption:v3");

        assertThat(events).containsExactly(missing(PURPOSE, "v1", false), missing(PURPOSE, "v3", true));
        assertThat(store.listVersions(PURPOSE)).isEmpty();
    }

    @Test
    void aLostRecordBesideAllItsKeysNamesNoMissingKey() {
        keys(PURPOSE, "v1", "v2");
        usage("member", PURPOSE, Map.of("v1", 1L, "v2", 1L));

        assertRefused(Map.of(), "Restore the version record");

        assertThat(events).isEmpty();
    }

    @Test
    void aLostRecordHidesNoKeyThatIsMissingToo() {
        keys(PURPOSE, "v1");
        usage("member", PURPOSE, Map.of("v1", 1L, "v2", 1L));
        // This purpose has its record, so only the check of the rows would find it
        keys(HASH, "v2");
        store.writeRecord(HASH, new VersionRecord(null, "v2", null));
        usage("card", HASH, Map.of("v1", 1L));

        assertRefused(Map.of(), "'encryption' has no version record", "Restore the version record");

        assertThat(events).containsExactlyInAnyOrder(missing(PURPOSE, "v2", false), missing(HASH, "v1", false));
    }

    @Test
    void aFailingListenerIsToldOfEveryMissingKeyOfARefusedStart() {
        // The current keys are lost and no row names them
        store.writeRecord(PURPOSE, new VersionRecord(null, "v2", null));
        store.writeRecord(HASH, new VersionRecord(null, "v3", null));
        assertRefused(Map.of(), this::failWithARow, addToTheSetting("encryption:v2"),
                addToTheSetting("member-hash:v3"));
        assertThat(events).containsExactly(missing(PURPOSE, "v2", false), missing(HASH, "v3", false));
        // Rows name lost keys
        events.clear();
        usage("member", PURPOSE, Map.of("v1", 1L, "v2", 1L));
        assertRefused(Map.of(), this::failWithARow, SETTING + "encryption:v1", SETTING + "encryption:v2");
        assertThat(events).containsExactly(missing(PURPOSE, "v1", false), missing(PURPOSE, "v2", false));
        // The store is lost whole
        events.clear();
        store.removeRecord(PURPOSE);
        assertRefused(Map.of(), this::failWithARow, SETTING + "encryption:v1,encryption:v2");
        assertThat(events).containsExactly(missing(PURPOSE, "v1", false), missing(PURPOSE, "v2", false));
    }

    @Test
    void theMessageOfAFailingListenerStaysOutOfARefusedStart(CapturedOutput output) {
        // The current key is lost and no row names it
        store.writeRecord(PURPOSE, new VersionRecord(null, "v2", null));
        assertHoldsNoRow(assertRefused(Map.of(), this::failWithARow, addToTheSetting("encryption:v2")));
        // Rows name it
        usage("member", PURPOSE, Map.of("v2", 1L));
        assertHoldsNoRow(assertRefused(Map.of(), this::failWithARow, SETTING + "encryption:v2"));
        // The store is lost whole
        store.removeRecord(PURPOSE);
        assertHoldsNoRow(assertRefused(Map.of(), this::failWithARow, SETTING + "encryption:v2"));

        assertThat(output.getAll()).doesNotContain(ROW);
        assertThat(output.getAll().lines().filter(line -> line.contains("The listener failed"))).hasSize(3)
                .allSatisfy(line -> assertThat(line).contains("ERROR", "KEY_MISSING", "v2",
                        IllegalArgumentException.class.getName()));
        assertThat(output.getAll()).contains("Caused by: " + SQLException.class.getName(), "failWithARow");
    }

    @Test
    void aFailingCountHidesNoLossThatIsKnown(CapturedOutput output) {
        usage("member", PURPOSE, Map.of("v1", 2L, "v2", 1L));
        keys(HASH, "v1");
        store.writeRecord(HASH, VersionRecord.first());
        usages.add(new Usage("card", HASH) {
            @Override
            public Map<String, Long> countByVersion() {
                throw new IllegalArgumentException(ROW);
            }
        });

        assertHoldsNoRow(assertRefused(Map.of(), "the key store holds no key of it",
                SETTING + "encryption:v1,encryption:v2"));
        assertThat(events).containsExactly(missing(PURPOSE, "v1", false), missing(PURPOSE, "v2", false));

        // Only the record and one of the keys are lost
        events.clear();
        keys(PURPOSE, "v1");
        assertHoldsNoRow(assertRefused(Map.of(), "Restore the version record"));
        assertThat(events).containsExactly(missing(PURPOSE, "v2", false));

        assertThat(output.getAll()).doesNotContain(ROW);
        assertThat(output.getAll().lines().filter(line -> line.contains("ERROR"))).hasSize(2)
                .allSatisfy(line -> assertThat(line).contains(IllegalArgumentException.class.getName()));
    }

    @Test
    void aLostCurrentKeyBehindADeclaredPreviousOneIsTheOneThatIsReported() {
        VersionRecord record = new VersionRecord("v1", "v2", SWITCH);
        store.writeRecord(PURPOSE, record);
        usage("member", PURPOSE, Map.of("v1", 1L));

        // The key to write with until the switch is v1, which the operator has declared
        assertRefused(Map.of(PURPOSE, Set.of("v1")), "the key v2 is not in the key store",
                addToTheSetting("encryption:v1,encryption:v2"))
                .hasMessageNotContaining("the key v1 is not in the key store");

        assertThat(events).containsExactly(missing(PURPOSE, "v1", true), missing(PURPOSE, "v2", false));
        assertThat(record(PURPOSE)).isEqualTo(record);
        assertThat(store.listVersions(PURPOSE)).isEmpty();

        // The setting the message names starts
        Map<String, Set<String>> allowed = Map.of(PURPOSE, Set.of("v1", "v2"));
        try (KeyRing ring = ring(allowed)) {
            bootstrap(store, allowed, event -> {
                if (event.type() == KeyEvent.Type.KEY_REPLACED) {
                    clock.set(SWITCH);
                }
            }).start(ring);

            assertThat(ring.current(PURPOSE).version()).isEqualTo("v3");
        }
    }

    /**
     * Another server ends its forced start while this one counts the rows for its own replacement. By the clock
     * of this one, which is behind, the switch is still to come.
     */
    @Test
    void aCurrentKeyThatIsThereIsNotReportedForADeclaredPreviousOne() {
        AtomicInteger counts = new AtomicInteger();
        usages.add(new Usage("member", PURPOSE) {
            @Override
            public Map<String, Long> countByVersion() {
                // After the count before the first key and the one of the check
                if (counts.incrementAndGet() < 3) {
                    return Map.of("v1", 1L);
                }
                keys(PURPOSE, "v2");
                store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", SWITCH));
                return Map.of("v1", 1L, "v2", 1L);
            }
        });
        Map<String, Set<String>> allowed = Map.of(PURPOSE, Set.of("v1"));

        assertRefused(allowed, "the key v1 is not in the key store", "v2", SWITCH.toString(), "Start again")
                .hasMessageNotContaining("the key v2 is not in the key store")
                .hasMessageNotContaining(ALLOW_MISSING);
        assertThat(events).containsExactly(missing(PURPOSE, "v1", true));

        clock.set(SWITCH);
        usages.clear();
        try (KeyRing ring = ring(allowed)) {
            bootstrap(store, allowed).start(ring);

            assertThat(ring.current(PURPOSE).version()).isEqualTo("v2");
        }
    }

    @Test
    void aFailingListenerEndsAForcedStart() {
        store.writeRecord(PURPOSE, new VersionRecord(null, "v2", null));
        usage("member", PURPOSE, Map.of("v2", 1L));

        assertRefused(Map.of(PURPOSE, Set.of("v2")), event -> {
            throw new IllegalStateException("listener");
        }, "listener");

        assertThat(store.listVersions(PURPOSE)).isEmpty();
    }

    /** The audit log of the application depends on the event, so its failure must not go unnoticed. */
    @Test
    void aListenerThatFailsForTheNewKeyEndsAForcedStart() {
        store.writeRecord(PURPOSE, new VersionRecord(null, "v2", null));
        usage("member", PURPOSE, Map.of("v2", 1L));
        IllegalStateException failure = new IllegalStateException("listener");

        assertRefused(Map.of(PURPOSE, Set.of("v2")), event -> {
            events.add(event);
            if (event.type() == KeyEvent.Type.KEY_REPLACED) {
                // Nothing left to wait for, so a start that went on would come to its end
                clock.set(SWITCH);
                throw failure;
            }
        }, "listener").isSameAs(failure);

        assertThat(events).containsExactly(missing(PURPOSE, "v2", true), replaced("v3"));
        // The key was published before
        assertThat(record(PURPOSE)).isEqualTo(new VersionRecord("v2", "v3", SWITCH));
    }

    @Test
    void aForcedStartReportsTheLossAndTheNewKeyAndNoOutage() {
        store.writeRecord(PURPOSE, new VersionRecord(null, "v3", null));
        usage("member", PURPOSE, Map.of("v3", 1L));
        Map<String, Set<String>> allowed = Map.of(PURPOSE, Set.of("v3"));
        try (KeyRing ring = ring(allowed)) {
            ring.onEvent(events::add);
            // The ring is made with the first beans, some time before the start replaces the key
            ring.poll();
            clock.advance(Duration.ofMillis(2600));
            Instant switchAt = clock.instant().plusSeconds(60);

            bootstrap(store, allowed, event -> {
                events.add(event);
                if (event.type() == KeyEvent.Type.KEY_REPLACED) {
                    // The thread of the ring goes on with its polls while the start waits
                    for (int seconds = 10; seconds <= 60; seconds += 10) {
                        clock.set(START.plusSeconds(seconds));
                        ring.poll();
                    }
                    clock.set(switchAt);
                }
            }).start(ring);

            assertThat(ring.current(PURPOSE).version()).isEqualTo("v4");
        }
        assertThat(events).containsExactly(missing(PURPOSE, "v3", true), replaced("v4"));
    }

    /**
     * The second server is held at a count of its rows. The first one starts and writes a row, which the count
     * sees, before the second goes on to look at the store.
     *
     * <p>At the first count the second server has not looked for a key yet, so the row could pass for one of a
     * lost store. At the second count it has the first key already and cannot take the row for lost, as long as
     * first keys are made before the rows are checked: that case guards against a change of this order.
     *
     * @param count Number of the count at which the server is held
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aSecondServerOfANewEnvironmentTakesTheRowsOfTheFirstForNoLoss(int count) {
        Map<String, Long> table = new HashMap<>();
        AtomicInteger counts = new AtomicInteger();
        KeyBootstrap first = new KeyBootstrap(store, RULES, List::of, Map.of(), KeyTimings.defaults(), clock,
                new SecureRandom(), events::add);
        usages.add(new Usage("member", PURPOSE) {
            @Override
            public Map<String, Long> countByVersion() {
                if (counts.incrementAndGet() == count) {
                    try (KeyRing ring = ring(Map.of())) {
                        first.start(ring);
                        table.put(ring.current(PURPOSE).version(), 1L);
                    }
                }
                return Map.copyOf(table);
            }
        });

        try (KeyRing ring = ring(Map.of())) {
            bootstrap(store).start(ring);

            assertThat(ring.current(PURPOSE).version()).isEqualTo("v1");
        }
        assertThat(table).isEqualTo(Map.of("v1", 1L));
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1");
        assertThat(record(PURPOSE)).isEqualTo(VersionRecord.first());
        assertThat(events).isEmpty();
    }

    @Test
    void anInterruptEndsTheWaitForASwitchAndTheStart() {
        store.writeRecord(PURPOSE, new VersionRecord(null, "v3", null));
        Map<String, Set<String>> allowed = Map.of(PURPOSE, Set.of("v3"));

        try (KeyRing ring = ring(allowed)) {
            Thread.currentThread().interrupt();

            assertThatThrownBy(() -> bootstrap(store, allowed).start(ring))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("interrupted")
                    .hasMessageContaining(SWITCH.toString());
            assertThat(ring.record(PURPOSE)).isEmpty();
        } finally {
            assertThat(Thread.interrupted()).isTrue();
        }
    }

    @Test
    void theStartWaitsForTheLatestSwitchByTheClockOfTheKeys() throws Exception {
        store.writeRecord(PURPOSE, new VersionRecord(null, "v3", null));
        store.writeRecord(HASH, new VersionRecord(null, "v5", null));
        Map<String, Set<String>> allowed = Map.of(PURPOSE, Set.of("v3"), HASH, Set.of("v5"));
        KeyTimings timings = new KeyTimings(Duration.ofMillis(100), Duration.ofMillis(100), Duration.ofMillis(100),
                Duration.ofMillis(200), Duration.ofMillis(200), Duration.ZERO, Duration.ofSeconds(60));
        CountDownLatch replaced = new CountDownLatch(2);
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try (KeyRing ring = ring(allowed)) {
            KeyBootstrap bootstrap = new KeyBootstrap(store, RULES, () -> usages, allowed, timings, clock,
                    new SecureRandom(), event -> replaced.countDown());
            Future<?> start = thread.submit(() -> bootstrap.start(ring));
            await(replaced);
            // The clock of the keys stands still, however much time passes
            assertThatThrownBy(() -> start.get(600, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

            clock.advance(Duration.ofMillis(200));
            start.get(10, TimeUnit.SECONDS);

            assertThat(ring.current(PURPOSE).version()).isEqualTo("v4");
            assertThat(ring.current(HASH).version()).isEqualTo("v6");
        } finally {
            thread.shutdownNow();
        }
    }

    private KeyRing ring(Map<String, Set<String>> allowMissing) {
        return new KeyRing(store, List.of(PURPOSE, HASH), KeyTimings.defaults(), clock, allowMissing);
    }

    private KeyBootstrap bootstrap(KeyStore keyStore) {
        return bootstrap(keyStore, Map.of());
    }

    private KeyBootstrap bootstrap(KeyStore keyStore, Map<String, Set<String>> allowMissing) {
        return bootstrap(keyStore, allowMissing, events::add);
    }

    private KeyBootstrap bootstrap(KeyStore keyStore, Map<String, Set<String>> allowMissing,
                                   Consumer<KeyEvent> listener) {
        return new KeyBootstrap(keyStore, RULES, () -> usages, allowMissing, KeyTimings.defaults(), clock,
                new SecureRandom(), listener);
    }

    private AbstractThrowableAssert<?, ?> assertRefused(Map<String, Set<String>> allowMissing, String... parts) {
        return assertRefused(allowMissing, events::add, parts);
    }

    /** Starts a server whose start has to be refused with a message that contains the parts. */
    private AbstractThrowableAssert<?, ?> assertRefused(Map<String, Set<String>> allowMissing,
                                                        Consumer<KeyEvent> listener, String... parts) {
        try (KeyRing ring = ring(allowMissing)) {
            return assertThatThrownBy(() -> bootstrap(store, allowMissing, listener).start(ring))
                    .isInstanceOf(IllegalStateException.class)
                    .satisfies(refused -> assertThat(refused.getMessage()).contains(parts));
        }
    }

    /** What a refusal says of versions that join those the setting may hold already. */
    private static String addToTheSetting(String versions) {
        return "add " + versions + " to the setting " + ALLOW_MISSING;
    }

    /** A listener that writes to a database which quotes the refused row. */
    private void failWithARow(KeyEvent event) {
        events.add(event);
        throw new IllegalArgumentException("could not execute statement [" + ROW + "]", new SQLException(ROW));
    }

    /** As a log prints the exception, with its causes and the suppressed ones. */
    private static void assertHoldsNoRow(AbstractThrowableAssert<?, ?> refused) {
        refused.satisfies(refusal -> assertThat(Throwables.getStackTrace(refusal)).doesNotContain(ROW));
    }

    private void usage(String name, String purpose, Map<String, Long> rows) {
        usages.add(new Usage(name, purpose) {
            @Override
            public Map<String, Long> countByVersion() {
                return rows;
            }
        });
    }

    /** Keys of zero bytes, which no generated key is. */
    private void keys(String purpose, String... versions) {
        for (String version : versions) {
            store.createKey(purpose, version, new byte[32], DataRule.CONVERT);
        }
    }

    private VersionRecord record(String purpose) {
        return store.readRecord(purpose).orElseThrow().parsed();
    }

    private static KeyEvent missing(String purpose, String version, boolean forced) {
        return new KeyEvent(KeyEvent.Type.KEY_MISSING, purpose, version, null, null, forced);
    }

    private static KeyEvent replaced(String version) {
        return new KeyEvent(KeyEvent.Type.KEY_REPLACED, PURPOSE, version, null, null, true);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private abstract static class Usage implements KeyUsage {

        private final String name;
        private final String purpose;

        Usage(String name, String purpose) {
            this.name = name;
            this.purpose = purpose;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String purpose() {
            return purpose;
        }

        @Override
        public Batch convert(String toVersion, String afterId, int limit) {
            throw new UnsupportedOperationException();
        }
    }
}
