# Rotating keys

How to replace the key that encrypts tokens without signing anyone out. In key rolling mode the keys live in your database, encrypted; a new key encrypts new tokens while the earlier keys still decrypt the tokens issued before.

![After a rotation the new key encrypts new tokens. The earlier key only decrypts, until the longest token lifetime and a buffer have passed, and can then be deleted.](../../../docs/assets/figures/auth-rotating-keys-lifecycle.en.svg)

## Before you begin

- [simplix-encryption](../../../simplix-encryption/README.md) configured: the key material is encrypted with it before it is stored.
- A table for the keys.

## Step 1. Store the keys

Implement `JweKeyStore` over a table of your database. The module creates and encrypts the keys; the store only saves and finds them.

```java
@Entity
@Table(name = "jwe_keys", uniqueConstraints = @UniqueConstraint(columnNames = "initialization_marker"))
@Getter
@Setter
@NoArgsConstructor
public class JweKeyEntity {

    @Id
    @Column(length = 80)
    private String version;

    @Column(name = "encrypted_public_key", nullable = false, columnDefinition = "TEXT")
    private String encryptedPublicKey;

    @Column(name = "encrypted_private_key", nullable = false, columnDefinition = "TEXT")
    private String encryptedPrivateKey;

    @Column(nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    // Null while the key is the active one
    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "initialization_marker", length = 80)
    private String initializationMarker;
}
```

```java
public interface JweKeyRepository extends JpaRepository<JweKeyEntity, String> {

    Optional<JweKeyEntity> findFirstByActiveTrueOrderByCreatedAtDesc();

    List<JweKeyEntity> findByActiveFalseAndExpiresAtBefore(Instant time);

    @Modifying
    @Query("update JweKeyEntity k set k.active = false where k.version <> :version")
    void deactivateAllExcept(@Param("version") String version);

    @Modifying
    @Query("update JweKeyEntity k set k.expiresAt = :expiresAt where k.version = :version")
    void expireAt(@Param("version") String version, @Param("expiresAt") Instant expiresAt);
}
```

```java
@Component
@RequiredArgsConstructor
public class DatabaseJweKeyStore implements JweKeyStore {

    private final JweKeyRepository repository;

    @Override
    @Transactional
    public JweKeyData save(JweKeyData keyData) {
        return toData(repository.save(toEntity(keyData)));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<JweKeyData> findByVersion(String version) {
        return repository.findById(version).map(this::toData);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<JweKeyData> findCurrent() {
        return repository.findFirstByActiveTrueOrderByCreatedAtDesc().map(this::toData);
    }

    @Override
    @Transactional(readOnly = true)
    public List<JweKeyData> findAll() {
        return repository.findAll().stream().map(this::toData).toList();
    }

    @Override
    @Transactional
    public void deactivateAllExcept(String exceptVersion) {
        repository.deactivateAllExcept(exceptVersion);
    }

    @Override
    @Transactional
    public void expireAt(String version, Instant expiresAt) {
        repository.expireAt(version, expiresAt);
    }

    @Override
    @Transactional(readOnly = true)
    public List<JweKeyData> findExpired() {
        return repository.findByActiveFalseAndExpiresAtBefore(Instant.now()).stream().map(this::toData).toList();
    }

    @Override
    @Transactional
    public boolean deleteByVersion(String version) {
        if (!repository.existsById(version)) {
            return false;
        }
        repository.deleteById(version);
        return true;
    }

    private JweKeyEntity toEntity(JweKeyData data) {
        JweKeyEntity entity = new JweKeyEntity();
        entity.setVersion(data.getVersion());
        entity.setEncryptedPublicKey(data.getEncryptedPublicKey());
        entity.setEncryptedPrivateKey(data.getEncryptedPrivateKey());
        entity.setActive(data.isActive());
        entity.setCreatedAt(data.getCreatedAt());
        entity.setExpiresAt(data.getExpiresAt());
        entity.setInitializationMarker(data.getInitializationMarker());
        return entity;
    }

    private JweKeyData toData(JweKeyEntity entity) {
        return JweKeyData.builder()
            .version(entity.getVersion())
            .encryptedPublicKey(entity.getEncryptedPublicKey())
            .encryptedPrivateKey(entity.getEncryptedPrivateKey())
            .active(entity.isActive())
            .createdAt(entity.getCreatedAt())
            .expiresAt(entity.getExpiresAt())
            .initializationMarker(entity.getInitializationMarker())
            .build();
    }
}
```

| Field of `JweKeyData` | Holds |
|---|---|
| `version` | the id of the key, such as `jwe-v1795531864917-a1dc1bfc`; it is the `kid` of the tokens |
| `encryptedPublicKey`, `encryptedPrivateKey` | the key pair, encrypted |
| `active` | whether this is the key that encrypts new tokens |
| `createdAt` | when the key was created |
| `expiresAt` | when the key may be deleted; `null` while it is the active one |
| `initializationMarker` | a marker that keeps several instances from creating the same key at once: `INITIAL` for the first key, `AFTER-<version>` for a key that replaced another; give its column a unique constraint |

