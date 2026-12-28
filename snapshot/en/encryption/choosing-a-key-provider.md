# Choosing a key provider

Where the encryption keys come from. A key provider hands the service the current key and the earlier ones by version; which provider is used follows from `simplix.encryption.provider` and the active Spring profile.

| Provider | Keys are kept | Rotation | Use it for |
|---|---|---|---|
| `simple` | in one configured text | none | development and tests |
| `configurable` | in configuration, one entry per version | by changing the configuration | deployments that manage secrets through configuration, such as Kubernetes Secrets |
| `managed` | in files on disk | automatic, by age | servers without a secret manager |
| `vault` | in HashiCorp Vault | in Vault | production with Vault |
| `rotating` | in an S3 bucket or a directory, one key per version | by scheduled jobs of the application, while it runs | several instances, keys outside the database and the configuration, more than one kind of key |

## Which provider is active

| Provider | Registered when |
|---|---|
| `configurable` | `provider: configurable`, in any profile |
| `rotating` | `provider: rotating`, in any profile |
| `vault` | the profile `prod`, `staging` or `vault` is active, Spring Vault is on the classpath, and `provider` is `vault` or not set |
| `managed` | the profile `file-based`, `managed` or `staging` is active and `provider: managed` |
| `simple` | the profile `dev`, `test`, `local` or no profile is active, and none of the above applies |

> ⚠ A profile such as `prod` with neither Spring Vault nor `provider: configurable` or `rotating` leaves no key provider. Set the provider explicitly for every environment that is not development.

A `KeyProvider` bean of your own replaces all of them except `rotating`: with `provider: rotating` the encryption uses the provider of the module, whatever other beans exist.

## Simple

```yaml
simplix:
  encryption:
    static-key: ${ENCRYPTION_STATIC_KEY}
```

The key is derived from `static-key`. Without it a built-in development text is used, and the provider logs `SimpleKeyProvider initialized - DO NOT USE IN PRODUCTION` at start. It keeps no versions: changing the text makes the stored data unreadable.

## Configurable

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

```bash
# A key is 32 random bytes in Base64
openssl rand -base64 32
```

New values are encrypted with `current-version`. Every listed version can decrypt; a version marked `deprecated` decrypts only. The application refuses to start when `current-version` is missing, is not among the keys or is deprecated, or when a key is not 32 bytes.

## Managed

```yaml
spring:
  profiles:
    active: managed

simplix:
  encryption:
    provider: managed
    key-store-path: /var/lib/library/keys
    master-key: ${ENCRYPTION_MASTER_KEY}
    salt: ${ENCRYPTION_SALT}
    rotation:
      enabled: true
      days: 90
```

Keys are files under `key-store-path`, listed in `metadata.json`; the directory and the files are readable by the application user only. The first key is derived from `master-key` and `salt` with PBKDF2. When a key is older than `rotation.days` a new one is generated. With a ShedLock `LockProvider` bean the rotation is locked, so that several instances that share the directory rotate once.

## Vault

```yaml
spring:
  profiles:
    active: prod
  cloud:
    vault:
      uri: https://vault.example.com
      authentication: KUBERNETES

simplix:
  encryption:
    provider: vault
```

Add `spring-cloud-starter-vault-config`. Keys are read from `secret/encryption/keys/<version>`, each with a Base64 `key` field, and the current version is named in the `version` field of `secret/encryption/keys/current`. The path is fixed.

```bash
vault secrets enable -version=1 -path=secret kv
vault kv put secret/encryption/keys/v1 key="$(head -c 32 /dev/urandom | base64)"
vault kv put secret/encryption/keys/current version=v1
```

- The `secret/` mount has to be a key-value engine of version 1. On a version 2 mount, which a Vault in development mode creates by default, the provider cannot read the path and the application does not start: `Vault initialization failed`.
- Write the first key and the `current` entry before the application starts for the first time. The provider does not start without them.
- To rotate, write the new key under a new version and point `current` at it. Keep the earlier versions: rows encrypted with them are decrypted with them.

## Rotating

The module makes the keys itself and keeps them in a key store, which is an S3 bucket or a directory. The first start makes the first key. Every instance reads the store at short intervals, and all of them begin to write with a new key at the same moment, so a key is replaced without a restart.

The application adds two things, which [Rotating keys](en/encryption/rotating-keys.md) shows: a `KeyUsage` bean for the data made with a key, and scheduled jobs that replace the keys and move the data. Without the jobs the first key stays in use.

> ⚠ A change to `rotating` from another provider imports no key. The rotating provider starts with keys of its own, stored values stay under their old versions, and the application does not start while rows name them. Choose it before the first value is stored, or move the stored values in a step of your own.

### Purposes and their rule

A purpose is a set of keys for one use. `EncryptionService` and the converters use the purpose `encryption`, which exists without a setting. Declare a purpose for each other use, such as the [hash of an e-mail address](en/encryption/encrypting-columns.md), so that its keys are replaced on their own.

```yaml
simplix:
  encryption:
    provider: rotating
    rotating:
      purposes:
        email-hash: convert
        visitor-hash: keep
      store: file
      file:
        directory: /var/lib/library/keys
```

| Rule | For data that | After a rotation |
|---|---|---|
| `convert` | can be made again, such as an encrypted value, or the hash of a value that is also stored encrypted | the data moves to the new key, and the old key is deleted |
| `keep` | cannot be made again, because the original is not stored, such as the hash of a visitor card | new data uses the new key, and an old key stays as long as a row names it |

