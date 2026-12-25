package dev.simplecore.simplix.encryption.rotating;

import org.assertj.core.data.TemporalUnitOffset;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * Behaviour every {@link KeyStore} has. Each store's test extends this class.
 */
abstract class KeyStoreContract {

    private static final String PURPOSE = "encryption";

    /** The clock of a machine may be set by some seconds between a write and the look at it. */
    private static final TemporalUnitOffset CLOCK_STEP = within(60, ChronoUnit.SECONDS);

    abstract KeyStore store();

    /** Puts {@code content} as the version record of a purpose, bypassing the checks of the store. */
    abstract void writeRawRecord(String purpose, String content) throws Exception;

    @Test
    void createKeyRefusesAnExistingName() {
        assertThat(store().createKey(PURPOSE, "v1", value(1), DataRule.CONVERT)).isTrue();
        assertThat(store().createKey(PURPOSE, "v1", value(2), DataRule.CONVERT)).isFalse();

        assertThat(store().readKey(PURPOSE, "v1").orElseThrow().value()).isEqualTo(value(1));
    }

    @Test
    void createKeyLetsOneOfTenWritersWin() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                byte[] value = value(i);
                Callable<Boolean> writer = () -> {
                    start.await();
                    return store().createKey(PURPOSE, "v1", value, DataRule.CONVERT);
                };
                results.add(executor.submit(writer));
            }
            start.countDown();

            List<Integer> winners = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                if (results.get(i).get()) {
                    winners.add(i);
                }
            }
            assertThat(winners).hasSize(1);
            assertThat(store().readKey(PURPOSE, "v1").orElseThrow().value()).isEqualTo(value(winners.get(0)));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void createRecordRefusesAnExistingRecord() {
        assertThat(store().createRecord(PURPOSE, VersionRecord.first())).isTrue();
        assertThat(store().createRecord(PURPOSE, record("v2"))).isFalse();

        assertThat(store().readRecord(PURPOSE).orElseThrow().parsed()).isEqualTo(VersionRecord.first());
    }

    @Test
    void aRecordWrittenAgainUnchangedHasANewWrittenAt() throws Exception {
        store().createRecord(PURPOSE, VersionRecord.first());
        KeyStore.StoredRecord first = store().readRecord(PURPOSE).orElseThrow();
        // Object stores keep the time of a write in whole seconds
        Thread.sleep(1100);

        assertThat(store().replaceRecord(PURPOSE, VersionRecord.first(), first.etag())).isTrue();

        KeyStore.StoredRecord second = store().readRecord(PURPOSE).orElseThrow();
        assertThat(second.json()).isEqualTo(first.json());
        // The rings compare for inequality, so the order of the two does not matter
        assertThat(second.writtenAt()).isNotEqualTo(first.writtenAt());
        assertThat(second.writtenAt()).isCloseTo(Instant.now(), CLOCK_STEP);

        store().createKey(PURPOSE, "v1", value(1), DataRule.CONVERT);
        assertThat(store().readKey(PURPOSE, "v1").orElseThrow().createdAt())
                .isCloseTo(Instant.now(), CLOCK_STEP);
    }

    @Test
    void replaceRecordRefusesAStaleEtag() {
        store().createRecord(PURPOSE, VersionRecord.first());
        String firstReader = store().readRecord(PURPOSE).orElseThrow().etag();
        String secondReader = store().readRecord(PURPOSE).orElseThrow().etag();

        assertThat(store().replaceRecord(PURPOSE, record("v2"), firstReader)).isTrue();
        assertThat(store().replaceRecord(PURPOSE, record("v3"), secondReader)).isFalse();

        assertThat(store().readRecord(PURPOSE).orElseThrow().parsed().current()).isEqualTo("v2");
    }

    @Test
    void listVersionsSortsByNumber() {
        store().createRecord(PURPOSE, VersionRecord.first());
        for (String version : List.of("v10", "v2", "v1")) {
            store().createKey(PURPOSE, version, value(1), DataRule.CONVERT);
        }

        assertThat(store().listVersions(PURPOSE)).containsExactly("v1", "v2", "v10");
    }

    @Test
    void ruleTagIsStoredWithTheKey() {
        store().createKey(PURPOSE, "v1", value(1), DataRule.KEEP);
        assertThat(store().readRuleTag(PURPOSE, "v1")).contains("keep");

        store().createKey(PURPOSE, "v1", value(2), DataRule.CONVERT);
        assertThat(store().readRuleTag(PURPOSE, "v1")).contains("keep");

        store().createKey(PURPOSE, "v2", value(2), DataRule.CONVERT);
        assertThat(store().readRuleTag(PURPOSE, "v2")).contains("convert");
    }

    @Test
    void deletedKeyIsGoneAndItsValueRetained() {
        store().createKey(PURPOSE, "v1", value(1), DataRule.CONVERT);
        store().createKey(PURPOSE, "v10", value(10), DataRule.CONVERT);

        store().deleteKey(PURPOSE, "v1");

        assertThat(store().readKey(PURPOSE, "v1")).isEmpty();
        assertThat(store().readRuleTag(PURPOSE, "v1")).isEmpty();
        assertThat(store().listVersions(PURPOSE)).containsExactly("v10");
        assertThat(store().retainedValues(PURPOSE, "v1")).containsExactly(value(1));
    }

    @Test
    void restoredKeyCarriesTheSameBytes() {
        store().createKey(PURPOSE, "v1", value(1), DataRule.CONVERT);
        store().deleteKey(PURPOSE, "v1");
        byte[] retained = store().retainedValues(PURPOSE, "v1").get(0);

        assertThat(store().createKey(PURPOSE, "v1", retained, DataRule.CONVERT)).isTrue();

        assertThat(store().readKey(PURPOSE, "v1").orElseThrow().value()).isEqualTo(value(1));
    }

    @Test
    void twoDifferentDeletedValuesAreBothRetained() {
        for (int i = 1; i <= 2; i++) {
            store().createKey(PURPOSE, "v1", value(i), DataRule.CONVERT);
            store().deleteKey(PURPOSE, "v1");
        }

        assertThat(store().retainedValues(PURPOSE, "v1")).containsExactlyInAnyOrder(value(1), value(2));
    }

    @Test
    void missingRecordAndKeyAreEmptyNotErrors() {
        assertThat(store().readRecord(PURPOSE)).isEmpty();
        assertThat(store().readKey(PURPOSE, "v1")).isEmpty();
        assertThat(store().readRuleTag(PURPOSE, "v1")).isEmpty();
        assertThat(store().listVersions(PURPOSE)).isEmpty();
        assertThat(store().retainedValues(PURPOSE, "v1")).isEmpty();
        assertThat(store().retainedRecords(PURPOSE)).isEmpty();
        assertThat(store().replaceRecord(PURPOSE, VersionRecord.first(), "0")).isFalse();
        store().deleteKey(PURPOSE, "v1");
        assertThat(store().retainedValues(PURPOSE, "v1")).isEmpty();
    }

    @Test
    void anUnreadableRecordIsReturnedWithItsEtag() throws Exception {
        writeRawRecord(PURPOSE, "{");

        KeyStore.StoredRecord stored = store().readRecord(PURPOSE).orElseThrow();

        assertThat(stored.json()).isEqualTo("{");
        assertThat(stored.etag()).isNotBlank();
        assertThatThrownBy(stored::parsed).isInstanceOf(KeyStoreException.class);
        assertThat(store().replaceRecord(PURPOSE, VersionRecord.first(), stored.etag())).isTrue();
    }

    @Test
    void replacedAndDeletedRecordsAreRetained() {
        VersionRecord second = new VersionRecord("v1", "v2", Instant.parse("2026-01-01T00:00:00Z"));
        store().createRecord(PURPOSE, VersionRecord.first());
        store().replaceRecord(PURPOSE, second, store().readRecord(PURPOSE).orElseThrow().etag());
        store().replaceRecord(PURPOSE, record("v3"), store().readRecord(PURPOSE).orElseThrow().etag());

        assertThat(store().retainedRecords(PURPOSE))
                .containsExactly(second.toJson(), VersionRecord.first().toJson());
    }

    static byte[] value(int seed) {
        byte[] value = new byte[32];
        Arrays.fill(value, (byte) seed);
        return value;
    }

    private static VersionRecord record(String current) {
        return new VersionRecord(null, current, null);
    }
}
