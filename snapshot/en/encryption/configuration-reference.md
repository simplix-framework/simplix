# Configuration reference

Every property of the module, under `simplix.encryption`.

| Property | Default | Meaning |
|---|---|---|
| `enabled` | `true` | switches the module on |
| `provider` | `simple` | `simple`, `configurable`, `managed`, `vault` or `rotating` |
| `static-key` | a development text | the text the simple provider derives its key from |
| `simple.allow-rotation` | `false` | lets the simple provider accept a rotation call; it keeps one key either way |
| `configurable.current-version` | none | the version that encrypts new values |
| `configurable.keys.<version>.key` | none | a 32-byte key in Base64 |
| `configurable.keys.<version>.deprecated` | `false` | the version decrypts only |
| `key-store-path` | none | the directory of the managed provider's key files |
| `master-key`, `salt` | none | what the managed provider derives its first key from |
| `rotation.enabled` | `true` | lets the managed provider rotate by age |
| `rotation.days` | `90` | the age at which a key is rotated |
| `auto-rotation` | `true` | checks the age on a schedule |
| `vault.enabled` | `true` | lets the Vault provider call Vault |
| `vault.path` | `secret/encryption` | no effect: no code reads it; the keys are always under `secret/encryption/keys` |
| `vault.namespace` | none | no effect: no code reads it; set `spring.cloud.vault.namespace` |

## The rotating provider

These properties are read with `provider: rotating` only. A wrong value stops the start, and the message names the property.

| Property | Default | Meaning |
|---|---|---|
| `rotating.purposes.<purpose>` | `encryption: convert` | the rule of a purpose: `convert` moves its data to a new key, `keep` leaves it with the old one. Declared purposes are added to the default |
| `rotating.store` | none, required | where the keys are kept: `file` or `s3`. Use one bucket or directory per database, and never share it between environments |
| `rotating.file.directory` | none, required with `store: file` | the directory of the keys, created when it does not exist |
| `rotating.s3.bucket` | none, required with `store: s3` | the bucket of the keys |
| `rotating.s3.region` | `us-east-1` | the region of the bucket |
| `rotating.s3.endpoint` | none | the endpoint of a server compatible with S3; blank for AWS |
| `rotating.s3.path-style-access` | `true` | names the bucket in the path instead of the host name, as RustFS and MinIO need it |
| `rotating.s3.credentials` | `static` | `static` signs with the two keys below, `chain` with the default credentials chain of the AWS SDK |
| `rotating.s3.access-key`, `rotating.s3.secret-key` | none | required with `static`; with `chain` neither may be set |
| `rotating.allow-missing` | none | lost keys to start without, as `<purpose>:v<number>`, several separated by commas |
| `rotating.poll-interval` | `30s` | the time from one poll of the key store to the next |
| `rotating.retry-interval` | `10s` | the time to the next poll while a key is unavailable |
| `rotating.poll-timeout` | `3s` | the longest a request to the bucket may take, repetitions included. A read without an answer is repeated after a third of it, so it has to be at least three times the slowest read of the bucket. Above `5s`, with the other defaults, `reference-time` and `switch-delay` have to be higher too: see [Rules between the times](#rules-between-the-times) |
| `rotating.reference-time` | `35s` | how long an instance uses its keys after the last good poll |
| `rotating.clock-margin` | `25s` | how far the clocks of two instances may be apart. A slow write of the version record takes up to the `poll-timeout` of it |
| `rotating.switch-delay` | `60s` | the time from the publication of a new key to its first use |
| `rotating.rotation-age` | `90d` | the age from which `KeyRotation.due` asks for a new key |
| `rotating.deletion-delay` | `24h` | the time after a switch before which no older key is deleted |
| `rotating.unavailable-notice-after` | `60s` | how long a purpose is without a key before `STORE_UNAVAILABLE` is sent |
| `rotating.recovery` | `30d` | how long `store: file` keeps deleted keys and replaced version records; in S3 the lifecycle rule of the bucket decides |
| `rotating.batch-size` | `500` | the most rows one batch of a conversion takes, at least 1 |

### Rules between the times

| Rule | Why |
|---|---|
| `reference-time` is at least `poll-interval` and `poll-timeout` together | otherwise an instance gives out no key although every poll succeeds |
| `switch-delay` is at least `reference-time` and `clock-margin` together | otherwise one instance may write with the old key after another has switched |
| `rotation-age`, `deletion-delay` and `recovery` are at least `switch-delay` | a key that is still used for writing would be replaced, deleted or removed for good |

`poll-interval` and `retry-interval` are at least 100 milliseconds. `poll-timeout`, `reference-time` and `switch-delay` have to be above zero, and `clock-margin` and `unavailable-notice-after` must not be negative.

Write every time with its unit, such as `30s`, `24h` or `90d`. A number without a unit is read as milliseconds. A time that falls below its minimum because of that is refused, for example `deletion-delay: 24`:

```text
simplix.encryption.rotating.deletion-delay is 24ms and cannot be below the switch-delay of 60s. A number without a unit is read as milliseconds
```

`poll-timeout`, `clock-margin` and `unavailable-notice-after` have no such minimum: `clock-margin: 25` is accepted and allows the clocks a difference of 25 milliseconds only.

## Related documents

- [Choosing a key provider](en/encryption/choosing-a-key-provider.md)
- [Rotating keys](en/encryption/rotating-keys.md)
