package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionAutoConfiguration;
import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import dev.simplecore.simplix.encryption.service.EncryptionService;
import dev.simplecore.simplix.encryption.service.EncryptionService.EncryptedData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Keys of servers that share a bucket, through a rotation, a conversion, a deletion and a restore. It
 * needs the server and the variables of {@link S3KeyStoreEndToEndTest} and is skipped without them.
 */
@EnabledIfEnvironmentVariable(named = "SIMPLIX_S3_E2E_ENDPOINT", matches = ".+")
class TwoServersEndToEndTest {

    private static final String PURPOSE = "encryption";
    private static final Duration DAY = Duration.ofHours(24);
    private static final Consumer<KeyEvent> NO_LISTENER = event -> { };
    private static final Supplier<List<KeyUsage>> NO_USAGES = List::of;

    private EndToEndBuckets buckets;
    private String bucket;

    @BeforeEach
    void setUp() {
        buckets = new EndToEndBuckets();
        bucket = buckets.createForKeys();
    }

    @AfterEach
    void removeBuckets() {
        if (buckets != null) {
            buckets.close();
        }
    }

    /**
     * A machine may stop for any time at any point here, so no server is expected to be on time. What
     * holds at any pace is that it refuses instead of writing with a version it should no longer use.
     */
    @Test
    void aServerWithoutItsStoreDuringARotationWritesNothingTheOtherCannotRead() throws Exception {
        try (Server healthy = new Server(); Server cutOff = new Server()) {
            await().until(() -> healthy.wrote("v1") && cutOff.wrote("v1"));

            cutOff.storeFailure = new KeyStoreException("Cut off");
            KeyRotation rotation = KeyRotation.create(settings(), healthy.store);
            Instant switchAt = rotation.rotate(rotation.next(PURPOSE, "v1")).switchAt();
            await().atMost(Duration.ofSeconds(60)).until(() -> healthy.wrote("v2")
                    && cutOff.hasAttempt(attempt -> attempt.startedAt().isAfter(switchAt)));
            List<Attempt> whileCutOff = List.copyOf(cutOff.attempts);
            cutOff.storeFailure = null;
            await().atMost(Duration.ofSeconds(60)).until(() -> cutOff.wrote("v2"));
            healthy.stopWriting();
            cutOff.stopWriting();

            for (Server server : List.of(healthy, cutOff)) {
                assertThat(server.attempts).allSatisfy(attempt -> {
                    if (attempt.failure() != null) {
                        assertThat(attempt.failure()).isInstanceOf(KeyUnavailableException.class);
                    } else if (attempt.version().equals("v1")) {
                        assertThat(attempt.startedAt()).isBefore(switchAt);
                    } else {
                        assertThat(attempt.version()).isEqualTo("v2");
                        assertThat(attempt.endedAt()).isAfterOrEqualTo(switchAt);
                    }
                });
            }
            assertThat(whileCutOff).extracting(Attempt::version).contains("v1").doesNotContain("v2");
            healthy.written().forEach(attempt -> assertThat(cutOff.read(attempt.data())).isEqualTo(attempt.text()));
            cutOff.written().forEach(attempt -> assertThat(healthy.read(attempt.data())).isEqualTo(attempt.text()));
        }
    }

