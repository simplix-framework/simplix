package dev.simplecore.simplix.encryption.rotating;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class KeyMaintenanceTest {

    private static final String PURPOSE = "encryption";
    private static final String HASH = "member-hash";
    private static final Instant SWITCH = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration DAY = Duration.ofHours(24);
    private static final Map<String, DataRule> RULES = Map.of(PURPOSE, DataRule.CONVERT, HASH, DataRule.KEEP);
    private static final BooleanSupplier GO_ON = () -> false;

    private final SettableClock clock = new SettableClock(SWITCH);
    /** The calls that reach the store and the usages, in their order. */
    private final List<String> log = new ArrayList<>();
    private final LoggingStore store = new LoggingStore();
    private final List<KeyUsage> usages = new ArrayList<>();
    private final List<KeyEvent> events = new ArrayList<>();
    private Consumer<KeyEvent> listener = events::add;

    @Test
    void nothingIsConvertedBeforeTheSwitch() {
        rotated(PURPOSE, "v1", "v2");
        Table table = table("member", PURPOSE).rows(3, "v1");
        clock.set(SWITCH.minusSeconds(1));

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report).isEqualTo(new KeyMaintenance.Report(PURPOSE, KeyMaintenance.State.NOT_STARTED, "v2",
                Map.of(), 0, List.of(), null, List.of()));
        assertThat(log).containsExactly("readRecord");
        assertThat(table.countByVersion()).containsExactly(Map.entry("v1", 3L));
        assertThat(events).isEmpty();
    }

    @Test
    void allBatchesAreConvertedToCurrent() {
        rotated(PURPOSE, "v1", "v2");
        Table table = table("member", PURPOSE).rows(1201, "v1");

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.state()).isEqualTo(KeyMaintenance.State.ENDED);
        assertThat(report.converted()).isEqualTo(1201);
        assertThat(report.remaining()).isEmpty();
        assertThat(report.error()).isNull();
        assertThat(table.batches).containsExactly("v2 after null limit 500", "v2 after 0500 limit 500",
                "v2 after 1000 limit 500");
        assertThat(table.countByVersion()).containsExactly(Map.entry("v2", 1201L));
    }

    @Test
    void anUnconvertibleRowIsPassedAndKeepsTheOldKey() {
        rotated(PURPOSE, "v1", "v2");
        Table table = table("member", PURPOSE).rows(600, "v1").unreadable(7, "decrypt-failed");
        clock.advance(DAY);

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.converted()).isEqualTo(599);
        assertThat(report.failed()).containsExactly(
                new KeyMaintenance.FailedRows("member", "decrypt-failed", 1, List.of("0007")));
        assertThat(report.remaining()).containsExactly(Map.entry("v1", 1L));
        assertThat(report.deleted()).isEmpty();
        assertThat(table.countByVersion()).containsExactly(Map.entry("v1", 1L), Map.entry("v2", 599L));
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
        assertThat(events).containsExactly(failed(PURPOSE, null, "conversion", "decrypt-failed"));
    }

    @Test
    void failedRowsAreReportedPerUsageAndReason() {
        rotated(PURPOSE, "v1", "v2");
        Table member = table("member", PURPOSE).rows(600, "v1");
        IntStream.rangeClosed(495, 506).forEach(row -> member.unreadable(row, "decrypt-failed"));
        table("staff", PURPOSE).rows(3, "v1").unreadable(1, "decrypt-failed").unreadable(2, "changed-again");

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.failed()).containsExactly(
                new KeyMaintenance.FailedRows("member", "decrypt-failed", 12, List.of("0495", "0496", "0497",
                        "0498", "0499", "0500", "0501", "0502", "0503", "0504")),
                new KeyMaintenance.FailedRows("staff", "decrypt-failed", 1, List.of("0001")),
                new KeyMaintenance.FailedRows("staff", "changed-again", 1, List.of("0002")));
        assertThat(events).containsExactly(failed(PURPOSE, null, "conversion", "decrypt-failed,changed-again"));
    }

    @Test
    void anUnconvertibleRowIsReportedAtEveryRun() {
        rotated(PURPOSE, "v1", "v2");
        Table table = table("member", PURPOSE).rows(2, "v1").unreadable(1, "decrypt-failed");

        run(PURPOSE);
        run(PURPOSE);

        assertThat(events).containsExactly(failed(PURPOSE, null, "conversion", "decrypt-failed"),
                failed(PURPOSE, null, "conversion", "decrypt-failed"));
        table.failures.clear();
        assertThat(run(PURPOSE).converted()).isEqualTo(1);
        assertThat(table.countByVersion()).containsExactly(Map.entry("v2", 2L));
        assertThat(events).hasSize(2);
    }

    @Test
    void countZeroDeletesTheKeyOnceTheSwitchIsADayOld() {
        rotated(PURPOSE, "v1", "v2");
        table("member", PURPOSE).rows(1, "v1");
        clock.set(SWITCH.plus(DAY).minusSeconds(60));

        assertThat(run(PURPOSE).deleted()).isEmpty();
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
        assertThat(events).isEmpty();

        clock.set(SWITCH.plus(DAY));

        assertThat(run(PURPOSE).deleted()).containsExactly("v1");
        assertThat(store.listVersions(PURPOSE)).containsExactly("v2");
        assertThat(events).containsExactly(deleted(PURPOSE, "v1"));
    }

    @Test
    void aRecordWithoutASwitchIsADayOldOnceItsWritingIs() {
        keys(PURPOSE, "v1", "v2");
        store.writeRecord(PURPOSE, new VersionRecord(null, "v2", null));
        table("member", PURPOSE);
        clock.advance(DAY.minusSeconds(1));

        assertThat(run(PURPOSE).deleted()).isEmpty();

        clock.advance(Duration.ofSeconds(1));

        assertThat(run(PURPOSE).deleted()).containsExactly("v1");
    }

    @Test
    void previousIsClearedBeforeTheDeletion() {
        rotated(PURPOSE, "v1", "v2");
        table("member", PURPOSE);
        clock.advance(DAY);

        run(PURPOSE);

        assertThat(record(PURPOSE)).isEqualTo(new VersionRecord(null, "v2", SWITCH));
        assertThat(log.subList(log.indexOf("readRuleTag v1"), log.size())).startsWith("readRuleTag v1",
                "replaceRecord", "readRecord", "count member", "deleteKey v1");
    }

    @Test
    void aRefusedWriteOfTheRecordStopsTheDeletion() {
        rotated(PURPOSE, "v1", "v2", "v3");
        store.writeRecord(PURPOSE, new VersionRecord("v2", "v3", SWITCH));
        table("member", PURPOSE);
        clock.advance(DAY);
        store.refuseReplace = true;

        KeyMaintenance.Report report = run(PURPOSE);

        // v1 is named by no record field and goes before the write for v2 is refused
        assertThat(report.deleted()).containsExactly("v1");
        assertThat(report.error()).isNull();
        assertThat(store.listVersions(PURPOSE)).containsExactly("v2", "v3");
        assertThat(events).containsExactly(deleted(PURPOSE, "v1"));
    }

    @Test
    void aRowAppearingBeforeTheDeletionStopsIt() {
        rotated(PURPOSE, "v1", "v2");
        Table table = table("member", PURPOSE);
        // The first count looks for missing keys, the second finds what remains
        table.onCount = count -> {
            if (count == 3) {
                table.rows.put("0001", "v1");
            }
        };
        clock.advance(DAY);

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.deleted()).isEmpty();
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
        assertThat(events).isEmpty();
    }

    @Test
    void aRotationBeforeTheDeletionStopsIt() {
        rotated(HASH, "v1", "v2", "v3");
        store.writeRecord(HASH, new VersionRecord(null, "v2", SWITCH));
        Table table = table("member", HASH);
        table.onCount = count -> {
            if (count == 2) {
                store.writeRecord(HASH, new VersionRecord("v2", "v3", SWITCH.plus(DAY).plusSeconds(60)));
            }
        };
        clock.advance(DAY);

        KeyMaintenance.Report report = run(HASH);

        assertThat(report.state()).isEqualTo(KeyMaintenance.State.ENDED);
        assertThat(report.error()).isNull();
        assertThat(report.deleted()).isEmpty();
        assertThat(store.listVersions(HASH)).containsExactly("v1", "v2", "v3");
        assertThat(events).isEmpty();
    }

    @Test
    void aKeyNumberedAboveCurrentIsNeverDeleted() {
        rotated(PURPOSE, "v1", "v2");
        keys(PURPOSE, "v3");
        table("member", PURPOSE);
        clock.advance(DAY);

        assertThat(run(PURPOSE).deleted()).containsExactly("v1");
        assertThat(store.listVersions(PURPOSE)).containsExactly("v2", "v3");
    }

    @Test
    void currentIsNeverDeleted() {
        keys(PURPOSE, "v1");
        store.writeRecord(PURPOSE, VersionRecord.first());
        table("member", PURPOSE);
        clock.advance(DAY);

        assertThat(run(PURPOSE).deleted()).isEmpty();
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1");
    }

    @Test
    void aKeyOfAKeepPurposeStaysWhileRowsUseIt() {
        rotated(HASH, "v1", "v2");
        Table table = table("member", HASH).rows(2, "v1");
        clock.advance(DAY);

        KeyMaintenance.Report report = run(HASH);

        assertThat(report.remaining()).containsExactly(Map.entry("v1", 2L));
        assertThat(report.deleted()).isEmpty();
        assertThat(store.listVersions(HASH)).containsExactly("v1", "v2");

        table.rows.clear();

        assertThat(run(HASH).deleted()).containsExactly("v1");
        assertThat(table.batches).isEmpty();
    }

    @Test
    void aSecondRotationDuringAConversionLosesNothing() {
        rotated(PURPOSE, "v1", "v2");
        Table table = table("member", PURPOSE).rows(1000, "v1");
        table.onBatch = batch -> {
            if (batch == 1) {
                keys(PURPOSE, "v3");
                store.writeRecord(PURPOSE, new VersionRecord("v2", "v3", SWITCH.plusSeconds(60)));
            }
        };
        clock.advance(DAY);

        KeyMaintenance.Report first = run(PURPOSE);

        assertThat(first.state()).isEqualTo(KeyMaintenance.State.STOPPED);
        assertThat(first.toVersion()).isEqualTo("v2");
        assertThat(first.converted()).isEqualTo(500);
        assertThat(first.deleted()).isEmpty();
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2", "v3");

        clock.advance(Duration.ofSeconds(60));
        KeyMaintenance.Report second = run(PURPOSE);

        assertThat(second.converted()).isEqualTo(1000);
        assertThat(second.remaining()).isEmpty();
        assertThat(table.countByVersion()).containsExactly(Map.entry("v3", 1000L));
        assertThat(second.deleted()).containsExactly("v1", "v2");
    }

    @Test
    void aRowOfANewerVersionIsNeverConverted() {
        rotated(PURPOSE, "v1", "v2");
        keys(PURPOSE, "v3");
        Table table = table("member", PURPOSE).rows(2, "v1");
        table.rows.put("0003", "v3");

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.converted()).isEqualTo(2);
        assertThat(report.remaining()).isEmpty();
        assertThat(table.rows).containsEntry("0003", "v3");
        assertThat(events).isEmpty();
    }

    @Test
    void aRunStopsAfterTheBatchInHandWhenAsked() {
        rotated(PURPOSE, "v1", "v2");
        Table table = table("member", PURPOSE).rows(1201, "v1");
        clock.advance(DAY);

        KeyMaintenance.Report report = maintenance().run(PURPOSE, () -> !table.batches.isEmpty());

        assertThat(report.state()).isEqualTo(KeyMaintenance.State.STOPPED);
        assertThat(report.converted()).isEqualTo(500);
        assertThat(report.remaining()).containsExactly(Map.entry("v1", 701L));
        assertThat(report.deleted()).isEmpty();
        assertThat(table.batches).hasSize(1);
    }

    @Test
    void anErrorIsReportedWithWhatWasDone(CapturedOutput output) {
        rotated(PURPOSE, "v1", "v2");
        Table table = table("member", PURPOSE).rows(1201, "v1");
        table.onBatch = batch -> {
            if (batch == 2) {
                throw new IllegalStateException("Duplicate entry 'a stored value'",
                        new IllegalArgumentException("Failing row contains (a personal value)"));
            }
        };
        clock.advance(DAY);

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.state()).isEqualTo(KeyMaintenance.State.ENDED);
        assertThat(report.converted()).isEqualTo(500);
        assertThat(report.error()).isEqualTo("IllegalStateException");
        assertThat(report.deleted()).isEmpty();
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
        assertThat(events).containsExactly(failed(PURPOSE, null, "conversion", "IllegalStateException"));
        assertThat(output).contains("current version v2, key being deleted none",
                        IllegalStateException.class.getName(),
                        "Caused by: " + IllegalArgumentException.class.getName(), "at " + getClass().getName())
                .doesNotContain("a stored value", "a personal value");
    }

    @Test
    void anErrorInTheDeletionKeepsWhatWasDeleted() {
        rotated(PURPOSE, "v1", "v2", "v3");
        store.writeRecord(PURPOSE, new VersionRecord(null, "v3", SWITCH));
        table("member", PURPOSE);
        clock.advance(DAY);
        store.fail("readRuleTag " + PURPOSE + " v2", new KeyStoreException("Not readable"));

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.deleted()).containsExactly("v1");
        assertThat(report.error()).isEqualTo("KeyStoreException");
        assertThat(events).containsExactly(deleted(PURPOSE, "v1"),
                failed(PURPOSE, "v2", "deletion", "KeyStoreException"));
    }

    @Test
    void aPurposeWithoutAReadableRecordIsAnError(CapturedOutput output) {
        keys(PURPOSE, "v1", "v2");
        Table table = table("member", PURPOSE).rows(1, "v1");

        KeyMaintenance.Report missing = run(PURPOSE);
        store.writeRawRecord(PURPOSE, "not a record");
        KeyMaintenance.Report unreadable = run(PURPOSE);

        assertThat(List.of(missing, unreadable)).containsOnly(new KeyMaintenance.Report(PURPOSE,
                KeyMaintenance.State.ENDED, null, Map.of(), 0, List.of(), "KeyStoreException", List.of()));
        assertThat(table.batches).isEmpty();
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
        assertThat(events).containsExactly(failed(PURPOSE, null, "conversion", "KeyStoreException"),
                failed(PURPOSE, null, "conversion", "KeyStoreException"));
        assertThat(output).contains("current version unknown, key being deleted none");
    }

    @Test
    void aKeyLeftByAFailedRotationIsDeletedAfterTheNext() {
        keys(PURPOSE, "v1", "v2", "v3");
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v3", SWITCH));
        table("member", PURPOSE).rows(1, "v1");
        clock.advance(DAY);

        assertThat(run(PURPOSE).deleted()).containsExactly("v1", "v2");
        assertThat(store.listVersions(PURPOSE)).containsExactly("v3");
    }

    @Test
    void aTagThatDiffersFromTheDeclarationStopsTheDeletion() {
        store.createKey(PURPOSE, "v1", new byte[32], DataRule.KEEP);
        keys(PURPOSE, "v2", "v3");
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v3", SWITCH));
        table("member", PURPOSE);
        clock.advance(DAY);

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.deleted()).containsExactly("v2");
        assertThat(report.error()).isNull();
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v3");
        assertThat(record(PURPOSE).previous()).isEqualTo("v1");
        assertThat(events).containsExactly(failed(PURPOSE, "v1", "deletion", "data-rule"), deleted(PURPOSE, "v2"));
    }

    @Test
    void aPurposeWithoutAnyUsageDeletesNothing() {
        rotated(PURPOSE, "v1", "v2");
        table("member", HASH);
        clock.advance(DAY);

        assertThat(run(PURPOSE).deleted()).isEmpty();
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
    }

    @Test
    void aRowWhoseVersionIsNoVersionKeepsEveryKey() {
        rotated(HASH, "v1", "v2");
        table("member", HASH).rows.put("0001", "a stored value");
        clock.advance(DAY);

        KeyMaintenance.Report report = run(HASH);

        assertThat(report.remaining()).containsExactly(Map.entry("invalid", 1L));
        assertThat(report.deleted()).isEmpty();
        assertThat(events).containsExactly(missingKey(HASH, "invalid"));
    }

    @Test
    void aRowUnderAVersionTheStoreLacksIsReported() {
        keys(HASH, "v2");
        store.writeRecord(HASH, new VersionRecord(null, "v2", SWITCH));
        table("member", HASH).rows(2, "v1");
        table("visitor", HASH).rows(1, "v1");

        KeyMaintenance.Report report = run(HASH);

        assertThat(report.remaining()).containsExactly(Map.entry("v1", 3L));
        assertThat(events).containsExactly(missingKey(HASH, "v1"));
    }

    @Test
    void aPurposeOrAUsageWithoutADataRuleIsRefused() {
        assertThatThrownBy(() -> run("unknown")).isInstanceOf(IllegalArgumentException.class);

        rotated(PURPOSE, "v1", "v2");
        table("member", "unknown");

        assertThatThrownBy(() -> run(PURPOSE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("member")
                .hasMessageContaining("no data rule");
        assertThat(log).isEmpty();
    }

    @Test
    void aCurrentKeyTheStoreLacksConvertsAndDeletesNothing(CapturedOutput output) {
        rotated(PURPOSE, "v1", "v2");
        store.deleteKey(PURPOSE, "v2");
        Table table = table("member", PURPOSE).rows(2, "v1");
        clock.advance(DAY);

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report).isEqualTo(new KeyMaintenance.Report(PURPOSE, KeyMaintenance.State.ENDED, "v2", Map.of(),
                0, List.of(), "KeyStoreException", List.of()));
        assertThat(table.batches).isEmpty();
        assertThat(table.countByVersion()).containsExactly(Map.entry("v1", 2L));
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1");
        // No row names v2
        assertThat(events).containsExactly(missingCurrent(PURPOSE, "v2"),
                failed(PURPOSE, null, "conversion", "KeyStoreException"));
        // The first step comes first: a rotation or a restart can cost the last copy of the key
        assertThat(output.getAll().lines().filter(line -> line.contains("rotate"))).singleElement()
                .satisfies(line -> assertThat(line).contains("ERROR").contains("v2").contains("'encryption'")
                        .containsSubsequence("Restart nothing, deploy nothing and rotate nothing", "last copy",
                                "Restore the key", "Only when it cannot be restored, rotate the purpose once",
                                "neither restart nor rotate again until the data has been moved"));
    }

    @Test
    void aLostCurrentKeyThatRowsNameIsReportedOnce() {
        rotated(PURPOSE, "v1", "v2");
        store.deleteKey(PURPOSE, "v1");
        store.deleteKey(PURPOSE, "v2");
        table("member", PURPOSE).rows(2, "v1").rows.put("0003", "v2");

        run(PURPOSE);

        assertThat(events).containsExactly(missingKey(PURPOSE, "v1"), missingCurrent(PURPOSE, "v2"),
                failed(PURPOSE, null, "conversion", "KeyStoreException"));
    }

    @Test
    void aCurrentKeyTheStoreLacksKeepsTheKeysOfAKeepPurpose() {
        rotated(HASH, "v1", "v2");
        store.deleteKey(HASH, "v2");
        table("member", HASH);
        clock.advance(DAY);

        KeyMaintenance.Report report = run(HASH);

        assertThat(report.error()).isEqualTo("KeyStoreException");
        assertThat(report.deleted()).isEmpty();
        assertThat(store.listVersions(HASH)).containsExactly("v1");
        assertThat(events).containsExactly(missingCurrent(HASH, "v2"),
                failed(HASH, null, "deletion", "KeyStoreException"));
    }

    @Test
    void aListenerThatThrowsLosesNoDeletionFromTheReport() {
        rotated(PURPOSE, "v1", "v2", "v3");
        store.writeRecord(PURPOSE, new VersionRecord(null, "v3", SWITCH));
        table("member", PURPOSE);
        clock.advance(DAY);
        listener = event -> {
            if (event.type() == KeyEvent.Type.KEY_DELETED) {
                throw new IllegalStateException("No connection");
            }
        };

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.deleted()).containsExactly("v1", "v2");
        assertThat(report.error()).isNull();
    }

    @Test
    void aKeyAnotherRunHasDeletedIsSkipped() {
        rotated(PURPOSE, "v1", "v2", "v3");
        store.writeRecord(PURPOSE, new VersionRecord(null, "v3", SWITCH));
        table("member", PURPOSE);
        clock.advance(DAY);
        // The other run deletes v1 between the listing and the read of its tag
        store.onTag = version -> {
            if (version.equals("v1")) {
                store.deleteKey(PURPOSE, "v1");
            }
        };

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.deleted()).containsExactly("v2");
        assertThat(report.error()).isNull();
        assertThat(events).containsExactly(deleted(PURPOSE, "v2"));
    }

    @Test
    void aDeletionWhoseAnswerIsLostNamesTheKey(CapturedOutput output) {
        rotated(PURPOSE, "v1", "v2");
        table("member", PURPOSE);
        clock.advance(DAY);
        store.lostDeletion = new KeyStoreException("No answer");

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.deleted()).isEmpty();
        assertThat(report.error()).isEqualTo("KeyStoreException");
        assertThat(events).containsExactly(failed(PURPOSE, "v1", "deletion", "KeyStoreException"));
        assertThat(output).contains("current version v2, key being deleted v1");
    }

    @Test
    void aRecordThatGoesBetweenTwoBatchesEndsTheConversion() {
        assertARecordBrokenBetweenTwoBatchesEndsTheConversion(() -> store.removeRecord(PURPOSE));
    }

    @Test
    void aRecordThatBecomesUnreadableBetweenTwoBatchesEndsTheConversion() {
        assertARecordBrokenBetweenTwoBatchesEndsTheConversion(() -> store.writeRawRecord(PURPOSE, "not a record"));
    }

    @Test
    void aRecordThatGoesBeforeADeletionKeepsTheKey() {
        assertARecordBrokenBeforeADeletionKeepsTheKey(() -> store.removeRecord(PURPOSE));
    }

    @Test
    void aRecordThatBecomesUnreadableBeforeADeletionKeepsTheKey() {
        assertARecordBrokenBeforeADeletionKeepsTheKey(() -> store.writeRawRecord(PURPOSE, "not a record"));
    }

    @Test
    void aRowOfNoVersionFoundByTheSecondCountKeepsTheKey() {
        rotated(PURPOSE, "v1", "v2");
        Table table = table("member", PURPOSE);
        table.onCount = count -> {
            if (count == 3) {
                table.rows.put("0001", "a stored value");
            }
        };
        clock.advance(DAY);

        assertThat(run(PURPOSE).deleted()).isEmpty();
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
    }

    @Test
    void usagesGoneAtTheSecondCountKeepTheKey() {
        rotated(PURPOSE, "v1", "v2");
        table("member", PURPOSE);
        clock.advance(DAY);
        store.onTag = version -> usages.clear();

        assertThat(run(PURPOSE).deleted()).isEmpty();
        assertThat(log).contains("readRuleTag v1");
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
    }

    @Test
    void anErrorInARunOfAKeepPurposeIsAFailureOfTheDeletion() {
        rotated(HASH, "v1", "v2");
        table("member", HASH).onCount = count -> {
            if (count == 2) {
                throw new IllegalStateException();
            }
        };
        clock.advance(DAY);

        KeyMaintenance.Report report = run(HASH);

        assertThat(report.state()).isEqualTo(KeyMaintenance.State.ENDED);
        assertThat(report.error()).isEqualTo("IllegalStateException");
        assertThat(store.listVersions(HASH)).containsExactly("v1", "v2");
        assertThat(events).containsExactly(failed(HASH, null, "deletion", "IllegalStateException"));
    }

    private void assertARecordBrokenBetweenTwoBatchesEndsTheConversion(Runnable breaking) {
        rotated(PURPOSE, "v1", "v2");
        Table table = table("member", PURPOSE).rows(600, "v1");
        table.onBatch = batch -> breaking.run();
        clock.advance(DAY);

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.state()).isEqualTo(KeyMaintenance.State.ENDED);
        assertThat(report.converted()).isEqualTo(500);
        assertThat(report.error()).isEqualTo("KeyStoreException");
        assertThat(table.batches).hasSize(1);
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
        assertThat(events).containsExactly(failed(PURPOSE, null, "conversion", "KeyStoreException"));
    }

    private void assertARecordBrokenBeforeADeletionKeepsTheKey(Runnable breaking) {
        keys(PURPOSE, "v1", "v2");
        // Without a previous version no write of the record comes before the read
        store.writeRecord(PURPOSE, new VersionRecord(null, "v2", SWITCH));
        table("member", PURPOSE);
        store.onTag = version -> breaking.run();
        clock.advance(DAY);

        KeyMaintenance.Report report = run(PURPOSE);

        assertThat(report.error()).isEqualTo("KeyStoreException");
        assertThat(report.deleted()).isEmpty();
        assertThat(store.listVersions(PURPOSE)).containsExactly("v1", "v2");
        assertThat(events).containsExactly(failed(PURPOSE, "v1", "deletion", "KeyStoreException"));
    }

    private KeyMaintenance maintenance() {
        return new KeyMaintenance(store, RULES, () -> usages, new KeyMaintenance.Settings(DAY, 500), clock,
                listener);
    }

    private KeyMaintenance.Report run(String purpose) {
        return maintenance().run(purpose, GO_ON);
    }

    /** Keys of the versions and a record that has switched from the first to the second of them. */
    private void rotated(String purpose, String... versions) {
        keys(purpose, versions);
        store.writeRecord(purpose, new VersionRecord(versions[0], versions[1], SWITCH));
    }

    private void keys(String purpose, String... versions) {
        for (String version : versions) {
            store.createKey(purpose, version, new byte[32], RULES.get(purpose));
        }
    }

    private VersionRecord record(String purpose) {
        return store.readRecord(purpose).orElseThrow().parsed();
    }

    private Table table(String name, String purpose) {
        Table table = new Table(name, purpose);
        usages.add(table);
        return table;
    }

    private static KeyEvent failed(String purpose, String version, String job, String reason) {
        return new KeyEvent(KeyEvent.Type.JOB_FAILED, purpose, version, job, reason, false);
    }

    private static KeyEvent deleted(String purpose, String version) {
        return new KeyEvent(KeyEvent.Type.KEY_DELETED, purpose, version, null, null, false);
    }

    private static KeyEvent missingKey(String purpose, String version) {
        return new KeyEvent(KeyEvent.Type.KEY_MISSING, purpose, version, null, null, false);
    }

    private static KeyEvent missingCurrent(String purpose, String version) {
        return new KeyEvent(KeyEvent.Type.KEY_MISSING, purpose, version, null, "current", false);
    }

    /** Notes the calls of a run in {@link #log}, and refuses writes of the record when told to. */
    private class LoggingStore extends InMemoryKeyStore {

        private boolean refuseReplace;
        private Consumer<String> onTag = version -> {
        };
        /** Thrown after a deletion that has been done. */
        private RuntimeException lostDeletion;

        LoggingStore() {
            super(clock);
        }

        @Override
        public Optional<StoredRecord> readRecord(String purpose) {
            log.add("readRecord");
            return super.readRecord(purpose);
        }

        @Override
        public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
            log.add("replaceRecord");
            return !refuseReplace && super.replaceRecord(purpose, record, etag);
        }

        @Override
        public Optional<String> readRuleTag(String purpose, String version) {
            log.add("readRuleTag " + version);
            onTag.accept(version);
            return super.readRuleTag(purpose, version);
        }

        @Override
        public void deleteKey(String purpose, String version) {
            log.add("deleteKey " + version);
            super.deleteKey(purpose, version);
            if (lostDeletion != null) {
                throw lostDeletion;
            }
        }
    }

    /** Rows as their IDs and the versions they name. */
    private class Table implements KeyUsage {

        private final String name;
        private final String purpose;
        private final NavigableMap<String, String> rows = new TreeMap<>();
        private final Map<String, String> failures = new TreeMap<>();
        private final List<String> batches = new ArrayList<>();
        private IntConsumer onCount = count -> {
        };
        private IntConsumer onBatch = batch -> {
        };
        private int counts;

        Table(String name, String purpose) {
            this.name = name;
            this.purpose = purpose;
        }

        Table rows(int number, String version) {
            IntStream.rangeClosed(1, number).forEach(row -> rows.put(id(row), version));
            return this;
        }

        Table unreadable(int row, String reason) {
            failures.put(id(row), reason);
            return this;
        }

        private String id(int row) {
            return "%04d".formatted(row);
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
        public Map<String, Long> countByVersion() {
            log.add("count " + name);
            onCount.accept(++counts);
            return rows.values().stream().collect(Collectors.groupingBy(version -> version, TreeMap::new,
                    Collectors.counting()));
        }

        @Override
        public Batch convert(String toVersion, String afterId, int limit) {
            batches.add(toVersion + " after " + afterId + " limit " + limit);
            onBatch.accept(batches.size());
            List<String> ids = (afterId == null ? rows : rows.tailMap(afterId, false)).entrySet().stream()
                    .filter(row -> VersionRecord.BY_NUMBER.compare(row.getValue(), toVersion) < 0)
                    .map(Map.Entry::getKey)
                    .limit(limit)
                    .toList();
            List<Failure> failed = new ArrayList<>();
            for (String id : ids) {
                if (failures.containsKey(id)) {
                    failed.add(new Failure(id, failures.get(id)));
                } else {
                    rows.put(id, toVersion);
                }
            }
            return new Batch(ids.size() < limit ? null : ids.get(ids.size() - 1), ids.size() - failed.size(), failed);
        }
    }
}
