package dev.simplecore.simplix.encryption.rotating;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Key store in a local directory.
 *
 * <pre>
 * keys/&lt;purpose&gt;/version                    version record
 * keys/&lt;purpose&gt;/v&lt;n&gt;                       key
 * keys/&lt;purpose&gt;/v&lt;n&gt;.data-rule             rule tag of the key
 * keys/&lt;purpose&gt;/.deleted/&lt;name&gt;.&lt;millis&gt;   deleted keys and replaced records
 * </pre>
 *
 * Files and directories are readable by their owner only where the file system has POSIX
 * permissions. The directory must be on a file system that has hard links.
 */
public class FileKeyStore implements KeyStore {

    private static final String RECORD = "version";
    private static final String DELETED = ".deleted";
    private static final String RULE_SUFFIX = ".data-rule";
    private static final Pattern RETAINED = Pattern.compile("(version|v[1-9][0-9]*)\\.([0-9]+)");

    /**
     * A file lock excludes other processes only and fails between the threads of one JVM, so the
     * stores of one JVM take turns here first.
     */
    private static final Map<Path, Lock> LOCKS = new ConcurrentHashMap<>();

    private final Path directory;
    private final Duration recovery;
    private final Clock clock;

    /**
     * @param directory Directory of the store, created when it does not exist
     * @param recovery  How long deleted keys and replaced records stay recoverable
     * @param clock     Gives the time of writes and deletions
     */
    public FileKeyStore(Path directory, Duration recovery, Clock clock) {
        this.directory = directory;
        this.recovery = recovery;
        this.clock = clock;
    }

    @Override
    public void verify() {
        try {
            createDirectories(directory);
            verifyDirectory(directory);
            Path keys = directory.resolve("keys");
            if (Files.exists(keys)) {
                verifyDirectory(keys);
                for (Path purpose : list(keys)) {
                    if (Files.isDirectory(purpose)) {
                        verifyDirectory(purpose);
                    }
                }
            }
        } catch (IOException e) {
            throw new KeyStoreException("Cannot use the key store directory " + directory + ": " + e, e);
        }
    }

    private void verifyDirectory(Path target) throws IOException {
        list(target);
        try {
            Files.delete(Files.createTempFile(target, ".tmp-", ""));
        } catch (IOException e) {
            throw new KeyStoreException("Cannot write to the key store directory " + target, e);
        }
    }

    @Override
    public Optional<StoredRecord> readRecord(String purpose) {
        Path file = purposeDirectory(purpose).resolve(RECORD);
        try {
            // The time is read before the content: a write in between then pairs new content with an
            // old time, which a later read tells apart, and never old content with a new time
            Instant writtenAt = Files.getLastModifiedTime(file).toInstant();
            byte[] content = Files.readAllBytes(file);
            return Optional.of(new StoredRecord(
                    new String(content, StandardCharsets.UTF_8), etag(content), writtenAt));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw failure("read the version record", purpose, null, e);
        }
    }

    @Override
    public boolean createRecord(String purpose, VersionRecord record) {
        Path purposeDirectory = purposeDirectory(purpose);
        try {
            createDirectories(purposeDirectory);
            return create(purposeDirectory.resolve(RECORD), record.toJson().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw failure("create the version record", purpose, null, e);
        }
    }

    @Override
    public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
        Path purposeDirectory = purposeDirectory(purpose);
        Path file = purposeDirectory.resolve(RECORD);
        try {
            if (Files.notExists(file)) {
                return false;
            }
            return locked(purposeDirectory, () -> {
                Optional<byte[]> content = readIfPresent(file);
                if (content.isEmpty() || !etag(content.get()).equals(etag)) {
                    return false;
                }
                retain(file);
                replace(file, record.toJson().getBytes(StandardCharsets.UTF_8));
                return true;
            });
        } catch (IOException e) {
            throw failure("replace the version record", purpose, null, e);
        }
    }