- Declared purposes are added to `encryption: convert`. A name is made of lower-case letters and digits, with single hyphens between them.
- Declare a purpose with a hyphen in the configuration file. An environment variable cannot carry the hyphen: `SIMPLIX_ENCRYPTION_ROTATING_PURPOSES_EMAIL_HASH` becomes `email.hash`, and the application does not start.
- Decide on the rule before the first key is made. It is stored with each key, and a key whose stored rule differs from the configured one is not deleted.
- The settings are read from the environment when the application starts. Changing the `SimpliXEncryptionProperties` bean in code changes nothing.

### Keys in a directory

`store: file` is meant for development and tests. The directory is created when it does not exist, readable by the application user only (directories `rwx------`, files `rw-------`), and has to be on a file system with hard links. Each purpose has a folder of its own with a file per key, such as `keys/encryption/v1`, and the file `version`, which names the current key. Deleted keys stay under `.deleted` for the time of `recovery`, 30 days by default.

### Keys in an S3 bucket

```yaml
simplix:
  encryption:
    provider: rotating
    rotating:
      store: s3
      s3:
        bucket: library-keys
        endpoint: https://s3.example.com
        access-key: ${KEY_STORE_ACCESS_KEY}
        secret-key: ${KEY_STORE_SECRET_KEY}
```

For AWS S3 leave `endpoint` out and set `region`. With `credentials: chain` the requests are signed with the default credentials chain of the AWS SDK, such as the role of a container, and neither key may be set. The end-to-end tests of the module run against RustFS.

The store needs the AWS SDK for Java from 2.29.21 on the classpath. The starter brings it with simplix-file; an application that uses simplix-encryption alone adds `software.amazon.awssdk:s3`.

The server has to support conditional writes, which are a `PutObject` with `If-None-Match` or `If-Match`. They decide which of several instances makes a key. A server that ignores the two headers lets one instance overwrite the key of another.

Use a bucket for the keys alone, with one bucket per database, never shared between environments. The maintenance counts the rows of its own database only, and deletes a key that another one still needs. Prepare the bucket before the first start.

```bash
aws s3api create-bucket --bucket library-keys
aws s3api put-bucket-versioning --bucket library-keys --versioning-configuration Status=Enabled
aws s3api put-bucket-encryption --bucket library-keys --server-side-encryption-configuration \
  '{"Rules":[{"ApplyServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"}}]}'
aws s3api put-bucket-lifecycle-configuration --bucket library-keys --lifecycle-configuration \
  '{"Rules":[{"ID":"recovery","Status":"Enabled","Filter":{"Prefix":"keys/"},"NoncurrentVersionExpiration":{"NoncurrentDays":30}}]}'
```

Outside the region `us-east-1`, `create-bucket` also needs `--create-bucket-configuration LocationConstraint=<region>`. For a server compatible with S3 add `--endpoint-url <endpoint>` to each command.

| Setting of the bucket | Why | Checked at the start |
|---|---|---|
| versioning on | a deleted key and a replaced version record can be restored from their earlier versions | yes |
| default encryption SSE-S3 (`AES256`) | the server encrypts the keys on its disks | only that a default encryption is set, not which one |
| a lifecycle rule that removes noncurrent versions | it decides how long a deleted key can be restored; without it a deleted key stays in the bucket for ever | no |
| public access blocked, and a bucket policy that refuses every other principal and requests without TLS; on AWS it may also refuse requests from outside the VPC endpoint of the application | whoever reads the bucket reads the keys, and nothing but the application may write to it | no |

The role or user of the application needs these permissions.

| Permission | On | For |
|---|---|---|
| `s3:ListBucket`, `s3:ListBucketVersions` | the bucket | finding the keys, and the deleted ones for a restore |
| `s3:GetBucketVersioning`, `s3:GetEncryptionConfiguration` | the bucket | the checks at the start; RustFS names the second one `s3:GetBucketEncryption` |
| `s3:GetObject`, `s3:GetObjectVersion`, `s3:GetObjectTagging` | `keys/*` | reading keys, version records and rules |
| `s3:PutObject`, `s3:PutObjectTagging` | `keys/*` | writing a new key with its rule, and the version record |
| `s3:DeleteObject` | `keys/*`, denied on `keys/*/version` | deleting an unused key; a version record is never deleted |

On AWS S3 the role can be limited further, so that nobody overwrites a key with it. Allow `s3:PutObject` with these conditions only. They are an addition for AWS S3 and were not tried on any server, AWS S3 included.

| `s3:PutObject` on | Only with the condition key |
|---|---|
| `keys/*` | `s3:if-none-match`, for a new key and the first version record |
| `keys/*/version` | `s3:if-none-match` or `s3:if-match`, which replaces the version record |

Do not grant `s3:DeleteObjectVersion` or a permission that changes the settings of the bucket. Without them, somebody who takes over the application cannot destroy a deleted key before the lifecycle rule removes it.

> ⚠ RustFS refuses every write to a bucket with this default encryption until the server has the environment variable `RUSTFS_SSE_S3_MASTER_KEY`, 32 random bytes in Base64. Keep a copy of this value outside the server: when it is lost, every key in the bucket is lost with it.

### Rollback to an earlier release

An earlier release does not know a column that a later one has begun to encrypt, so its `KeyUsage` beans do not count the rows of that column. Its maintenance deletes a key these rows still need as soon as `deletion-delay` has passed since the last switch, 24 hours by default. Stop the maintenance job with such a rollback, and start it again with the later release.

## Related documents

- [Rotating keys](en/encryption/rotating-keys.md)
- [Keeping keys safe](en/encryption/keeping-keys-safe.md)
- [Configuration reference](en/encryption/configuration-reference.md)