- `findCurrent` returns the newest active key by `createdAt`. A rotation that was cut off can leave two active keys, and with the older one every later rotation would look like one another instance has done.
- `expireAt` sets when a replaced key expires, and takes the expiry off an active one. The default implementation reads the key and passes it to `save`, so override it when your `save` only inserts. One update of `expires_at` alone, as above, cannot undo a change made at the same moment.
- The column `expires_at` has to accept `null`. Where the database refuses it, `rotateKey()` throws a `JweKeyException`, and no key is made.
- The marker of a rotation has 33 characters or more. In a column that is too short, no key can be replaced.
- `findExpired` returns the keys that may be deleted. Return only keys that are no longer active and past `expiresAt`, as the repository method above does. A key without an expiry has not expired.
- `deleteByVersion` and `findExpired` have default implementations that delete nothing. A store that leaves them out keeps every key for ever. `deleteExpired()`, which `cleanupExpiredKeys()` calls, has a default implementation as well: it deletes each key `findExpired()` returns with `deleteByVersion` and returns how many were deleted. Override it when the store can delete them with one statement.
- The unique constraint on `initialization_marker` lets only one instance insert a key when several start or rotate together; the others read the key that was stored. A refused key counts as the rotation of another instance only when the store shows it: with a key of the same marker, or with a current key other than the replaced one. Any other refusal is thrown.

## Step 2. Switch key rolling on

```yaml
simplix:
  auth:
    jwe:
      key-rolling:
        enabled: true
        key-size: 2048
        auto-initialize: true
        retention:
          buffer-seconds: 86400
          auto-cleanup: false
```

Remove `encryption-key` and `encryption-key-location` when you switch key rolling on. A static key is no longer used once key rolling has a key, and tokens encrypted with it are refused.

With `auto-initialize` the first key is created when the application starts and the store is empty. The log shows it.

```
JWE key rotation completed, new version: jwe-v1795531864917-a1dc1bfc
JweKeyRotationService configured - keySize: 2048 bits, retention: 604800 + 86400 seconds, autoCleanup: false
```

## Step 3. Rotate on a schedule

```java
@Component
@RequiredArgsConstructor
public class JweKeyRotationJob {

    private final JweKeyRotationService rotationService;
    private final DatabaseJweKeyProvider keyProvider;

    @Scheduled(cron = "0 0 3 1 * *")
    @SchedulerLock(name = "jwe-key-rotation")
    public void rotate() {
        rotationService.rotateKey();
        rotationService.cleanupExpiredKeys();
    }

    // Runs on every instance, so it has no lock
    @Scheduled(fixedDelay = 5, timeUnit = TimeUnit.MINUTES)
    public void refresh() {
        keyProvider.refresh();
    }
}
```

`rotateKey()` creates a key, makes it the active one, sets when the replaced key expires and returns the new version. It returns `null` when the store shows that another instance has made the new key at the same moment. When it throws after the new key was stored, that key is in use, and the next rotation completes what is missing. A cleanup that fails is only logged.

`cleanupExpiredKeys()` deletes the keys whose `expiresAt` has passed and returns how many. It never deletes the active key. The lock keeps several instances from rotating at the same moment; see [simplix-scheduler](../../../simplix-scheduler/README.md).

`refresh()` reads the keys from the store again. Every instance has to call it on a schedule, and more often than `buffer-seconds`: an instance that did not run the rotation goes on encrypting with the replaced key until then. When this takes longer than the buffer, the replaced key is deleted while its last tokens are still valid, and they are refused.

## How long a key is kept

The active key has no expiry, however old it is. When a rotation replaces it, its `expiresAt` is set to the time of the rotation plus the refresh token lifetime plus `buffer-seconds`, eight days later with the defaults. A token that was encrypted right before the rotation is valid for one refresh token lifetime; the buffer covers the time until every instance uses the new key.

`cleanupExpiredKeys()` deletes what the `findExpired()` of your store returns. `auto-cleanup: true` runs the cleanup at the end of a rotation.

## Choose the rotation interval

Rotation limits how much one key protects; retention decides how many keys are kept. A key stays for the refresh token lifetime plus the buffer after it was replaced, so the number of keys in the table is about that time divided by the rotation interval, plus one.

| Rotation | With the default lifetimes (7 days and a 1 day buffer) |
|---|---|
| every month | one active key, and one earlier key during the first eight days after a rotation |
| every week | one active key and one or two earlier keys |
| every day | one active key and about eight earlier keys |

## Move from a static key

1. Create the table and the store, and deploy them with key rolling still off.
2. Switch `key-rolling.enabled` on and remove `encryption-key` and `encryption-key-location` in the same deployment.
3. Tell clients to sign in again: a token encrypted with the static key is not in the store, so it is refused after the switch.

## Several instances

Every instance reads the keys from the same store. An instance that meets a token whose `kid` it does not know loads this key and can read the token, but it goes on encrypting with the key it has. Only `DatabaseJweKeyProvider.refresh()` makes the new key its current one, which is why the job above calls it on every instance.

## When the encryption key rotates too