    @Override
    public List<String> listVersions(String purpose) {
        try {
            return list(purposeDirectory(purpose)).stream()
                    .map(file -> file.getFileName().toString())
                    .filter(name -> VersionRecord.VERSION.matcher(name).matches())
                    // Without leading zeros the longer number is the higher one
                    .sorted(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()))
                    .toList();
        } catch (NoSuchFileException e) {
            return List.of();
        } catch (IOException e) {
            throw failure("list the keys", purpose, null, e);
        }
    }

    @Override
    public Optional<StoredKey> readKey(String purpose, String version) {
        Path file = purposeDirectory(purpose).resolve(version);
        try {
            Instant createdAt = Files.getLastModifiedTime(file).toInstant();
            return Optional.of(new StoredKey(Files.readAllBytes(file), createdAt));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw failure("read the key", purpose, version, e);
        }
    }

    @Override
    public boolean createKey(String purpose, String version, byte[] value, DataRule rule) {
        Path purposeDirectory = purposeDirectory(purpose);
        Path file = purposeDirectory.resolve(version);
        Path tag = purposeDirectory.resolve(version + RULE_SUFFIX);
        try {
            createDirectories(purposeDirectory);
            return locked(purposeDirectory, () -> {
                if (Files.exists(file)) {
                    return false;
                }
                // A tag without a key must not end up beside the new key, also after a crash here
                Files.deleteIfExists(tag);
                if (!create(file, value)) {
                    return false;
                }
                replace(tag, rule.tag().getBytes(StandardCharsets.UTF_8));
                return true;
            });
        } catch (IOException e) {
            throw failure("create the key", purpose, version, e);
        }
    }

    @Override
    public Optional<String> readRuleTag(String purpose, String version) {
        try {
            return readIfPresent(purposeDirectory(purpose).resolve(version + RULE_SUFFIX))
                    .map(content -> new String(content, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw failure("read the rule tag", purpose, version, e);
        }
    }

    @Override
    public void deleteKey(String purpose, String version) {
        Path purposeDirectory = purposeDirectory(purpose);
        Path file = purposeDirectory.resolve(version);
        try {
            if (Files.notExists(file)) {
                return;
            }
            locked(purposeDirectory, () -> {
                if (Files.exists(file)) {
                    // The tag goes first, so that no crash leaves it for a later key of this name
                    Files.deleteIfExists(purposeDirectory.resolve(version + RULE_SUFFIX));
                    retain(file);
                    Files.delete(file);
                }
                return null;
            });
        } catch (IOException e) {
            throw failure("delete the key", purpose, version, e);
        }
    }

    @Override
    public List<byte[]> retainedValues(String purpose, String version) {
        try {
            return retained(purpose, version);
        } catch (IOException e) {
            throw failure("read the deleted keys", purpose, version, e);
        }
    }

    @Override
    public List<String> retainedRecords(String purpose) {
        try {
            return retained(purpose, RECORD).stream()
                    .map(content -> new String(content, StandardCharsets.UTF_8))
                    .toList();
        } catch (IOException e) {
            throw failure("read the replaced version records", purpose, null, e);
        }
    }

    /** A file in {@code .deleted}: the name it had and when it was moved there. */
    private record Retained(Path file, String name, long millis) {
    }

    private List<byte[]> retained(String purpose, String name) throws IOException {
        long expiry = expiry();
        List<Retained> matches = retainedFiles(purposeDirectory(purpose).resolve(DELETED)).stream()
                .filter(entry -> entry.name().equals(name) && entry.millis() >= expiry)
                .sorted(Comparator.comparingLong(Retained::millis).reversed())
                .toList();
        List<byte[]> contents = new ArrayList<>();
        for (Retained match : matches) {
            // Empty when another process has removed the file as expired since the listing
            readIfPresent(match.file()).ifPresent(contents::add);
        }
        return contents;
    }

    private List<Retained> retainedFiles(Path deleted) throws IOException {
        List<Path> files;
        try {
            files = list(deleted);
        } catch (NoSuchFileException e) {
            return List.of();
        }
        List<Retained> retained = new ArrayList<>();
        for (Path file : files) {
            Matcher matcher = RETAINED.matcher(file.getFileName().toString());
            if (matcher.matches()) {
                retained.add(new Retained(file, matcher.group(1), Long.parseLong(matcher.group(2))));
            }
        }
        return retained;
    }

    /** Files moved to {@code .deleted} before this time are no longer recoverable. */
    private long expiry() {
        return clock.millis() - recovery.toMillis();
    }

    /**
     * Keeps the content of a file in {@code .deleted} and removes what has expired there. The file
     * itself stays, for the caller to delete or replace.
     */
    private void retain(Path file) throws IOException {
        Path deleted = file.resolveSibling(DELETED);
        createDirectories(deleted);
        long millis = clock.millis();
        while (true) {
            try {
                // A link never overwrites, unlike a move
                Files.createLink(deleted.resolve(file.getFileName() + "." + millis), file);
                break;
            } catch (FileAlreadyExistsException e) {
                millis++;
            }
        }
        long expiry = expiry();
        for (Retained entry : retainedFiles(deleted)) {
            if (entry.millis() < expiry) {
                Files.deleteIfExists(entry.file());
            }
        }
    }

    /** Writes a file under a name that is free, in one step. */
    private boolean create(Path target, byte[] content) throws IOException {
        Path temporary = writeTemporary(target.getParent(), content);
        try {
            Files.createLink(target, temporary);
            return true;
        } catch (FileAlreadyExistsException e) {
            return false;
        } finally {
            Files.delete(temporary);
        }
    }

    /** Writes a file, replacing one of the same name in one step. */
    private void replace(Path target, byte[] content) throws IOException {
        Path temporary = writeTemporary(target.getParent(), content);
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private Path writeTemporary(Path parent, byte[] content) throws IOException {
        Path temporary = Files.createTempFile(parent, ".tmp-", "", ownerOnly("rw-------"));
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(content);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            // On disk before it gets its name, or a power failure could leave an empty key
            channel.force(true);
        }
        Files.setLastModifiedTime(temporary, FileTime.from(clock.instant()));
        return temporary;
    }

    @FunctionalInterface
    private interface FileAction<T> {
        T run() throws IOException;
    }

    /** Runs an action while no other thread or process changes the files of the purpose. */
    private <T> T locked(Path purposeDirectory, FileAction<T> action) throws IOException {
        Lock lock = LOCKS.computeIfAbsent(purposeDirectory.toRealPath(), path -> new ReentrantLock());
        lock.lock();
        try (FileChannel channel = FileChannel.open(purposeDirectory.resolve(".lock"),
                Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE), ownerOnly("rw-------"));
             FileLock ignored = channel.lock()) {
            return action.run();
        } finally {
            lock.unlock();
        }
    }

    private Path purposeDirectory(String purpose) {
        return directory.resolve("keys").resolve(purpose);
    }

    private void createDirectories(Path target) throws IOException {
        Files.createDirectories(target, ownerOnly("rwx------"));
    }

    private FileAttribute<?>[] ownerOnly(String permissions) {
        if (!directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return new FileAttribute<?>[0];
        }
        return new FileAttribute<?>[] {
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions))};
    }

    private static List<Path> list(Path target) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(target)) {
            List<Path> files = new ArrayList<>();
            stream.forEach(files::add);
            return files;
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
    }

    private static Optional<byte[]> readIfPresent(Path file) throws IOException {
        try {
            return Optional.of(Files.readAllBytes(file));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
    }

    private static String etag(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private KeyStoreException failure(String action, String purpose, String version, IOException cause) {
        return new KeyStoreException("Cannot " + action + " of purpose '" + purpose + "'"
                + (version == null ? "" : ", version " + version) + " in " + directory + ": " + cause, cause);
    }
}
