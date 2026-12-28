package dev.simplecore.simplix.encryption.rotating;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.simplecore.simplix.encryption.provider.VersionedKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;

class KeyRingTest {

    private static final String PURPOSE = "encryption";
    private static final String OTHER = "member-hash";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant SWITCH = START.plusSeconds(75);
    private static final Duration POLL = Duration.ofSeconds(30);
    private static final Duration RETRY = Duration.ofSeconds(10);
    private static final RuntimeException UNREACHABLE = new KeyStoreException("The store is unreachable");

    private final SettableClock clock = new SettableClock(START);
    private final InMemoryKeyStore store = new InMemoryKeyStore(clock);
    private final List<KeyRing> rings = new ArrayList<>();
    private final ExecutorService threads = Executors.newCachedThreadPool();

    @AfterEach
    void tearDown() {
        rings.forEach(KeyRing::close);
        threads.shutdownNow();
    }

    @Test
    void writesWithPreviousUntilTheSwitchAndWithCurrentFromIt() {
        Instant switchAt = START.plusSeconds(20);
        createKeys(PURPOSE, 1, 2);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", switchAt));
        KeyRing ring = polled(PURPOSE);

        clock.set(switchAt.minusMillis(1));
        assertCurrent(ring, 1);

        clock.set(switchAt);
        assertCurrent(ring, 2);
    }

    @Test
    void bothVersionsReadableBeforeAndAfterTheSwitch() {
        Instant switchAt = START.plusSeconds(20);
        createKeys(PURPOSE, 1, 2);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", switchAt));
        KeyRing ring = polled(PURPOSE);

        for (Instant now : List.of(switchAt.minusMillis(1), switchAt)) {
            clock.set(now);
            assertThat(ring.key(PURPOSE, "v1").getEncoded()).isEqualTo(value(1));
            assertThat(ring.key(PURPOSE, "v2").getEncoded()).isEqualTo(value(2));
            assertThat(ring.retained(PURPOSE)).containsOnlyKeys("v1", "v2");
        }
    }

    @Test
    void currentWhoseKeyIsMissingIsInErrorFromTheSwitchOn() {
        Instant switchAt = START.plusSeconds(20);
        createKeys(PURPOSE, 1);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", switchAt));
        KeyRing ring = polled(PURPOSE);

        clock.set(switchAt.minusMillis(1));
        assertCurrent(ring, 1);
        assertThat(ring.available(PURPOSE)).isTrue();

        clock.set(switchAt);
        assertInError(ring, PURPOSE);
        assertThat(ring.poll()).isEqualTo(RETRY);

        // Without a new write of the record, too
        createKeys(PURPOSE, 2);
        assertThat(ring.poll()).isEqualTo(POLL);
        assertCurrent(ring, 2);
    }

    @Test
    void previousWhoseKeyIsMissingIsInErrorUntilTheSwitch() {
        Instant switchAt = START.plusSeconds(20);
        createKeys(PURPOSE, 2);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", switchAt));
        KeyRing ring = ring(store, KeyTimings.defaults(), PURPOSE);

        assertThat(ring.poll()).isEqualTo(RETRY);
        clock.set(switchAt.minusMillis(1));
        assertInError(ring, PURPOSE);

        clock.set(switchAt);
        assertThat(ring.available(PURPOSE)).isTrue();
        assertCurrent(ring, 2);
    }

    @Test
    void failedPollRejectsAtOnceAndAsksAgainAfterTenSeconds() {
        KeyRing ring = withFirstKey(PURPOSE);

        store.fail(PURPOSE, UNREACHABLE);

        assertThat(ring.poll()).isEqualTo(RETRY);
        assertInError(ring, PURPOSE);
    }

    @Test
    void nextGoodPollClearsTheError() {
        KeyRing ring = withFirstKey(PURPOSE);
        store.fail(PURPOSE, UNREACHABLE);
        ring.poll();

        store.recover(PURPOSE);

        assertThat(ring.poll()).isEqualTo(POLL);
        assertThat(ring.available(PURPOSE)).isTrue();
        assertCurrent(ring, 1);
    }

    @Test
    void anyExceptionOutOfTheStorePutsThePurposeInError() {
        KeyRing ring = withFirstKey(PURPOSE);

        store.fail(PURPOSE, new IllegalStateException("not a store exception"));

        assertThat(ring.poll()).isEqualTo(RETRY);
        assertInError(ring, PURPOSE);
    }

