# Keeping keys safe

How to create a key, where to keep it in each environment, what to watch while the application runs, and what to do when a key may have leaked.

## Create a key

```bash
openssl rand -base64 32
```

A key is 32 random bytes in Base64. Take it from a cryptographic random source, as above. A word, a sentence or a value produced by a web page is not a key, and a key is used in one environment only.

## Where the key lives

| Environment | Provider | Key material |
|---|---|---|
| development, tests | `simple` | the built-in development text, or `static-key` in the local configuration |
| staging, production with secrets in configuration | `configurable` | one environment variable or secret per key version, never the repository |
| a server without a secret manager | `managed` | files under `key-store-path`, which the provider creates readable by the application user only (directory `rwx------`, files `rw-------`); `master-key` and `salt` come from the environment |
| production with Vault | `vault` | Vault, reached over TLS with a token or role of the application only |
| several instances with a key store of their own | `rotating` | an S3 bucket for the keys alone, readable by the role of the application only; a directory during development |

The `simple` provider logs `SimpleKeyProvider initialized - DO NOT USE IN PRODUCTION` at start. Treat that line in a production log as a failed deployment.

## What to watch

```java
Map<String, Object> statistics = keyProvider.getKeyStatistics();
```

```text
{activeKeys=1, autoRotation=false, cachedKeys=2, currentVersion=v2, deprecatedKeys=1,
 deprecatedVersions=[v1], lastRotation=never, nextRotation=unknown,
 provider=ConfigurableKeyProvider, rotationDays=90, rotationEnabled=false, totalConfiguredKeys=2}
```

- `KeyProvider.getKeyStatistics()` names the provider, the current version and the rotation state; each provider adds entries of its own. Expose it on an administrator screen or a scheduled check, and alert when `currentVersion` is not the one you deployed.
- A rotation is logged as `Key rotated: <old> -> <new> (reason: <reason>, provider: <name>)`.
- A value that cannot be decrypted means its key version is no longer available: keep every version that rows still use, and count the versions in use before a key is removed ([Rotating keys](en/encryption/rotating-keys.md)).

### Events of the rotating provider

The rotating provider reports what needs attention as a `KeyEvent`. Each one is written to the log as a warning and passed to the application, where a method with `@EventListener` receives it. Its `type()` is one of the constants of `KeyEvent.Type`. An event never holds a key value.

