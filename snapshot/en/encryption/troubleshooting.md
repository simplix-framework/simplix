# Troubleshooting simplix-encryption

Symptoms an application meets with encryption, the cause of each and what to change.

| Symptom | Cause | What to do |
|---|---|---|
| Reading a row fails with `DecryptionException: Failed to decrypt data` | the stored value was changed, or it was encrypted with a key the provider no longer has under that version | restore the key of that version; with the configurable provider keep every version that still has rows |
| Every stored value became unreadable after a configuration change | the `static-key` of the simple provider was changed; it keeps one key | put the earlier text back, and move to a provider with versions before changing keys |
| The application does not start in a profile such as `prod` | no key provider matches the profile and the properties | set `simplix.encryption.provider` explicitly, and add Spring Vault for `vault` |
| The application refuses to start with the configurable provider | `current-version` is missing, is not among the keys or is deprecated, or a key is not 32 bytes | correct the configuration; create keys with `openssl rand -base64 32` |
| A save fails because the value is too long for the column | an encrypted value is longer than its text | size the column with the table in [Encrypting columns](en/encryption/encrypting-columns.md) |
| A query by an encrypted column finds nothing | every encryption of the same text gives a different value | search by a hash column |
| Some rows show plain text in the table | they were written before the converter was added, and their value has not changed since; a save that leaves the value as it was does not encrypt it | encrypt them with `EncryptionService.encrypt` and an `UPDATE` that compares the old value, as in [Encrypting columns](en/encryption/encrypting-columns.md) |
| The log shows `SimpleKeyProvider initialized - DO NOT USE IN PRODUCTION` | the simple provider is active | choose `configurable`, `managed`, `vault` or `rotating` outside development |
| `simplix.encryption.vault.namespace` has no effect | no code reads the property | set the namespace with `spring.cloud.vault.namespace` |
| The application does not start: `Vault initialization failed` | the `secret/` mount is a key-value engine of version 2, or `secret/encryption/keys/current` does not exist | use a version 1 mount at `secret/`, and write the first key and the `current` entry before the first start |

## The application does not start with the rotating provider

| Message | Cause | What to do |
|---|---|---|
| `simplix.encryption.rotating.store is not set. It is file or s3`, or `Not set, and required with ...` | a required property is missing | set the properties the message names |
| `... is 24ms and cannot be below the switch-delay of 60s. A number without a unit is read as milliseconds`, `... is 30ms and cannot be below 100ms. A number without a unit is read as milliseconds`, or `The times of simplix.encryption.rotating.* do not fit together` | a time without a unit, or times that break a rule | write the unit, and keep to the rules in the [Configuration reference](en/encryption/configuration-reference.md) |
| `simplix.encryption.rotating.purposes has the purpose 'email.hash'` | the purpose `email-hash` was set by an environment variable, which cannot carry the hyphen | declare it in the configuration file |
| `The key store bucket '...' does not have versioning enabled`, `... has no default encryption` or `... does not exist` | the bucket is not prepared | prepare it as in [Choosing a key provider](en/encryption/choosing-a-key-provider.md) |
| `Cannot ... in the key store bucket '...'` | the bucket cannot be reached, or the role lacks a permission. One failed check stops the start | check the endpoint, the credentials and the permissions; after a short outage, start the application again |
| `Cannot use the key store directory ...` or `Cannot write to the key store directory ...` | the application user may not write there | correct the owner of the directory, or `rotating.file.directory` |
| `Rows name key versions that the key store does not hold` | a key was deleted or lost, or the application uses another key store than before | check that the bucket or directory is the right one. Then, in this order: restore the key when it was deleted within the recovery time, bring the bucket or directory back that holds it, or start without it. [Keeping keys safe](en/encryption/keeping-keys-safe.md) describes each |
| the same message after `provider` was changed to `rotating` | the change imports no key: the stored values name versions of the earlier provider | set the earlier provider again, and move the values in a step of your own before the next change |
| the same message with `version invalid` | a `KeyUsage` counts rows that name no version, such as plain rows of a table that is being migrated | leave plain rows out of the count until they are converted, and correct the other ones |
| `Purpose '...' has no version record, the key store holds no key of it, and rows name keys of it` | the whole key store is lost, or another one is configured, or `provider` was changed to `rotating` | check the setting. Then, in this order: restore the keys and the version record when they were deleted within the recovery time, bring the bucket or directory back, or start without the keys. The message contains the setting for this purpose; collect those of all purposes in one |
| `Purpose '...' has no version record, the key store holds the keys ... Restore the version record` | only the version record is lost | call `KeyRestore.restoreRecord` from an operator command, or bring the bucket or directory back that holds it; no setting starts without the record |
| `No request can be accepted without a key to write with` | the current key is missing although no row names it, or the store cannot be read | restore the key, or do what the message says after the purpose |
| `The new key v1 of purpose '...' does not read back as it was written` | the store returned something else than was written | check the store; no data was encrypted with this key |
| `The key usage '...' is of purpose '...', which has no data rule` | a `KeyUsage` names a purpose that is not declared | declare it under `rotating.purposes` |
| a circular reference that includes a `KeyUsage` bean, at the first start only | the usage depends on a bean that encrypts while it is created | read the data in the usage with `JdbcTemplate`, without that bean |

## While the application runs with the rotating provider

| Symptom | Cause | What to do |
|---|---|---|
| `Key for purpose '...' is unavailable: ...` | the instance has not been able to read the key store, or it does not hold the key to write with and the store lacks it | bring the store or the key back; the instance goes on by itself after the next good poll |
| the event `KEY_MISSING` with the reason `current`, and `The key store has lost the current key ...` in the log, while all requests succeed | the store has lost the key to write with; the running instances go on with the copy in their memory | restart nothing, deploy nothing and rotate nothing. Restore the key. Only when it cannot be restored, rotate the purpose once, and neither restart nor rotate again until the data has been moved: see [Keeping keys safe](en/encryption/keeping-keys-safe.md#when-no-key-is-available) |
| `rotate` fails with `CHANGED_BY_ANOTHER` although nobody else has rotated | an earlier attempt stored the key of the new version and stopped before it was published | call `KeyRotation.next` again and rotate with the new change |
| the maintenance reports rows as `unreadable` whose column holds plain text | the text looks like an encrypted value: three parts separated by colons that begin with `v` or `static` | correct the rows by hand, as [Rotating keys](en/encryption/rotating-keys.md) describes |
| the same outage is answered with 500 instead of 503 | Hibernate wrapped the exception, and no handler looks for it in the causes | add the handler of [Keeping keys safe](en/encryption/keeping-keys-safe.md) |
| an encrypted column holds a value like `v2:...` after it was read | the code encrypted the value before the converter did | give the converter the plain value, or remove it from the column |
| a key stays older than `rotation-age` | no job calls `KeyRotation.due` and `rotate` | schedule it as in [Rotating keys](en/encryption/rotating-keys.md) |
| an old key is never deleted | rows still name it, a row is `invalid`, the purpose has no `KeyUsage`, or the stored rule differs from the configured one | read `remaining` of the report and the `JOB_FAILED` events |

## Related documents

- [How simplix-encryption works](en/encryption/how-it-works.md)
- [Choosing a key provider](en/encryption/choosing-a-key-provider.md)