    @Test
    void anErrorOutOfTheStoreIsAFailureOfItsPurposeOnly() {
        InMemoryKeyStore broken = new InMemoryKeyStore(clock) {
            @Override
            public Optional<StoredRecord> readRecord(String purpose) {
                if (purpose.equals(OTHER)) {
                    throw new NoClassDefFoundError("sdk");
                }
                return super.readRecord(purpose);
            }
        };
        broken.createKey(PURPOSE, "v1", value(1), DataRule.CONVERT);
        broken.writeRecord(PURPOSE, VersionRecord.first());
        KeyRing ring = ring(broken, KeyTimings.defaults(), OTHER, PURPOSE);
        List<KeyEvent> events = new CopyOnWriteArrayList<>();
        ring.onEvent(events::add);

        assertThat(ring.poll()).isEqualTo(RETRY);
        assertInError(ring, OTHER);
        assertCurrent(ring, 1);

        pollAt(ring, START.plusSeconds(60));
        assertThat(events).extracting(KeyEvent::purpose).containsExactly(OTHER);
    }

    @Test
    void aKeyThatCannotBeReadIsAFailedPollAndIsReadByTheNext() {
        KeyRing ring = withFirstKey(PURPOSE);
        createKeys(PURPOSE, 2);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", START.plusSeconds(60)));

        store.fail("readKey encryption v2", UNREACHABLE);
        assertThat(ring.poll()).isEqualTo(RETRY);
        assertInError(ring, PURPOSE);

        store.recover("readKey encryption v2");
        assertThat(ring.poll()).isEqualTo(POLL);
        assertThat(ring.retained(PURPOSE)).containsOnlyKeys("v1", "v2");
    }

    @Test
    void oneFailingPurposeLeavesTheOthersAvailable() {
        KeyRing ring = withFirstKey(PURPOSE, OTHER);

        store.fail(OTHER, UNREACHABLE);
        ring.poll();

        assertCurrent(ring, 1);
        assertThat(ring.available(PURPOSE)).isTrue();
        assertInError(ring, OTHER);
    }

    @Test
    void anUnreadableRecordPutsOnlyItsPurposeInError() {
        KeyRing ring = withFirstKey(PURPOSE, OTHER);

        store.writeRawRecord(OTHER, "{\"current\":");

        assertThat(ring.poll()).isEqualTo(RETRY);
        assertThat(ring.available(PURPOSE)).isTrue();
        assertInError(ring, OTHER);
    }

    @Test
    void aRecordThatDisappearsPutsThePurposeInErrorAndRunsNoHook() {
        KeyRing ring = withFirstKey(PURPOSE);
        AtomicInteger runs = new AtomicInteger();
        ring.onMissingRecord(purpose -> runs.incrementAndGet());

        store.removeRecord(PURPOSE);

        assertThat(ring.poll()).isEqualTo(RETRY);
        assertInError(ring, PURPOSE);
        assertThat(ring.poll()).isEqualTo(RETRY);
        assertInError(ring, PURPOSE);
        assertThat(runs).hasValue(0);
    }

    @Test
    void aRecordThatWasNeverReadableAndDisappearsRunsNoHook() {
        store.writeRawRecord(PURPOSE, "{\"current\":");
        KeyRing ring = polled(PURPOSE);
        AtomicInteger runs = new AtomicInteger();
        ring.onMissingRecord(purpose -> runs.incrementAndGet());

        store.removeRecord(PURPOSE);

        assertThat(ring.poll()).isEqualTo(RETRY);
        assertInError(ring, PURPOSE);
        assertThat(runs).hasValue(0);
    }

    @Test
    void aPurposeIsInErrorThirtyFiveSecondsAfterItsLastGoodPollBegan() {
        InMemoryKeyStore slow = new InMemoryKeyStore(clock) {
            @Override
            public Optional<StoredRecord> readRecord(String purpose) {
                clock.advance(Duration.ofSeconds(2));
                return super.readRecord(purpose);
            }
        };
        slow.createKey(PURPOSE, "v1", value(1), DataRule.CONVERT);
        slow.writeRecord(PURPOSE, VersionRecord.first());
        KeyRing ring = ring(slow, KeyTimings.defaults(), PURPOSE);
        ring.poll();

        clock.set(START.plusSeconds(35));
        assertThat(ring.available(PURPOSE)).isTrue();
        assertCurrent(ring, 1);

        clock.set(START.plusSeconds(35).plusMillis(1));
        assertInError(ring, PURPOSE);
    }

    @Test
    void aRingThatHasNotPolledIsInError() {
        createKeys(PURPOSE, 1);
        store.writeRecord(PURPOSE, VersionRecord.first());

        KeyRing ring = ring(store, KeyTimings.defaults(), PURPOSE);

        assertInError(ring, PURPOSE);
        assertThat(ring.record(PURPOSE)).isEmpty();
    }

    @Test
    void theRecordStaysReadableInError() {
        KeyRing ring = withFirstKey(PURPOSE);
        store.fail(PURPOSE, UNREACHABLE);
        ring.poll();

        assertThat(ring.record(PURPOSE)).contains(VersionRecord.first());
    }