| `type()` | Sent when | Holds besides `purpose` | What to do |
|---|---|---|---|
| `STORE_UNAVAILABLE` | a purpose has had no key to give out for `unavailable-notice-after`, 60 seconds by default; once per outage. While a purpose lacks only a key listed in `allow-missing`, that is no outage: the time starts anew with the next other error | `reason` | bring the key store back; requests that need the key fail until then |
| `KEY_MISSING` | rows name a version that is not in the key store, at the start and in every maintenance run; or the key to write with is missing, whether rows name it or not, in a maintenance run and at a start that is refused for it | `version`, or `invalid` for rows whose version is no version; `reason` is `current` when the maintenance misses the current key; `forced` is `true` only at a start with the version listed in `allow-missing` | restore the key; with the reason `current`, first restart nothing, deploy nothing and rotate nothing: see [When no key is available](#when-no-key-is-available) |
| `JOB_FAILED` | a conversion or a deletion ended with an error or left rows behind | `job`, which is `conversion` or `deletion`; `reason`, which is the codes of the failed rows, the class name of an exception, or `data-rule` for a key whose stored rule is not the configured one; `version` when it was about one key | read the log of the run, and correct the rows or the setting |
| `KEY_REPLACED` | a start without a lost key made a new one | `version`, the new key; `forced` is `true` | record it for an audit |
| `KEY_DELETED` | a key was deleted because no row uses it | `version` | record it for an audit |

```java
@Component
@RequiredArgsConstructor
public class KeyEventListener {

    private final KeyNotices keyNotices;

    @EventListener
    public void on(KeyEvent event) {
        switch (event.type()) {
            case STORE_UNAVAILABLE, KEY_MISSING, JOB_FAILED -> keyNotices.send(event);
            case KEY_REPLACED, KEY_DELETED -> keyNotices.record(event);
        }
    }
}
```

`KeyNotices` stands for a bean of the application that sends or stores the event in a thread of its own, for example with `@Async`. The listener runs in the thread that polls the key store, or in that of the start or the job. While it blocks the poll, the keys grow too old to be used. An exception a listener throws during the start ends the start; at any other time it is only logged. When a start is refused for a missing key, the exception is only logged as well: the start ends with the message of the refusal, and the remaining events are still sent. When every missing version that rows name is listed in `allow-missing`, the start goes on after their events: an exception for one of these, or for `KEY_REPLACED`, ends it, also when it would be refused afterwards.

A start that is refused for a missing key first sends `KEY_MISSING`, once for every version it has found missing in any purpose: those that rows name and, when none of them stops the start, the keys to write with. A previous version that is listed in `allow-missing` and that no row names sends no event, although the message of the exception can name it. The start sends no event at all when no key is known to be missing: when the version record alone is lost and the keys are all there, when the key store cannot be read, or when a setting is wrong. It sends none either when a bean that encrypts while it is created ends the start, since `@EventListener` methods receive no events by then. The message of the exception names the cause in all of these cases.

A rotation sends no event: it returns or throws, and the job that calls it writes the log.

## When no key is available

An instance that uses the rotating provider reads the version record of each purpose every 30 seconds. It gives out no key of a purpose when the last poll failed, when the last good poll is older than `reference-time`, 35 seconds by default, or when it does not hold the key to write with and the store does not have it either. After a failed poll it cannot tell whether the other instances have switched to a newer key, and a value written with the wrong key could become unreadable.

Reading and writing an encrypted column then fails with a `KeyUnavailableException`. Requests that touch no encrypted column go on. The instance polls again every `retry-interval`, 10 seconds by default, and gives out keys again after the next good poll. No restart is needed.

```text
⚠ The keys of purpose 'encryption' are unavailable: the last poll of the key store failed
✔ The keys of purpose 'encryption' are available again
```

An instance that has already read the current key goes on with it after the store has lost it, and no request fails. This key is then in the memory of the running instances only, and a restarted instance does not get it back. The next maintenance run reports the loss as `KEY_MISSING` with the reason `current`, and changes nothing.

1. Restart nothing, deploy nothing and rotate nothing: the running instances may hold the last copy of the key.
2. Restore the key. [Restore a key](#restore-a-key) shows the call, and a command that runs beside the instances. When the store no longer has the value of the key, copy this key alone back from a backup of the bucket or directory, so that no newer key or version record is overwritten: for `v1` the object `keys/encryption/v1` with its tag `data-rule`, or the files `v1` and `v1.data-rule` in `keys/encryption`. The instances use the key after their next poll, and nothing else is left to do.
3. Only when neither way brings the key back, rotate the purpose once ([Rotating keys](en/encryption/rotating-keys.md#rotate-at-once)), and neither restart nor rotate again until a maintenance run has moved the data. Name the lost version as the expected one, such as `next("encryption", "v1")`: it refuses a second rotation by itself.

After the rotation new values use a key that is in the store. An instance keeps the current and the previous key only, so a second rotation would drop the lost one. The data has been moved when the report of a run has the state `ENDED`, no `error` and an empty `remaining`. A run before the switch says nothing yet: its `remaining` is empty too, but its state is `NOT_STARTED`. The rows of a purpose with the rule `keep` never move, so what was made with the lost key can no longer be used after a restart or another rotation.

Answer a request that fails for lack of a key with 503, so that a client repeats it later. The error code of the exception stands for 503, but Hibernate and Spring Data wrap an exception a converter throws, and the exception handler of the starter then answers 500. This handler finds it inside the wrapping exception.

```java
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
public class UnavailableKeyHandler {

    private final SimpliXExceptionHandler<SimpliXApiResponse<Object>> exceptionHandler;

    // Spring looks for the exception in the cause chain too, where Hibernate and Spring Data leave it
    @ExceptionHandler(KeyUnavailableException.class)
    public SimpliXApiResponse<Object> handle(KeyUnavailableException e, HttpServletRequest request) {
        // Without a message the default one is sent: that of the exception names the key purpose
        return exceptionHandler.handleSimpliXGeneralException(
            new SimpliXGeneralException(ErrorCode.EXT_SERVICE_UNAVAILABLE, null, e, null), request);
    }
}
```

```json
{
  "type" : "ERROR",
  "message" : "External service unavailable",
  "timestamp" : "<time with zone>",
  "errorCode" : "EXT_SERVICE_UNAVAILABLE"
}
```

An answer names neither the purpose nor the version of a key. Both are in the message of the exception, which belongs in the log.

In an application with [simplix-auth](en/auth/issuing-and-refreshing-tokens.md), `UnavailableCause.of(exception)` looks through the causes of an exception your own code has caught. It returns the first one with the error code `EXT_SERVICE_UNAVAILABLE`.

## When a key may have leaked

1. Add a new key version and make it current, so that new values are written with it ([Rotating keys](en/encryption/rotating-keys.md), step 1). With the `managed` and `vault` providers `keyProvider.rotateKey()` does this; the `configurable` provider returns the current version unchanged, because its keys come from the configuration.
2. Re-encrypt the rows that carry the leaked version (step 2).
3. Remove the leaked version from the configuration, the key store or Vault once no row uses it (step 3).
4. Find out how the key left: the leaked version stays readable by whoever holds it for every copy of the data taken before the re-encryption, such as backups.

With the rotating provider the jobs do most of this:

1. Rotate at once, as [Rotating keys](en/encryption/rotating-keys.md) shows. All instances write with the new key after `switch-delay`, 60 seconds by default. When the rotation fails, call `next` again: while it still names the leaked version as the current one, that key is in use, also after the reason `CHANGED_BY_ANOTHER`.
2. The next maintenance run moves the data. Watch the reports until a run ends with the `state` `ENDED`, no `error` and an empty `remaining`.
3. The leaked key is deleted by the first run after `deletion-delay`, 24 hours after the switch by default. Its value stays restorable for the time of `recovery`, or for as long as the bucket keeps noncurrent versions.
4. What stays readable with the leaked key: the data of a purpose with the rule `keep`, whose rows never move, and every backup of the database made before the conversion.
5. When the credentials of the bucket have leaked, replace them, and rotate every purpose. Whoever had them could read all keys.

> ⚠ When the key of the purpose `encryption` has leaked, an application with the key rolling of simplix-auth has one more step, with every provider. Whoever has this key and a copy of `jwe_keys` has the login keys, and can read tokens and make valid ones. The conversion only encrypts the same login keys anew. Replace them as [Rotating keys](en/auth/rotating-keys.md#after-a-leak-of-the-encryption-key) of simplix-auth shows. All users sign in again.

## Restore a key

A deleted key can be brought back for as long as the store keeps its value: for the time of `recovery` in a directory, 30 days by default, and until the lifecycle rule of the bucket removes noncurrent versions in S3. A backup of the database that was made before the key was deleted needs it.

| Call of `KeyRestore` | Does | Possible when |
|---|---|---|
| `restore(purpose, version)` | stores a deleted key again under its version | the key is missing and the store still has its value |
| `restoreRecord(purpose)` | writes the version record again: the newest earlier one that can be read, or else one that names the highest key as the current one | the record is missing or cannot be read, and the store has an earlier record or a key |

```java
keyRestore.restore("encryption", "v2");
```

- Running instances use the restored key after their next poll, without a restart.
- Repeat the same call when a restore was cut off. It finishes what is missing.
- A restored key counts its age from the restore. When the current key was restored, the next rotation by age is a whole `rotation-age` away; rotate at once if that is too late.
- A key that no row names is deleted again by the next maintenance run. Bring the rows back before that run.

A refused restore changes nothing and throws a `KeyRestoreException`, whose `reason()` says why.

| Reason | Meaning |
|---|---|
| `KEY_EXISTS` | there is a key of this version, and it is not the deleted one |
| `RECORD_EXISTS` | the version record is there and can be read |
| `NOTHING_RETAINED` | the store no longer has the value of the key, or neither an earlier record nor a key |
| `VALUES_DIFFER` | several deleted keys of this version exist, and they are not the same |
| `CHANGED_BY_ANOTHER` | another process wrote the version record at the same moment |

An application that refuses to start cannot make the call. This class reads the same configuration without starting the application, and it also rotates a key at once when nobody can reach the application. It has to be in the deployed jar before the emergency, so add it now.

```java
/** Reads the configuration of the application without starting it: no database, no web server, no other bean. */
public class KeyCommand {

    // rotate <purpose> <current version>, restore <purpose> <version>, or restore <purpose> for the version record
    public static void main(String[] args) throws Exception {
        SpringApplication command = new SpringApplication(KeyCommand.class);
        command.setWebApplicationType(WebApplicationType.NONE);
        try (ConfigurableApplicationContext context = command.run()) {
            Rotating settings = KeyStores.settings(context.getEnvironment());
            KeyStore store = KeyStores.create(settings);
            try {
                if (args[0].equals("rotate")) {
                    KeyRotation rotation = KeyRotation.create(settings, store);
                    System.out.println(rotation.rotate(rotation.next(args[1], args[2])));
                } else if (args.length == 2) {
                    KeyRestore.create(settings, store).restoreRecord(args[1]);
                } else {
                    KeyRestore.create(settings, store).restore(args[1], args[2]);
                }
            } finally {
                if (store instanceof AutoCloseable closeable) {
                    closeable.close();
                }
            }
        }
    }
}
```

```bash
# Restore the key v2 of the purpose encryption
java -Dloader.main=com.example.library.KeyCommand -cp library.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher restore encryption v2

# Restore the version record of the purpose encryption
java -Dloader.main=com.example.library.KeyCommand -cp library.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher restore encryption

# Rotate the key of the purpose encryption, whose current version is v2
java -Dloader.main=com.example.library.KeyCommand -cp library.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher rotate encryption v2
```

The command needs the configuration of the application and access to its key store, wherever that is: a directory, an S3 bucket or an S3-compatible server. Run it on the machine that holds the directory, or with the credentials of the bucket. A rotation prints the version record with the time of the switch. The running instances follow it, and their maintenance job converts the data. The same command run twice is refused with `UNEXPECTED_VERSION`, so the key is rotated once.

## Start without a lost key

The application does not start when rows name a key the store does not have, or when the key to write with is missing. The message names each version, the number of rows and the setting that starts without it.

```text
Rows name key versions that the key store does not hold. Restore a key that was deleted within the recovery time (KeyRestore.restore). Otherwise bring the bucket or directory of the key store back that holds it. When neither is possible, start without the key: the data made with it stays unreadable. For that, set what is named with it, several separated by commas:
  purpose 'encryption' version v1 (1 rows, setting simplix.encryption.rotating.allow-missing=encryption:v1)
```

Restore the key when it was deleted within the recovery time, or else bring the bucket or directory back that holds it. Only when neither is possible, start the application with the setting of the message.

```bash
java -jar library.jar --simplix.encryption.rotating.allow-missing=encryption:v1
```

- The data made with the lost key stays unreadable. The converters read it as empty, `EncryptionService.decrypt` throws a `KeyDeclaredMissingException`, and the maintenance reports the rows as failed or remaining.
- When the lost key is the current one, the start makes a new key and sends `KEY_REPLACED`. It then waits for the switch, 60 seconds by default, since other instances may still write with the lost key they hold in memory. Stopping the application during this wait takes until the switch.
- The started instance sends no `STORE_UNAVAILABLE` for the lost key while it waits. Another instance that runs without the setting and does not hold the lost key can still send it before the switch.
- When the whole store is lost, list every version the rows name, separated by commas, such as `encryption:v1,encryption:v2`. The message contains the setting of one purpose, and the next start is refused for the next purpose. Collect the values of all purposes in one setting, such as `encryption:v1,encryption:v2,email-hash:v1`. A purpose of which no row names a key gets its first key like a new environment.
- An entity without `@DynamicUpdate` stores the empty values over the ciphertext at its next save, and a key that turns up later cannot bring them back: see [Encrypting columns](en/encryption/encrypting-columns.md). The entity `LicenseRegistration` of simplix-license writes all of its columns.
- The login keys of simplix-auth are stored under the purpose `encryption`. After a start without its key they cannot be read, and no token can be issued. Call `JweKeyRotationService.rotateKey()` once: it makes a new login key, and all users sign in again.
- Remove the setting after the key was restored, or after no row names it any more.

Rows reported as `invalid` hold something else in the place of the version. No setting starts without them: correct the rows, or the count of the `KeyUsage`.

## Before a deployment

- The production profile does not use the `simple` provider.
- No key, master key or salt is in the repository or in an image.
- Every key version that stored rows use is configured.
- With the rotating provider: the bucket has versioning, default encryption and a lifecycle rule, every encrypted or hashed column has a `KeyUsage`, those of the SimpliX tables included, both jobs are scheduled, somebody receives the events, and the jar contains an operator command such as `KeyCommand`.
- The connection to Vault uses TLS.
- Someone is named who rotates keys, and the steps were rehearsed outside production.

## Related documents

- [Choosing a key provider](en/encryption/choosing-a-key-provider.md)
- [Rotating keys](en/encryption/rotating-keys.md)
- [Troubleshooting](en/encryption/troubleshooting.md)