    @Test
    void theLifeOfAKeyFromItsCreationToItsRestore() {
        // The keys get their time from the server, which cannot be moved
        SettableClock clock = new SettableClock(Instant.now());
        Map<String, DataRule> rules = Map.of(PURPOSE, DataRule.CONVERT);
        KeyTimings timings = KeyTimings.defaults();
        SecureRandom random = new SecureRandom();
        try (S3KeyStore store = (S3KeyStore) KeyStores.create(settings());
             KeyRing ring = new KeyRing(store, List.of(PURPOSE), timings, clock, Map.of())) {
            EncryptionService service = new EncryptionService(new RotatingKeyProvider(ring));
            Table table = new Table(service);
            KeyRotation rotation = new KeyRotation(store, rules, timings, Duration.ofDays(90), clock, random);
            KeyMaintenance maintenance = new KeyMaintenance(store, rules, () -> List.of(table),
                    new KeyMaintenance.Settings(DAY, 2), clock, NO_LISTENER);

            new KeyBootstrap(store, rules, () -> List.of(table), Map.of(), timings, clock, random, NO_LISTENER)
                    .ensureFirstKey(PURPOSE);
            ring.poll();
            for (int row = 1; row <= 5; row++) {
                table.rows.put("row-" + row, service.encrypt("text of row-" + row).getData());
            }
            String backup = service.encrypt("in a backup").getData();
            assertThat(table.countByVersion()).isEqualTo(Map.of("v1", 5L));

            // By schedule
            assertThat(rotation.due(PURPOSE)).isEmpty();
            clock.advance(Duration.ofDays(91));
            KeyRotation.Change change = rotation.due(PURPOSE).orElseThrow();
            assertThat(change).isEqualTo(new KeyRotation.Change(PURPOSE, "v1", "v2"));
            assertRotated(rotation, change, maintenance, clock, ring, table);

            // On demand
            assertRotated(rotation, rotation.next(PURPOSE, "v2"), maintenance, clock, ring, table);
            assertThat(store.listVersions(PURPOSE)).containsExactly("v3");
            assertThatThrownBy(() -> service.decrypt(backup)).hasStackTraceContaining("No key v1");

            KeyRestore restore = new KeyRestore(store, rules);
            restore.restore(PURPOSE, "v1");
            ring.poll();
            assertThat(service.decrypt(backup)).isEqualTo("in a backup");
            assertThat(store.readRuleTag(PURPOSE, "v1")).contains("convert");

            VersionRecord record = store.readRecord(PURPOSE).orElseThrow().parsed();
            buckets.client().deleteObject(request -> request.bucket(bucket).key("keys/" + PURPOSE + "/version"));
            ring.poll();
            assertThat(ring.available(PURPOSE)).isFalse();
            assertThat(restore.restoreRecord(PURPOSE)).isEqualTo(record);
            ring.poll();
            assertThat(service.encrypt("new").getKeyVersion()).isEqualTo("v3");
        }
    }