    @Test
    void anUndeclaredPurposeIsRefused() {
        KeyRing ring = withFirstKey(PURPOSE);

        assertThatThrownBy(() -> ring.current(OTHER)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ring.available(OTHER)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aKeyIsReadFromTheStoreOnce() {
        KeyRing ring = withFirstKey(PURPOSE);
        clock.advance(POLL);
        ring.poll();
        createKeys(PURPOSE, 2);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", clock.instant().plusSeconds(60)));
        ring.poll();
        clock.advance(POLL);
        ring.poll();

        // Once for each write of the record, however often it is polled
        assertThat(store.calls()).filteredOn(call -> call.startsWith("readKey"))
                .containsExactly("readKey encryption v1", "readKey encryption v1", "readKey encryption v2");
        assertThat(store.calls()).filteredOn(call -> call.startsWith("listVersions")).hasSize(2);
    }

    @Test
    void anUnknownVersionIsRefusedWithoutAStoreCall() {
        createKeys(PURPOSE, 9);
        store.writeRecord(PURPOSE, new VersionRecord(null, "v9", null));
        KeyRing ring = polled(PURPOSE);
        store.clearCalls();

        // The last one is longer than a long
        for (String version : List.of("v999", "v10", "v99999999999999999999")) {
            assertThatThrownBy(() -> ring.key(PURPOSE, version))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(version);
        }
        for (String version : List.of("x", "", "v0", "v1/../v9", "secret")) {
            assertThatThrownBy(() -> ring.key(PURPOSE, version))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Not a key version, asked for purpose 'encryption'");
        }
        assertThat(store.calls()).isEmpty();

        ring.poll();
        assertThat(store.calls()).containsExactly("readRecord encryption");
    }

    @Test
    void aVersionUpToCurrentThatWasMissingIsReadAtTheNextPoll() {
        createKeys(PURPOSE, 2);
        store.writeRecord(PURPOSE, new VersionRecord(null, "v2", null));
        KeyRing ring = polled(PURPOSE);
        store.clearCalls();

        assertThatThrownBy(() -> ring.key(PURPOSE, "v1")).isInstanceOf(IllegalArgumentException.class);
        assertThat(store.calls()).isEmpty();
        ring.poll();
        ring.poll();
        assertThat(store.calls()).containsExactly(
                "readRecord encryption", "readKey encryption v1", "readRecord encryption");

        createKeys(PURPOSE, 1);
        assertThatThrownBy(() -> ring.key(PURPOSE, "v1")).isInstanceOf(IllegalArgumentException.class);
        ring.poll();
        assertThat(ring.key(PURPOSE, "v1").getEncoded()).isEqualTo(value(1));
    }

    @Test
    void aMissingVersionStaysRememberedWhenThePollFails() {
        createKeys(PURPOSE, 2);
        store.writeRecord(PURPOSE, new VersionRecord(null, "v2", null));
        KeyRing ring = polled(PURPOSE);
        assertThatThrownBy(() -> ring.key(PURPOSE, "v1")).isInstanceOf(IllegalArgumentException.class);
        createKeys(PURPOSE, 1);

        store.fail("readKey encryption v1", UNREACHABLE);
        ring.poll();
        store.recover("readKey encryption v1");
        ring.poll();

        assertThat(ring.key(PURPOSE, "v1").getEncoded()).isEqualTo(value(1));
    }

    @Test
    void aRecordWrittenAgainUnchangedMakesTheRingListTheKeys() {
        createKeys(PURPOSE, 2);
        store.writeRecord(PURPOSE, new VersionRecord(null, "v2", null));
        KeyRing ring = polled(PURPOSE);

        createKeys(PURPOSE, 1);
        ring.poll();
        assertThat(ring.retained(PURPOSE)).containsOnlyKeys("v2");

        clock.advance(Duration.ofSeconds(1));
        store.writeRecord(PURPOSE, new VersionRecord(null, "v2", null));
        ring.poll();
        assertThat(ring.retained(PURPOSE)).containsOnlyKeys("v1", "v2");
    }

    @Test
    void everyListedVersionIsHeldInTheOrderOfItsNumber() {
        createKeys(PURPOSE, 10, 9, 1);
        store.writeRecord(PURPOSE, new VersionRecord(null, "v9", null));

        KeyRing ring = polled(PURPOSE);

        assertThat(ring.retained(PURPOSE).keySet()).containsExactly("v1", "v9", "v10");
        assertThat(ring.key(PURPOSE, "v10").getEncoded()).isEqualTo(value(10));
    }

    @Test
    void aVersionTheStoreNoLongerListsIsDropped() {
        createKeys(PURPOSE, 1, 2);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", START));
        KeyRing ring = polled(PURPOSE);

        store.writeRecord(PURPOSE, new VersionRecord(null, "v2", START));
        store.deleteKey(PURPOSE, "v1");
        ring.poll();

        assertThat(ring.retained(PURPOSE)).containsOnlyKeys("v2");
        assertThatThrownBy(() -> ring.key(PURPOSE, "v1")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aHeldKeyTheRecordNamesIsKeptWhenTheStoreHasLostIt() {
        createKeys(PURPOSE, 1, 2);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", START));
        KeyRing ring = polled(PURPOSE);

        // A forced start on another server replaces the lost v2
        store.deleteKey(PURPOSE, "v1");
        store.deleteKey(PURPOSE, "v2");
        createKeys(PURPOSE, 3);
        store.writeRecord(PURPOSE, new VersionRecord("v2", "v3", START.plusSeconds(60)));
        ring.poll();

        assertCurrent(ring, 2);
        assertThat(ring.retained(PURPOSE)).containsOnlyKeys("v2", "v3");
    }

    @Test
    void aStoreThatWasLostAndMadeAnewReplacesTheHeldKeys() {
        createKeys(PURPOSE, 1, 2);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", START));
        KeyRing ring = polled(PURPOSE);

        store.deleteKey(PURPOSE, "v1");
        store.deleteKey(PURPOSE, "v2");
        store.removeRecord(PURPOSE);
        ring.poll();
        // A forced start of another server, whose rows name v1 only, makes v2 again
        store.createKey(PURPOSE, "v2", value(22), DataRule.CONVERT);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", START.plusSeconds(60)));
        ring.poll();

        assertThat(ring.key(PURPOSE, "v2").getEncoded()).isEqualTo(value(22));
        assertThat(ring.key(PURPOSE, "v1").getEncoded()).isEqualTo(value(1));
        assertCurrent(ring, 1);
        clock.set(START.plusSeconds(60));
        ring.poll();
        assertThat(ring.current(PURPOSE).key().getEncoded()).isEqualTo(value(22));
    }

    @Test
    void aNewFirstKeyOfALostStoreReplacesTheHeldOne() {
        KeyRing ring = withFirstKey(PURPOSE);

        store.deleteKey(PURPOSE, "v1");
        store.removeRecord(PURPOSE);
        ring.poll();
        clock.advance(POLL);
        store.createKey(PURPOSE, "v1", value(11), DataRule.CONVERT);
        store.writeRecord(PURPOSE, VersionRecord.first());
        ring.poll();

        assertThat(ring.current(PURPOSE).key().getEncoded()).isEqualTo(value(11));
    }

    @Test
    void theRetainedKeysCannotBeChanged() {
        KeyRing ring = withFirstKey(PURPOSE);

        assertThatThrownBy(() -> ring.retained(PURPOSE).clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void fiveSlowRecordsAreReadInParallel() {
        InMemoryKeyStore slow = new InMemoryKeyStore(clock) {
            @Override
            public Optional<StoredRecord> readRecord(String purpose) {
                sleep(200);
                return super.readRecord(purpose);
            }
        };
        KeyRing ring = ring(slow, KeyTimings.defaults(), "a", "b", "c", "d", "e");

        long start = System.nanoTime();
        ring.poll();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(600));
        assertThat(slow.calls()).hasSize(5);
    }

    @Test
    void theWaitCountsFromTheStartOfTheRound() {
        AtomicInteger seconds = new AtomicInteger();
        InMemoryKeyStore slow = new InMemoryKeyStore(clock) {
            @Override
            public Optional<StoredRecord> readRecord(String purpose) {
                clock.advance(Duration.ofSeconds(seconds.get()));
                return super.readRecord(purpose);
            }
        };
        slow.createKey(PURPOSE, "v1", value(1), DataRule.CONVERT);
        slow.writeRecord(PURPOSE, VersionRecord.first());
        KeyRing ring = ring(slow, KeyTimings.defaults(), PURPOSE);

        seconds.set(4);
        assertThat(ring.poll()).isEqualTo(Duration.ofSeconds(26));
        seconds.set(31);
        assertThat(ring.poll()).isEqualTo(Duration.ZERO);
        // A clock set back
        seconds.set(-3600);
        assertThat(ring.poll()).isEqualTo(POLL);
    }

    @Test
    void anUnavailablePurposeIsReportedOnceAfterSixtySeconds() {
        KeyRing ring = withFirstKey(PURPOSE, OTHER);
        List<KeyEvent> events = new CopyOnWriteArrayList<>();
        ring.onEvent(events::add);

        store.fail(PURPOSE, UNREACHABLE);
        pollAt(ring, START);
        pollAt(ring, START.plusSeconds(59));
        assertThat(events).isEmpty();
        pollAt(ring, START.plusSeconds(60));
        assertThat(events).containsExactly(new KeyEvent(KeyEvent.Type.STORE_UNAVAILABLE, PURPOSE, null, null,
                "the last poll of the key store failed", false));
        pollAt(ring, START.plusSeconds(300));
        assertThat(events).hasSize(1);

        store.recover(PURPOSE);
        pollAt(ring, START.plusSeconds(310));
        store.fail(PURPOSE, UNREACHABLE);
        pollAt(ring, START.plusSeconds(340));
        pollAt(ring, START.plusSeconds(399));
        assertThat(events).hasSize(1);
        pollAt(ring, START.plusSeconds(400));
        assertThat(events).hasSize(2);
    }

    @Test
    void aMissingCurrentKeyIsReportedToo() {
        createKeys(PURPOSE, 1);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", START));
        KeyRing ring = ring(store, KeyTimings.defaults(), PURPOSE);
        List<KeyEvent> events = new CopyOnWriteArrayList<>();
        ring.onEvent(events::add);

        pollAt(ring, START);
        pollAt(ring, START.plusSeconds(60));

        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.type()).isEqualTo(KeyEvent.Type.STORE_UNAVAILABLE);
            assertThat(event.reason()).contains("v2");
        });
    }

    @Test
    void aMissingKeyToWriteWithThatIsDeclaredIsNoOutage() {
        List<KeyEvent> events = new CopyOnWriteArrayList<>();
        KeyRing ring = inAForcedStart(Map.of(PURPOSE, Set.of("v1")), events);

        List<ILoggingEvent> log = logged(() -> {
            for (int seconds = 0; seconds <= 70; seconds += 10) {
                clock.set(START.plusSeconds(seconds));
                // Asked at the shorter interval all the same
                assertThat(ring.poll()).isEqualTo(RETRY);
                assertInError(ring, PURPOSE);
            }
            pollAt(ring, SWITCH);
        });

        assertCurrent(ring, 2);
        assertThat(events).isEmpty();
        assertThat(log).extracting(ILoggingEvent::getFormattedMessage).satisfiesExactly(
                line -> assertThat(line).contains("are unavailable", "v1"),
                line -> assertThat(line).contains("are available again"));
    }

    @Test
    void aMissingKeyToWriteWithThatIsNotDeclaredIsReportedAsAnOutage() {
        List<KeyEvent> events = new CopyOnWriteArrayList<>();
        // Another version of the purpose is declared, and this version of another purpose
        KeyRing ring = inAForcedStart(Map.of(PURPOSE, Set.of("v9"), OTHER, Set.of("v1")), events);

        pollAt(ring, START);
        pollAt(ring, START.plusSeconds(59));
        assertThat(events).isEmpty();
        pollAt(ring, START.plusSeconds(60));

        assertThat(events).containsExactly(new KeyEvent(KeyEvent.Type.STORE_UNAVAILABLE, PURPOSE, null, null,
                "the key v1 is not in the key store", false));
    }

    @Test
    void theTimeOfAnOutageStartsWithTheErrorAfterADeclaredMissingKey() {
        KeyEvent outage = new KeyEvent(KeyEvent.Type.STORE_UNAVAILABLE, PURPOSE, null, null,
                "the last poll of the key store failed", false);
        List<KeyEvent> events = new CopyOnWriteArrayList<>();
        KeyRing ring = inAForcedStart(Map.of(PURPOSE, Set.of("v1")), events);
        pollAt(ring, START);

        // Before the switch
        store.fail(PURPOSE, UNREACHABLE);
        pollAt(ring, START.plusSeconds(5));
        pollAt(ring, START.plusSeconds(64));
        assertThat(events).isEmpty();
        pollAt(ring, START.plusSeconds(65));
        assertThat(events).containsExactly(outage);

        // The next one right after the switch, before a poll has found the new key in use
        store.recover(PURPOSE);
        pollAt(ring, START.plusSeconds(74));
        store.fail(PURPOSE, UNREACHABLE);
        pollAt(ring, SWITCH.plusSeconds(1));
        pollAt(ring, SWITCH.plusSeconds(60));
        assertThat(events).hasSize(1);
        pollAt(ring, SWITCH.plusSeconds(61));
        assertThat(events).containsExactly(outage, outage);
    }

    @Test
    void aFailingListenerLeavesTheRoundAlone() {
        KeyRing ring = withFirstKey(PURPOSE, OTHER);
        List<String> reported = new CopyOnWriteArrayList<>();
        ring.onEvent(event -> {
            reported.add(event.purpose());
            throw new IllegalStateException("listener");
        });
        store.fail(PURPOSE, UNREACHABLE);
        store.fail(OTHER, UNREACHABLE);

        pollAt(ring, START);
        clock.set(START.plusSeconds(60));

        assertThat(ring.poll()).isEqualTo(RETRY);
        assertThat(reported).containsExactly(PURPOSE, OTHER);
    }

    @Test
    void aFailingListenerIsLoggedWithoutItsMessage() {
        KeyRing ring = withFirstKey(PURPOSE);
        ring.onEvent(event -> {
            throw new IllegalStateException("Failing row contains (kim)", new SecurityException("kim again"));
        });
        store.fail(PURPOSE, UNREACHABLE);
        pollAt(ring, START);
        clock.set(START.plusSeconds(60));

        List<ILoggingEvent> log = logged(ring::poll);

        // The message of a database can quote a row
        assertThat(log).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).contains("STORE_UNAVAILABLE", "IllegalStateException",
                    "SecurityException", "KeyRingTest").doesNotContain("kim");
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    @Test
    void aFailureAndItsEndAreLoggedOnce() {
        KeyRing ring = withFirstKey(PURPOSE, OTHER);

        List<ILoggingEvent> log = logged(() -> {
            store.fail(PURPOSE, UNREACHABLE);
            ring.poll();
            ring.poll();
            store.recover(PURPOSE);
            ring.poll();
            ring.poll();
        });

        assertThat(log).hasSize(2).allSatisfy(event ->
                assertThat(event.getFormattedMessage()).contains("'encryption'"));
        assertThat(log.get(0).getThrowableProxy().getMessage()).isEqualTo("The store is unreachable");
    }

    @Test
    void aFailedReadAfterTheHookIsLoggedOnce() {
        KeyRing ring = polled(PURPOSE);
        ring.onMissingRecord(purpose -> {
            createFirstKey(purpose);
            store.fail("readRecord encryption", UNREACHABLE);
        });

        List<ILoggingEvent> log = logged(() ->
                assertThatThrownBy(() -> ring.current(PURPOSE)).isInstanceOf(KeyUnavailableException.class));
        assertThat(log).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).contains("'encryption'");
            assertThat(event.getThrowableProxy().getMessage()).isEqualTo("The store is unreachable");
        });