The key pairs are stored encrypted with the current key of simplix-encryption. With its [rotating provider](../../../simplix-encryption/docs/en/rotating-keys.md) that key is replaced as well, and the stored key pairs have to move to the new one.

> ⚠ Register a `KeyUsage` of the purpose `encryption` for the table `jwe_keys`, in every application and in every release that shares the key store. Without it the maintenance deletes an encryption key that the login keys still need, a day after the next switch by default: after the next start no token can be read or issued.

Write it like the example for an encrypted column on that page, with two differences.

- `countByVersion` counts the versions in `encrypted_public_key` and in `encrypted_private_key`.
- `convert` encrypts both columns of a row anew in one `UPDATE`, which compares the old values of both. A row whose encryption key is declared missing stays as it is and is reported as a `Failure`.

When the key store has lost the current encryption key, which the maintenance reports as `KEY_MISSING` with the reason `current`, restart nothing, deploy nothing and rotate nothing: the running instances may hold the last copy of the key. Restore the key. Only when it cannot be restored, rotate the purpose `encryption` once, and neither restart nor rotate again until the maintenance has moved the rows. [Keeping keys safe](../../../simplix-encryption/docs/en/keeping-keys-safe.md#when-no-key-is-available) has the steps.

### After the loss of the encryption key

The application then starts with the setting `allow-missing` of simplix-encryption only, and the login keys stored under the lost key cannot be read. The log says so.

```text
None of the 1 stored JWE keys can be loaded. When the key they are encrypted with is lost for good, call JweKeyRotationService.rotateKey() once: it makes a new JWE key, and everybody has to sign in again
```

Call `rotateKey()` once after the start. It makes a new login key without reading the old ones, and all users sign in again.

### After a leak of the encryption key

Whoever has the leaked encryption key and a copy of `jwe_keys`, for example from a backup, has the login keys. With them they can read tokens, and make tokens for any user that the application accepts. The rotation of the encryption key does not end this, since the maintenance only encrypts the same login keys anew. `rotateKey()` alone does not end it either: the application accepts every login key that is stored, whether it is active or not, and one an instance holds in memory until `refresh()` finds that it is no longer stored.

1. Rotate the encryption key, and wait for its switch, so that the new login key is stored under the new one.
2. Delete the stored login keys and make a new one, in this order and in one transaction. Your `JweKeyStore` has to implement `deleteByVersion` for this, and to take part in the transaction.
3. Call `refresh()` on every instance, or restart it. The instance accepts the replaced keys until then.
4. Delete the HTTP sessions of the users once every instance has followed. With `simplix.auth.token.create-session-on-token-issue` (`true` by default) an instance starts a session with every token it issues, and a session does not end with the login key.

```java
@Component
@RequiredArgsConstructor
public class LoginKeyReplacement {

    private final JweKeyRotationService rotationService;
    private final JweKeyStore keyStore;
    private final DatabaseJweKeyProvider keyProvider;
    private final TransactionTemplate transaction;

    // Signs everybody out: no token of an earlier key is accepted afterwards
    public void replaceAll() {
        try {
            transaction.executeWithoutResult(status -> {
                // The earlier keys first: no instance may hold one of them beside the new one
                for (JweKeyData key : keyStore.findAll()) {
                    keyStore.deleteByVersion(key.getVersion());
                }
                rotationService.rotateKey();
                if (keyStore.findAll().size() != 1) {
                    throw new IllegalStateException("Another instance made a login key at the same time");
                }
            });
        } finally {
            // Read within the transaction, which may have been rolled back
            keyProvider.refresh();
        }
    }
}
```

The class covers the second step, and the third one for the instance that runs it. The other instances follow with the `refresh()` of the job above, five minutes later at most. Until then such an instance also makes new tokens with the replaced key, which the others refuse, so call `refresh()` more often when users are to sign in again at once. All users sign in again.

- An instance that holds a replaced key beside the new one exchanges a forged refresh token for a pair of the new key, and that pair outlives the replacement. With the deletion first, `rotateKey()` reads the new key alone, and another instance reads the keys from before the commit or from after it.
- When the class throws, the transaction is rolled back and the earlier keys stay, so nobody is locked out. Call it again.
- With Spring Session in a database, the fourth step is a `DELETE` on the table of the sessions. Commit it: a statement outside a transaction is lost when the connection pool has `auto-commit` off.

> ⚠ A refresh request that an instance is answering while it drops the replaced keys has read the earlier refresh token already, and is answered with a pair of the new key. To refuse it, compare the `kid` in the header of the refresh token with `keyProvider.getAvailableVersions()` before the answer is written, for example in a `ResponseBodyAdvice` for `SimpliXAuthTokenController`, and throw a `TokenValidationException` when it is missing.

### While the encryption key is unavailable

An instance keeps the login keys it holds in memory and goes on reading and encrypting tokens with them. A request that needs a key it does not hold is answered with 503: see [Issuing and refreshing tokens](./issuing-and-refreshing-tokens.md).

## Related documents

- [simplix-encryption](../../../simplix-encryption/README.md)
- [Issuing and refreshing tokens](./issuing-and-refreshing-tokens.md)
- [Configuration reference](./configuration-reference.md)
