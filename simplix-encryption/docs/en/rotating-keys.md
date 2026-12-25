# Rotating keys

How to replace an encryption key. Because every stored value names its key version, a rotation has no cut-over moment: new values use the new key at once, old values stay readable, and the old rows are re-encrypted at your pace.

The steps below are for the `configurable`, `managed` and `vault` providers. With the `rotating` provider the application does them on a schedule, while it runs: see [With the rotating provider](#with-the-rotating-provider).

## Step 1. Add the new key

With the configurable provider, add a version, make it current and mark the earlier one deprecated. Then restart the instances.

```yaml
simplix:
  encryption:
    provider: configurable
    configurable:
      current-version: v2
      keys:
        v1:
          key: ${ENCRYPTION_KEY_V1}
          deprecated: true
        v2:
          key: ${ENCRYPTION_KEY_V2}
```

The managed provider creates the new key itself when the current one is older than `rotation.days`, and the Vault provider follows the version named in Vault.

## Step 2. Re-encrypt the old rows

Find the values whose version prefix is not the current one, and write them back through `reencrypt`. Work in batches, outside peak hours.

```java
@Transactional
public int reencryptReaders(int batchSize) {
    String current = keyProvider.getCurrentVersion();
    List<Map<String, Object>> rows = jdbcTemplate.queryForList(
        "SELECT reader_id, email FROM readers WHERE email NOT LIKE ? LIMIT ?", current + ":%", batchSize);

    for (Map<String, Object> row : rows) {
        String renewed = encryptionService.reencrypt((String) row.get("email")).getData();
        jdbcTemplate.update("UPDATE readers SET email = ? WHERE reader_id = ?", renewed, row.get("reader_id"));
    }
    return rows.size();
}
```

The query reads the column directly, since the converter would hand the code the plain text. Repeat until it returns no rows.

## Step 3. Retire the old key

When no row carries the old prefix, remove the old version from the configuration or the store. Keep a copy of the key for as long as backups encrypted with it are kept: a restored backup needs it.

## With the rotating provider

The module makes the keys and keeps the instances in step. The application says which data is made with a key, and runs two jobs: one that replaces a key by its age, and one that moves the data to the new key and deletes the old one.

### Register the data of a key

Register a `KeyUsage` bean for each column, or for any other data, that is made with a key. The module asks it at the start of the application, during a conversion and before a key is deleted. This one is for the encrypted column `readers.email`.

```java
@Component
@RequiredArgsConstructor
public class ReaderEmailKeyUsage implements KeyUsage {

    private final JdbcTemplate jdbcTemplate;
    private final EncryptionService encryptionService;

    @Override
    public String name() {
        return "readers.email";
    }

    @Override
    public String purpose() {
        return "encryption";
    }

    @Override
    public Map<String, Long> countByVersion() {
        Map<String, Long> rows = new HashMap<>();
        // The prefix of v2:<iv>:<ciphertext> is "v2:"; it is empty for a value without a colon
        jdbcTemplate.query("""
            SELECT LEFT(email, POSITION(':' IN email)) AS prefix, COUNT(*)
            FROM readers WHERE email <> '' GROUP BY prefix
            """, row -> {
                rows.put(row.getString(1).replace(":", ""), row.getLong(2));
            });
        return rows;
    }

    @Override
    public Batch convert(String toVersion, String afterId, int limit) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
            SELECT reader_id, email FROM readers
            WHERE email <> '' AND email NOT LIKE ? AND reader_id > ?
            ORDER BY reader_id LIMIT ?
            """, toVersion + ":%", afterId == null ? "" : afterId, limit);

        int converted = 0;
        List<Failure> failures = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String readerId = (String) row.get("reader_id");
            String stored = (String) row.get("email");
            try {
                String renewed = encryptionService.reencrypt(stored).getData();
                // Changes nothing when the application has written the value in the meantime
                converted += jdbcTemplate.update(
                    "UPDATE readers SET email = ? WHERE reader_id = ? AND email = ?", renewed, readerId, stored);
            } catch (EncryptionService.DecryptionException | KeyDeclaredMissingException e) {
                failures.add(new Failure(readerId, "unreadable"));
            }
        }
        String lastId = rows.size() < limit ? null : (String) rows.get(rows.size() - 1).get("reader_id");
        return new Batch(lastId, converted, failures);
    }
}
```

- `countByVersion` counts every row that needs a key, under the version it names. Text that is no version, such as an empty text, is reported as the version `invalid`. The application does not start with such a row, and no key is deleted while there is one.
- `convert` takes at most `limit` rows after `afterId`, in the order of their IDs, and returns the last ID it has looked at, or `null` when no row is left. It is called until it returns `null`. A row that failed is passed over, and the next run tries it again.
- The `UPDATE` compares the old value, so a value the application writes at the same moment is not lost.
- A `Failure` carries the ID of the row and a code of your own, such as `unreadable`. The code is written to the log and to an event, so it must hold neither the value nor the message of an exception.
- Let a `KeyUnavailableException` pass. It ends the run, and the next run goes on with the rows that are left.
- A usage must not depend on a bean that encrypts while it is created. The first start of an environment asks the usages before it makes a key, and then fails with a circular reference.

A table that still holds plain rows needs `AND email LIKE 'v%:%:%'` in the count, or they are reported as `invalid`. The conversion above encrypts the plain rows with its first run, and the condition can be removed after that.

> ⚠ Register a usage for all data of a purpose. A key is deleted as soon as no registered data names it, and data the module was not told about can no longer be read then. This includes the `phone` column of the same table and the login keys that [simplix-auth](../../../simplix-auth/docs/en/rotating-keys.md) stores encrypted. When a purpose has no usage at all, none of its keys is deleted, but a lost key store is taken for a new one, and the application starts with a key that cannot read the rows.

### Register a hash column

A hash made with `KeyedHasher` ([Encrypting columns](./encrypting-columns.md)) stores its key version in a column of its own, and is computed again from the original value. The usage is a bean like the one above, with `readers.email_hash` as its name, `email-hash` as its purpose and the `KeyedHasher` as a third dependency. The other two methods differ.

```java
    @Override
    public Map<String, Long> countByVersion() {
        Map<String, Long> rows = new HashMap<>();
        jdbcTemplate.query("""
            SELECT email_hash_version, COUNT(*)
            FROM readers WHERE email_hash IS NOT NULL GROUP BY email_hash_version
            """, row -> {
                rows.put(row.getString(1), row.getLong(2));
            });
        return rows;
    }

    @Override
    public Batch convert(String toVersion, String afterId, int limit) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
            SELECT reader_id, email, email_hash FROM readers
            WHERE email_hash IS NOT NULL AND email_hash_version <> ? AND reader_id > ?
            ORDER BY reader_id LIMIT ?
            """, toVersion, afterId == null ? "" : afterId, limit);

        int converted = 0;
        List<Failure> failures = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String readerId = (String) row.get("reader_id");
            try {
                String email = encryptionService.decrypt((String) row.get("email"));
                KeyedHash hash = keyedHasher.hash("email-hash", ReaderEmails.normalise(email));
                converted += jdbcTemplate.update("""
                    UPDATE readers SET email_hash = ?, email_hash_version = ?
                    WHERE reader_id = ? AND email_hash = ?
                    """, hash.value(), hash.keyVersion(), readerId, row.get("email_hash"));
            } catch (EncryptionService.DecryptionException | KeyDeclaredMissingException e) {
                failures.add(new Failure(readerId, "unreadable"));
            }
        }
        String lastId = rows.size() < limit ? null : (String) rows.get(rows.size() - 1).get("reader_id");
        return new Batch(lastId, converted, failures);
    }
```

The usage of a purpose with the rule `keep` only counts. Its `convert` is never called and throws an `UnsupportedOperationException`.

### Schedule the jobs

The two jobs need a scheduler of their own, since a conversion of a large table can run for hours, and a lock that is extended for as long as the job runs. The example takes the lock with ShedLock, in the `shedlock` table that [Running on several instances](../../../simplix-scheduler/docs/en/running-on-several-instances.md) mentions.

```java
@Configuration
@EnableScheduling
public class KeyJobConfig {

    // A thread for each of the two jobs and one that extends their locks
    @Bean(defaultCandidate = false)
    public ThreadPoolTaskScheduler keyJobScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(3);
        scheduler.setThreadNamePrefix("key-jobs-");
        return scheduler;
    }

    @Bean
    public LockingTaskExecutor keyJobLocks(DataSource dataSource,
                                           @Qualifier("keyJobScheduler") ThreadPoolTaskScheduler scheduler) {
        return new DefaultLockingTaskExecutor(new KeepAliveLockProvider(
            new JdbcTemplateLockProvider(dataSource), scheduler.getScheduledExecutor()));
    }
}
```

```java
@Slf4j
@Component
@RequiredArgsConstructor
public class KeyJobs {

    private static final List<String> PURPOSES = List.of("encryption", "email-hash", "visitor-hash");

    private final KeyRotation keyRotation;
    private final KeyMaintenance keyMaintenance;
    private final LockingTaskExecutor keyJobLocks;
    private volatile boolean stopping;

    @Scheduled(cron = "0 0 1 * * *", scheduler = "keyJobScheduler")
    public void rotate() {
        forEachPurpose("key-rotation", purpose -> {
            try {
                keyRotation.due(purpose)
                    .map(keyRotation::rotate)
                    .ifPresent(record -> log.info("New key of purpose {}: {}", purpose, record));
            } catch (KeyRotationException | KeyStoreException e) {
                log.error("The key of purpose {} was not rotated", purpose, e);
            }
        });
    }

    @Scheduled(cron = "0 0 * * * *", scheduler = "keyJobScheduler")
    public void maintain() {
        forEachPurpose("key-maintenance", purpose ->
            log.info("{}", keyMaintenance.run(purpose, () -> stopping)));
    }

    @EventListener(ContextClosedEvent.class)
    public void stop() {
        stopping = true;
    }

    private void forEachPurpose(String lock, Consumer<String> job) {
        // Held for one minute, and extended for as long as the job runs
        keyJobLocks.executeWithLock((Runnable) () -> PURPOSES.forEach(job),
            new LockConfiguration(ClockProvider.now(), lock, Duration.ofMinutes(1), Duration.ZERO));
    }
}
```

- `due(purpose)` returns a change when the current key is older than `rotation-age`, 90 days by default, and is empty otherwise. `rotate(change)` makes the key, reads it back and publishes it. All instances write with it from the switch on, which is `switch-delay` later, 60 seconds by default.
- `run(purpose, stop)` moves the rows to the current key, unless the rule is `keep`, and deletes the keys no row uses. It works in batches of `batch-size` rows, 500 by default, and asks `stop` before each of them: `true` ends the run, and the next run goes on with the rows that are left. With nothing to do it only counts.
- Each job has a lock of its own. A rotation may happen during a conversion: the conversion then stops, and the next run moves the rows to the newer key.
- The lock is taken for one minute and extended every 30 seconds. When an instance stops in the middle of a job, the lock is free again after a minute at the latest. `KeepAliveLockProvider` refuses a lock time below 30 seconds.
- `defaultCandidate = false` keeps the scheduler apart from that of the other jobs. Without it Spring Boot leaves its own scheduler out, and every job of the application shares this one.
- The list holds every purpose, also one with the rule `keep`. Its keys are replaced by age as well, and the maintenance deletes a key when its last row is gone.

### Read the report of a run

```text
Report[purpose=encryption, state=ENDED, toVersion=v2, remaining={v1=1}, converted=4, failed=[FailedRows[usage=readers.email, reason=unreadable, rows=1, firstIds=[01a2af2b-8573-7909-a5f2-6597745c31e1]]], error=null, deleted=[]]
```

| Field | Holds |
|---|---|
| `state` | a `KeyMaintenance.State`: `NOT_STARTED` before the switch to the current key, `STOPPED` when `stop` answered `true` or another rotation came between, `ENDED` otherwise, also after an error |
| `toVersion` | the version the rows were moved to |
| `converted` | the number of rows converted |
| `remaining` | the rows that still name an older version, per version, and the rows without a version as `invalid` |
| `failed` | the rows that could not be converted, by usage and reason, with the first ten IDs |
| `error` | the class name of the exception that ended the run, `null` when there was none |
| `deleted` | the versions whose keys were deleted |

An empty `remaining` says that no row is left only when `state` is not `NOT_STARTED` and `error` is `null`. In every other case the run may have ended before it counted.

A run deletes a key when all of this holds:

- the run was not stopped
- the switch to the current key was at least `deletion-delay` ago, 24 hours by default
- the purpose has a registered usage, no row names the key, and no row is `invalid`
- the rule stored with the key is the configured one

### Rotate at once

Rotate without waiting for the age when a key may have leaked, or to rehearse the steps.

```java
KeyRotation.Change change = keyRotation.next("encryption", "v1");
VersionRecord record = keyRotation.rotate(change);
```

`next` answers what a rotation would do, here from `v1` to `v2`, and changes nothing, so an administrator can confirm it first. The second argument is the version the caller takes to be the current one; `null` accepts any. The `VersionRecord` names the new key as `current`, the earlier one as `previous` and the time of the switch as `switchAt`.

Both methods, and `due`, refuse with a `KeyRotationException`, whose `reason()` says why.

| Reason | Meaning |
|---|---|
| `SWITCH_PENDING` | the last rotation has not switched yet; `switchAt()` says when it will |
| `UNEXPECTED_VERSION` | the current version is not the expected one |
| `CHANGED_BY_ANOTHER` | another rotation got ahead; nothing is left to do |
| `READ_BACK_DIFFERS` | the store returned another key than was written; the current key stays in use |
| `NO_RECORD` | the purpose has no version record: see [Keeping keys safe](./keeping-keys-safe.md) |

`KeyProvider.rotateKey()` is not supported by the rotating provider and throws an `UnsupportedOperationException`.

## Related documents

- [Choosing a key provider](./choosing-a-key-provider.md)
- [Keeping keys safe](./keeping-keys-safe.md)
- [Encrypting values in code](./encrypting-values-in-code.md)