        assertThat(logged(ring::poll)).isEmpty();

        store.recover("readRecord encryption");
        assertThat(ring.poll()).isEqualTo(POLL);
        assertCurrent(ring, 1);
    }

    @Test
    void anotherProblemOfAPurposeInErrorIsLoggedToo() {
        createKeys(PURPOSE, 1);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", START));
        KeyRing ring = ring(store, KeyTimings.defaults(), PURPOSE);

        List<ILoggingEvent> log = logged(() -> {
            ring.poll();
            store.fail(PURPOSE, UNREACHABLE);
            ring.poll();
        });

        assertThat(log).hasSize(2);
        assertThat(log.get(0).getFormattedMessage()).contains("v2");
        assertThat(log.get(1).getThrowableProxy().getMessage()).isEqualTo("The store is unreachable");
    }

    @Test
    void aFailureThatEndsWithoutARecordIsNotLoggedAsAvailable() {
        KeyRing ring = ring(store, KeyTimings.defaults(), PURPOSE);

        List<ILoggingEvent> log = logged(() -> {
            store.fail(PURPOSE, UNREACHABLE);
            ring.poll();
            store.recover(PURPOSE);
            ring.poll();
        });

        assertThat(ring.available(PURPOSE)).isFalse();
        assertThat(log).singleElement().satisfies(event ->
                assertThat(event.getThrowableProxy().getMessage()).isEqualTo("The store is unreachable"));
    }

    @Test
    void theHookMakesTheFirstKeyInTheThreadThatAsksForIt() {
        KeyRing ring = polled(PURPOSE);
        List<Thread> hookThreads = new CopyOnWriteArrayList<>();
        ring.onMissingRecord(purpose -> {
            hookThreads.add(Thread.currentThread());
            createFirstKey(purpose);
        });

        assertCurrent(ring, 1);
        assertCurrent(ring, 1);

        assertThat(hookThreads).containsExactly(Thread.currentThread());
        assertThat(ring.record(PURPOSE)).contains(VersionRecord.first());
    }

    @Test
    void theHookRunsOnceAtATime() throws Exception {
        KeyRing ring = polled(PURPOSE);
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        ring.onMissingRecord(purpose -> {
            runs.incrementAndGet();
            running.countDown();
            awaitUpTo(goOn, 5000);
            createFirstKey(purpose);
        });

        List<Future<VersionedKey>> results = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            results.add(threads.submit(() -> ring.current(PURPOSE)));
        }
        running.await();
        // A round does not wait for the hook
        assertThat(ring.poll()).isEqualTo(POLL);
        assertThat(ring.available(PURPOSE)).isFalse();
        goOn.countDown();

        for (Future<VersionedKey> result : results) {
            assertThat(result.get(5, TimeUnit.SECONDS).version()).isEqualTo("v1");
        }
        assertThat(runs).hasValue(1);
    }

    @Test
    void aHookThatNeedsTheKeyItIsToMakeIsRefused() {
        KeyRing ring = polled(PURPOSE);
        AtomicInteger runs = new AtomicInteger();
        ring.onMissingRecord(purpose -> {
            runs.incrementAndGet();
            ring.current(purpose);
        });

        assertThatThrownBy(() -> ring.current(PURPOSE)).isInstanceOf(KeyUnavailableException.class);
        assertThat(runs).hasValue(1);
    }

    @Test
    void theErrorOfTheHookReachesTheCaller() {
        KeyRing ring = polled(PURPOSE);
        IllegalStateException refusal = new IllegalStateException("The key store is lost");
        ring.onMissingRecord(purpose -> {
            throw refusal;
        });

        assertThatThrownBy(() -> ring.current(PURPOSE)).isSameAs(refusal);
    }

    @Test
    void theHookDoesNotRunWhileTheStoreCannotBeRead() {
        KeyRing ring = polled(PURPOSE);
        AtomicInteger runs = new AtomicInteger();
        ring.onMissingRecord(purpose -> runs.incrementAndGet());

        store.fail(PURPOSE, UNREACHABLE);
        ring.poll();

        assertInError(ring, PURPOSE);
        assertThat(runs).hasValue(0);
    }

    @Test
    void aPurposeWithoutARecordIsUnavailableAndNoFailure() {
        KeyRing ring = ring(store, KeyTimings.defaults(), PURPOSE);
        List<KeyEvent> events = new CopyOnWriteArrayList<>();
        ring.onEvent(events::add);

        assertThat(ring.poll()).isEqualTo(POLL);
        assertInError(ring, PURPOSE);

        pollAt(ring, START.plusSeconds(60));
        assertThat(events).isEmpty();
    }

    @Test
    void anOlderReadDoesNotReplaceANewerOne() throws Exception {
        CountDownLatch oldAnswer = new CountDownLatch(1);
        CountDownLatch newerRead = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        InMemoryKeyStore overtaken = new InMemoryKeyStore(clock) {
            @Override
            public Optional<StoredRecord> readRecord(String purpose) {
                int read = reads.incrementAndGet();
                Optional<StoredRecord> answer = super.readRecord(purpose);
                if (read == 2) {
                    oldAnswer.countDown();
                    // Ends early only when another read of the purpose gets past this one
                    awaitUpTo(newerRead, 300);
                }
                return answer;
            }
        };
        KeyRing ring = ring(overtaken, KeyTimings.defaults(), PURPOSE);
        ring.poll();
        ring.onMissingRecord(purpose -> {
            overtaken.createKey(purpose, "v1", value(1), DataRule.CONVERT);
            overtaken.createRecord(purpose, VersionRecord.first());
        });

        Future<Duration> round = threads.submit(ring::poll);
        oldAnswer.await();
        assertCurrent(ring, 1);
        newerRead.countDown();
        round.get(5, TimeUnit.SECONDS);

        assertThat(reads).hasValue(3);
        assertThat(ring.record(PURPOSE)).contains(VersionRecord.first());
        assertThat(ring.available(PURPOSE)).isTrue();
    }

    @Test
    void theThreadGoesOnAfterErrorsOfTheStoreAndOfTheListener() {
        KeyTimings fast = new KeyTimings(Duration.ofMillis(5), Duration.ofMillis(5), Duration.ofMillis(5),
                Duration.ofSeconds(35), Duration.ofSeconds(60), Duration.ofSeconds(25), Duration.ZERO);
        store.fail(PURPOSE, new IllegalStateException("not a store exception"));
        KeyRing ring = ring(store, fast, PURPOSE);
        AtomicInteger events = new AtomicInteger();
        ring.onEvent(event -> {
            // The second one is no RuntimeException and ends the round
            if (events.incrementAndGet() == 1) {
                throw new IllegalStateException("listener");
            }
            throw new AssertionError("listener");
        });

        ring.start();
        for (int failures = 1; failures <= 2; failures++) {
            await().untilAtomic(events, equalTo(failures));
            store.recover(PURPOSE);
            createKeys(PURPOSE, 1);
            store.createRecord(PURPOSE, VersionRecord.first());
            await().until(() -> ring.available(PURPOSE));
            store.fail(PURPOSE, UNREACHABLE);
        }

        await().until(() -> !ring.available(PURPOSE));
    }

    @Test
    void closeEndsTheThreads() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        InMemoryKeyStore stuck = new InMemoryKeyStore(clock) {
            @Override
            public Optional<StoredRecord> readRecord(String purpose) {
                reading.countDown();
                sleep(60_000);
                return super.readRecord(purpose);
            }
        };
        KeyRing ring = ring(stuck, KeyTimings.defaults(), PURPOSE, OTHER);
        ring.start();
        reading.await();
        assertThat(ringThreads()).isNotEmpty().allMatch(Thread::isDaemon);

        List<ILoggingEvent> log = logged(() -> {
            ring.close();
            await().atMost(Duration.ofSeconds(2)).until(() -> ringThreads().isEmpty());
        });

        // The reads that close() interrupts are no failure of the store
        assertThat(log).isEmpty();
    }

    @Test
    void aDeclaredMissingVersionHasItsOwnError() {
        createKeys(PURPOSE, 2);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", START));
        createFirstKey(OTHER);
        KeyRing ring = declaring(Map.of(PURPOSE, Set.of("v1", "v9")), PURPOSE, OTHER);

        // Below the current version and above it
        for (String version : List.of("v1", "v9")) {
            assertThatThrownBy(() -> ring.key(PURPOSE, version))
                    .isExactlyInstanceOf(KeyDeclaredMissingException.class)
                    .hasMessageContaining("'" + PURPOSE + "'")
                    .hasMessageContaining(version);
        }
        // Declared for one purpose only
        assertThatThrownBy(() -> ring.key(OTHER, "v9")).isExactlyInstanceOf(IllegalArgumentException.class);

        store.fail(PURPOSE, UNREACHABLE);
        ring.poll();

        assertThatThrownBy(() -> ring.key(PURPOSE, "v1")).isInstanceOf(KeyUnavailableException.class);
    }

    @Test
    void aDeclaredVersionThatIsBackIsReadNormally() {
        createKeys(PURPOSE, 2);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", START));
        KeyRing ring = declaring(Map.of(PURPOSE, Set.of("v1")), PURPOSE);
        assertThatThrownBy(() -> ring.key(PURPOSE, "v1")).isInstanceOf(KeyDeclaredMissingException.class);

        createKeys(PURPOSE, 1);
        ring.poll();

        assertThat(ring.key(PURPOSE, "v1").getEncoded()).isEqualTo(value(1));
    }

    @Test
    void anUndeclaredMissingVersionStaysAnError() {
        createKeys(PURPOSE, 3);
        store.writeRecord(PURPOSE, new VersionRecord("v2", "v3", START));
        KeyRing ring = declaring(Map.of(PURPOSE, Set.of("v1")), PURPOSE);

        assertThatThrownBy(() -> ring.key(PURPOSE, "v2"))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("No key v2 for purpose 'encryption'");
    }

    /** What the ring logs while an action runs. */
    private static List<ILoggingEvent> logged(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(KeyRing.class);
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        logger.addAppender(log);
        try {
            action.run();
        } finally {
            logger.detachAppender(log);
        }
        return log.list;
    }

    private static List<Thread> ringThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith("simplix-key-"))
                .toList();
    }

    private KeyRing ring(KeyStore keyStore, KeyTimings timings, String... purposes) {
        KeyRing ring = new KeyRing(keyStore, List.of(purposes), timings, clock, Map.of());
        rings.add(ring);
        return ring;
    }

    private KeyRing declaring(Map<String, Set<String>> allowMissing, String... purposes) {
        KeyRing ring = new KeyRing(store, List.of(purposes), KeyTimings.defaults(), clock, allowMissing);
        rings.add(ring);
        ring.poll();
        return ring;
    }

    /** A ring that has not polled yet, after another server or this one has replaced the lost v1 by v2. */
    private KeyRing inAForcedStart(Map<String, Set<String>> allowMissing, List<KeyEvent> events) {
        createKeys(PURPOSE, 2);
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", SWITCH));
        KeyRing ring = new KeyRing(store, List.of(PURPOSE), KeyTimings.defaults(), clock, allowMissing);
        rings.add(ring);
        ring.onEvent(events::add);
        return ring;
    }

    private KeyRing polled(String... purposes) {
        KeyRing ring = ring(store, KeyTimings.defaults(), purposes);
        ring.poll();
        return ring;
    }

    private KeyRing withFirstKey(String... purposes) {
        for (String purpose : purposes) {
            createFirstKey(purpose);
        }
        return polled(purposes);
    }

    private void createFirstKey(String purpose) {
        createKeys(purpose, 1);
        store.createRecord(purpose, VersionRecord.first());
    }

    /** Stores a key per number, made of that number. */
    private void createKeys(String purpose, int... numbers) {
        for (int number : numbers) {
            store.createKey(purpose, "v" + number, value(number), DataRule.CONVERT);
        }
    }

    private void pollAt(KeyRing ring, Instant now) {
        clock.set(now);
        ring.poll();
    }

    private static void assertCurrent(KeyRing ring, int number) {
        VersionedKey current = ring.current(PURPOSE);
        assertThat(current.version()).isEqualTo("v" + number);
        assertThat(current.key().getEncoded()).isEqualTo(value(number));
    }

    private static void assertInError(KeyRing ring, String purpose) {
        assertThat(ring.available(purpose)).isFalse();
        assertThatThrownBy(() -> ring.current(purpose)).isInstanceOf(KeyUnavailableException.class);
        assertThatThrownBy(() -> ring.key(purpose, "v1")).isInstanceOf(KeyUnavailableException.class);
        assertThatThrownBy(() -> ring.retained(purpose)).isInstanceOf(KeyUnavailableException.class);
    }

    private static byte[] value(int number) {
        byte[] value = new byte[32];
        Arrays.fill(value, (byte) number);
        return value;
    }

    private static void sleep(long millis) {
        awaitUpTo(new CountDownLatch(1), millis);
    }

    private static void awaitUpTo(CountDownLatch latch, long millis) {
        try {
            latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
