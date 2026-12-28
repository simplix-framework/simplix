package dev.simplecore.simplix.encryption.rotating;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FileKeyStoreTest extends KeyStoreContract {

    private static final Duration RECOVERY = Duration.ofDays(30);

    @TempDir
    Path temp;

    private final MovableClock clock = new MovableClock();
    private Path directory;
    private FileKeyStore store;

    @BeforeEach
    void setUp() {
        directory = temp.resolve("store");
        store = new FileKeyStore(directory, RECOVERY, clock);
    }

    @Override
    KeyStore store() {
        return store;
    }

    @Override
    void writeRawRecord(String purpose, String content) throws IOException {
        Path purposeDirectory = Files.createDirectories(directory.resolve("keys").resolve(purpose));
        Files.writeString(purposeDirectory.resolve("version"), content, StandardCharsets.UTF_8);
    }

    @Test
    void verifyAcceptsANewDirectory() {
        store.verify();

        assertThat(directory).isEmptyDirectory();
    }

    @Test
    void verifyRefusesADirectoryThatCannotBeWritten() throws IOException {
        assumePosix();
        store.createKey("encryption", "v1", value(1), DataRule.CONVERT);
        for (Path unwritable : List.of(directory, directory.resolve("keys/encryption"))) {
            Files.setPosixFilePermissions(unwritable, PosixFilePermissions.fromString("r-x------"));
            try {
                // A privileged user writes regardless of the permissions
                assumeTrue(!Files.isWritable(unwritable));

                assertThatThrownBy(store::verify)
                        .isInstanceOf(KeyStoreException.class)
                        .hasMessageContaining(unwritable.toString());
            } finally {
                Files.setPosixFilePermissions(unwritable, PosixFilePermissions.fromString("rwx------"));
            }
        }
    }

    @Test
    void anUnreadableKeyIsAnErrorNotAMissingKey() throws IOException {
        assumePosix();
        store.createKey("encryption", "v1", value(1), DataRule.CONVERT);
        Path key = directory.resolve("keys/encryption/v1");
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("---------"));
        assumeTrue(!Files.isReadable(key));

        assertThatThrownBy(() -> store.readKey("encryption", "v1"))
                .isInstanceOf(KeyStoreException.class)
                .hasMessageContaining("encryption")
                .hasMessageContaining("v1");
    }

    @Test
    void aLeftoverTemporaryFileIsNeitherListedNorRead() throws IOException {
        store.createKey("encryption", "v1", value(1), DataRule.CONVERT);
        Path purposeDirectory = directory.resolve("keys/encryption");
        Files.write(purposeDirectory.resolve(".tmp-123"), value(9));

        assertThat(store.listVersions("encryption")).containsExactly("v1");
        assertThat(store.readRecord("encryption")).isEmpty();
        assertThat(store.retainedRecords("encryption")).isEmpty();
    }

    @Test
    void valuesDeletedLongerThanTheRecoveryPeriodAreNotRetained() throws IOException {
        store.createRecord("encryption", VersionRecord.first());
        store.replaceRecord("encryption", VersionRecord.first(),
                store.readRecord("encryption").orElseThrow().etag());
        store.createKey("encryption", "v1", value(1), DataRule.CONVERT);
        store.deleteKey("encryption", "v1");

        clock.advance(RECOVERY.minusMinutes(1));
        assertThat(store.retainedValues("encryption", "v1")).hasSize(1);
        assertThat(store.retainedRecords("encryption")).hasSize(1);

        clock.advance(Duration.ofMinutes(1).plusSeconds(1));
        assertThat(store.retainedValues("encryption", "v1")).isEmpty();
        assertThat(store.retainedRecords("encryption")).isEmpty();

        store.createKey("encryption", "v2", value(2), DataRule.CONVERT);
        store.deleteKey("encryption", "v2");
        try (Stream<Path> files = Files.list(directory.resolve("keys/encryption/.deleted"))) {
            assertThat(files.map(file -> file.getFileName().toString()))
                    .singleElement().asString().startsWith("v2.");
        }
    }

    @Test
    void deletionsInTheSameMillisecondOverwriteNothing() {
        clock.stop();
        for (int i = 1; i <= 3; i++) {
            store.createKey("encryption", "v1", value(i), DataRule.CONVERT);
            store.deleteKey("encryption", "v1");
        }

        assertThat(store.retainedValues("encryption", "v1")).containsExactly(value(3), value(2), value(1));
    }

    @Test
    void timesAreThoseOfTheClockAndSurviveARestart() {
        clock.stop();
        clock.advance(Duration.ofDays(-100));
        Instant written = clock.instant();
        store.createRecord("encryption", VersionRecord.first());
        store.createKey("encryption", "v1", value(1), DataRule.CONVERT);

        KeyStore restarted = new FileKeyStore(directory, RECOVERY, Clock.systemUTC());

        assertThat(restarted.readRecord("encryption").orElseThrow().writtenAt()).isEqualTo(written);
        assertThat(restarted.readKey("encryption", "v1").orElseThrow().createdAt()).isEqualTo(written);
    }

    @Test
    void twoStoresOverOneDirectoryReplaceARecordOnce() throws Exception {
        KeyStore other = new FileKeyStore(directory, RECOVERY, clock);
        store.createRecord("encryption", VersionRecord.first());
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 2; round <= 30; round++) {
                String etag = store.readRecord("encryption").orElseThrow().etag();
                VersionRecord next = new VersionRecord(null, "v" + round, null);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> results = Stream.of(store, other)
                        .map(writer -> executor.submit(() -> {
                            start.await();
                            return writer.replaceRecord("encryption", next, etag);
                        }))
                        .toList();
                start.countDown();

                assertThat(List.of(results.get(0).get(), results.get(1).get()))
                        .containsExactlyInAnyOrder(true, false);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void filesAreReadableByTheOwnerOnly() throws IOException {
        assumePosix();
        store.createRecord("encryption", VersionRecord.first());
        store.replaceRecord("encryption", VersionRecord.first(),
                store.readRecord("encryption").orElseThrow().etag());
        store.createKey("encryption", "v1", value(1), DataRule.CONVERT);
        store.createKey("encryption", "v2", value(2), DataRule.CONVERT);
        store.deleteKey("encryption", "v1");

        try (Stream<Path> paths = Files.walk(directory)) {
            List<Path> all = paths.toList();
            assertThat(all).filteredOn(Files::isRegularFile).hasSizeGreaterThanOrEqualTo(5);
            for (Path path : all) {
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
                        .as(path.toString())
                        .isEqualTo(Files.isDirectory(path) ? "rwx------" : "rw-------");
            }
        }
    }

    @Test
    void aStoredKeyDoesNotPrintItsValue() {
        store.createKey("encryption", "v1", value(65), DataRule.CONVERT);

        assertThat(store.readKey("encryption", "v1").orElseThrow().toString())
                .contains("createdAt")
                .doesNotContain("65, 65", "QUFB", "[B@");
    }

    private void assumePosix() {
        assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
    }

    /** The system clock, shifted or stopped by the test. */
    private static final class MovableClock extends Clock {

        private Duration offset = Duration.ZERO;
        private Instant stoppedAt;

        void advance(Duration duration) {
            offset = offset.plus(duration);
        }

        void stop() {
            stoppedAt = Instant.now();
        }

        @Override
        public Instant instant() {
            return (stoppedAt != null ? stoppedAt : Instant.now()).plus(offset);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
