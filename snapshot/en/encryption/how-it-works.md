# How simplix-encryption works

The parts of the module, how a value is encrypted and read back, and how the key provider is chosen.

## The parts

| Part | Class | Role |
|---|---|---|
| the converters | `AesEncryptionConverter`, `AesEncryptionBytesConverter` | encrypt an attribute on the way to the database and decrypt it on the way back |
| the service | `EncryptionService` | encrypts and decrypts with AES-GCM and writes the version of the key into every value |
| the key provider | a `KeyProvider`: `SimpleKeyProvider`, `ConfigurableKeyProvider`, `ManagedKeyProvider`, `VaultKeyProvider` or `RotatingKeyProvider` | hands the service the current key and any earlier key by its version |

`SimpliXEncryptionAutoConfiguration` registers them and binds `simplix.encryption` to `SimpliXEncryptionProperties`; `simplix.encryption.enabled: false` leaves the module out. The providers are declared in `KeyProviderConfiguration` and, for `rotating`, in `RotatingKeyConfiguration`, one configuration per provider with the profile and property conditions listed in [Choosing a key provider](en/encryption/choosing-a-key-provider.md).

Hibernate takes each converter from the Spring context its entity manager belongs to, and the converter asks that context for its `EncryptionService` with the first value it converts. A converter therefore encrypts with the keys of its own application context: two contexts in one JVM, such as cached test contexts, do not share a service. A converter created by hand is given its service through `setEncryptionService`.

## What happens to a value

1. On a write, the converter passes the text to the service unless it is `null` or empty. It does not look at the content: a text that is encrypted already is encrypted again.
2. The service asks the provider for the current key and its version, draws a new 12-byte IV and encrypts.
3. The stored value is `<version>:<iv>:<ciphertext>`.
4. On a read, the service takes the version from the value, asks the provider for that key and decrypts. A value that is not in the format is returned unchanged.
5. A value whose ciphertext or tag was changed fails with `EncryptionService.DecryptionException`; a failure to encrypt is an `EncryptionService.EncryptionException`. The two exceptions of the rotating provider, `KeyUnavailableException` and `KeyDeclaredMissingException`, are passed on as they are; [Encrypting values in code](en/encryption/encrypting-values-in-code.md) lists all of them.

## How the rotating provider changes a key

The key store holds a folder per purpose, with a key per version (`v1`, `v2`) and a version record.

```json
{"previous":"v1","current":"v2","switch_at":"2026-12-25T21:46:35.825367090Z"}
```

1. A rotation makes the key with the next number, stores it with the rule of the purpose (`DataRule`), reads it back and writes the version record with the new key as `current` and the time of the switch, which is `switch-delay` ahead.
2. Every instance polls the version record. When it was written again, the instance reads the keys and holds the new one in memory. It can decrypt with it from then on.
3. Until `switch_at` every instance writes with `previous`, and from then on with `current`.
4. An instance whose last good poll is older than `reference-time` gives out no key. So at the time of the switch an instance either knows the new record or does not write at all. `switch-delay` covers this time and the difference between the clocks.
5. The maintenance moves the data to the current key. A key is deleted when no row names it.

Every write to the key store has a condition: a key is stored under a free name only, and a version record is replaced only when nobody has changed it since it was read. Of several instances that start or rotate at the same moment one succeeds, without a lock between them.

The keys are checked before the web server accepts requests. In a new environment the start makes the key `v1` of each purpose. It refuses to go on when rows name a key the store does not have. It also refuses when a purpose has no version record while rows name a key of it, or while the store holds a key of it other than `v1` alone. A key store that cannot be read stops the start as well. A bean that encrypts while it is created gets its key at that moment.

No key value is written to a log, an exception or an event. When a key arrives altered from S3, the message of the AWS SDK may contain its checksum (CRC32), from which the key cannot be computed.

| Bean | Role |
|---|---|
| `KeyStore` | reads and writes the keys and version records; `FileKeyStore` or `S3KeyStore` |
| `KeyRing` | holds the keys of an instance in memory and polls the store |
| `KeyBootstrap` | makes the first keys and checks the store at the start |
| `RotatingKeyProvider` | gives the keys of the purpose `encryption` to `EncryptionService` |
| `KeyedHasher` | computes hashes with the key of a purpose |
| `KeyRotation` | replaces a key |
| `KeyMaintenance` | converts the data and deletes unused keys |
| `KeyRestore` | brings back a deleted key or a version record |

Code that runs without the beans, such as an operator command, builds the same objects from the configuration: `KeyStores.settings(environment)` reads the settings, `KeyStores.create(settings)` opens the store, whose `verify()` makes the checks of the start, and `KeyRotation.create(settings, store)`, `KeyRestore.create(settings, store)` and `KeyMaintenance.create(settings, store, usages, events)` take both. An `S3KeyStore` is closed with `close()`.

## A key provider of your own

Declare a bean that implements `KeyProvider` to take the keys from a place the module does not cover, such as a cloud key service. It replaces every built-in provider except the rotating one. `AbstractKeyProvider` is a base class with an in-memory key cache, version naming and the rotation age check.

| Method of `KeyProvider` | Returns |
|---|---|
| `getCurrentKey()` | the key that encrypts new values |
| `getCurrentVersion()` | its version, which is written in front of every value |
| `current()` | both as one `VersionedKey`, which `EncryptionService` encrypts with; override it when the key can change between two calls. The default calls `getCurrentVersion()` and `getKey(version)` |
| `getKey(version)` | the key of a version, for decryption |
| `rotateKey()` | the version of the new key after a rotation |
| `isConfigured()` | whether the provider can hand out keys |
| `getName()` | a name for logs |

## Other public methods

The guides show the methods a task needs. The types they name also have these public methods.

| Type | Method | Does |
|---|---|---|
| `ConfigurableKeyProvider` | `isDeprecated(version)` | says whether a key version is marked as deprecated |
| `ConfigurableKeyProvider` | `getAvailableVersions()` | returns every key version the provider holds |
| `KeyRing` | `current(purpose)`, `key(purpose, version)`, `retained(purpose)` | return the key to write with, the key of a version, and every key held, for a cryptographic operation of your own |
| `KeyRing` | `record(purpose)`, `available(purpose)` | return the version record as last read, and whether keys are given out at the moment |

## Exceptions of the key store

| Exception | Error code | Thrown when |
|---|---|---|
| `KeyUnavailableException` | `EXT_SERVICE_UNAVAILABLE` (503) | an instance has no key to give out at the moment |
| `KeyStoreException` | `EXT_SERVICE_ERROR` (502) | a request to the key store failed, or the bucket or directory is not fit for keys |
| `KeyRotationException` | `GEN_CONFLICT` (409); `EXT_SERVICE_ERROR` when the new key does not read back as written | a rotation was refused, for a reason listed in [Rotating keys](en/encryption/rotating-keys.md) |
| `KeyRestoreException` | `GEN_CONFLICT` (409) | a restore was refused, for a reason listed in [Keeping keys safe](en/encryption/keeping-keys-safe.md) |
| `KeyDeclaredMissingException` | none | a value was made with a key the application was started without |

## Related documents

- [Choosing a key provider](en/encryption/choosing-a-key-provider.md)
- [Encrypting columns](en/encryption/encrypting-columns.md)
- [Troubleshooting](en/encryption/troubleshooting.md)