    @Test
    void aContextKeepsItsKeysInTheBucketAndClosesItsClient() {
        AtomicReference<KeyStore> store = new AtomicReference<>();
        String prefix = "simplix.encryption.rotating.";
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SimpliXEncryptionAutoConfiguration.class))
                .withPropertyValues("simplix.encryption.provider=rotating", prefix + "store=s3",
                        prefix + "s3.endpoint=" + EndToEndBuckets.ENDPOINT, prefix + "s3.bucket=" + bucket,
                        prefix + "s3.access-key=" + EndToEndBuckets.ACCESS_KEY,
                        prefix + "s3.secret-key=" + EndToEndBuckets.SECRET_KEY)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    store.set(context.getBean(KeyStore.class));
                    assertThat(store.get().listVersions(PURPOSE)).containsExactly("v1");
                    assertThat(context.getBean(EncryptionService.class).encrypt("text").getKeyVersion())
                            .isEqualTo("v1");
                });

        assertThatThrownBy(() -> store.get().listVersions(PURPOSE)).as("The client is closed")
                .isInstanceOf(RuntimeException.class);
    }

    /** Rotates, converts the rows after the switch and deletes the old key a day later. */
    private static void assertRotated(KeyRotation rotation, KeyRotation.Change change, KeyMaintenance maintenance,
                                      SettableClock clock, KeyRing ring, Table table) {
        rotation.rotate(change);
        ring.poll();
        assertThat(ring.current(PURPOSE).version()).isEqualTo(change.from());
        assertThat(maintenance.run(PURPOSE, () -> false).state()).isEqualTo(KeyMaintenance.State.NOT_STARTED);

        clock.advance(KeyTimings.defaults().switchDelay());
        ring.poll();
        KeyMaintenance.Report converted = maintenance.run(PURPOSE, () -> false);
        assertThat(converted.error()).isNull();
        assertThat(converted.converted()).isEqualTo(5);
        assertThat(converted.deleted()).isEmpty();
        assertThat(table.countByVersion()).isEqualTo(Map.of(change.to(), 5L));

        clock.advance(DAY);
        ring.poll();
        KeyMaintenance.Report deleted = maintenance.run(PURPOSE, () -> false);
        assertThat(deleted.error()).isNull();
        assertThat(deleted.deleted()).containsExactly(change.from());
        ring.poll();
        table.rows.forEach((id, data) -> assertThat(table.service.decrypt(data)).isEqualTo("text of " + id));
    }

    private Rotating settings() {
        Rotating settings = new Rotating();
        settings.setStore(Rotating.Store.S3);
        settings.getS3().setEndpoint(EndToEndBuckets.ENDPOINT);
        settings.getS3().setBucket(bucket);
        settings.getS3().setAccessKey(EndToEndBuckets.ACCESS_KEY);
        settings.getS3().setSecretKey(EndToEndBuckets.SECRET_KEY);
        settings.setPollInterval(Duration.ofMillis(200));
        settings.setRetryInterval(Duration.ofMillis(200));
        settings.setReferenceTime(Duration.ofSeconds(4));
        settings.setClockMargin(Duration.ofMillis(500));
        settings.setSwitchDelay(Duration.ofMillis(4500));
        return settings;
    }

    /**
     * One attempt to write.
     *
     * @param version Version written with; null when the attempt failed
     */
    private record Attempt(Instant startedAt, Instant endedAt, String text, String data, String version,
                           RuntimeException failure) {
    }

    /** A server that writes without a break, from its start until it is told to stop. */
    private final class Server implements AutoCloseable {

        private final S3KeyStore s3 = (S3KeyStore) KeyStores.create(settings());
        private final KeyStore store = failing(s3);
        private final KeyRing ring;
        private final EncryptionService service;
        private final List<Attempt> attempts = new CopyOnWriteArrayList<>();
        private final Thread writer = new Thread(this::write, "e2e-writer");
        private volatile boolean stopped;

        /** Thrown by every call of the store; null while the store can be reached. */
        private volatile KeyStoreException storeFailure;

        Server() {
            KeyBootstrap bootstrap = KeyBootstrap.create(settings(), store, NO_USAGES, NO_LISTENER);
            ring = KeyRing.create(settings(), store, bootstrap, NO_LISTENER);
            service = new EncryptionService(new RotatingKeyProvider(ring));
            bootstrap.start(ring);
            writer.start();
        }

        private KeyStore failing(KeyStore target) {
            return (KeyStore) Proxy.newProxyInstance(KeyStore.class.getClassLoader(),
                    new Class<?>[] {KeyStore.class}, (proxy, method, arguments) -> {
                        KeyStoreException failure = storeFailure;
                        if (failure != null) {
                            throw failure;
                        }
                        try {
                            return method.invoke(target, arguments);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }

        private void write() {
            for (int number = 1; !stopped; number++) {
                String text = "text " + number;
                Instant start = Instant.now();
                try {
                    EncryptedData encrypted = service.encrypt(text);
                    attempts.add(new Attempt(start, Instant.now(), text, encrypted.getData(),
                            encrypted.getKeyVersion(), null));
                } catch (RuntimeException e) {
                    attempts.add(new Attempt(start, Instant.now(), text, null, null, e));
                }
                pause();
            }
        }

        private void pause() {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        boolean hasAttempt(Predicate<Attempt> condition) {
            return attempts.stream().anyMatch(condition);
        }

        boolean wrote(String version) {
            return hasAttempt(attempt -> version.equals(attempt.version()));
        }

        List<Attempt> written() {
            return attempts.stream().filter(attempt -> attempt.failure() == null).toList();
        }

        /** Reads a value, again as long as this server is late with its polls. */
        String read(String data) {
            return await().pollDelay(Duration.ZERO).atMost(Duration.ofSeconds(60))
                    .ignoreException(KeyUnavailableException.class)
                    .until(() -> service.decrypt(data), Objects::nonNull);
        }

        void stopWriting() throws InterruptedException {
            stopped = true;
            writer.join();
        }

        @Override
        public void close() throws InterruptedException {
            stopWriting();
            ring.close();
            s3.close();
        }
    }

    /** Rows of encrypted values by their IDs. */
    private static final class Table implements KeyUsage {

        private final EncryptionService service;
        private final TreeMap<String, String> rows = new TreeMap<>();

        Table(EncryptionService service) {
            this.service = service;
        }

        @Override
        public String name() {
            return "table";
        }

        @Override
        public String purpose() {
            return PURPOSE;
        }

        @Override
        public Map<String, Long> countByVersion() {
            return rows.values().stream()
                    .collect(Collectors.groupingBy(service::getKeyVersion, Collectors.counting()));
        }

        @Override
        public Batch convert(String toVersion, String afterId, int limit) {
            List<String> ids = (afterId == null ? rows : rows.tailMap(afterId, false)).entrySet().stream()
                    .filter(row -> !service.getKeyVersion(row.getValue()).equals(toVersion))
                    .map(Map.Entry::getKey)
                    .limit(limit)
                    .toList();
            ids.forEach(id -> rows.computeIfPresent(id, (key, data) -> service.reencrypt(data).getData()));
            return new Batch(ids.size() < limit ? null : ids.get(ids.size() - 1), ids.size(), List.of());
        }
    }
}
