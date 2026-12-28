# Encrypting columns

How to keep a column encrypted in the database while the entity works with the plain value: what to put on the field, how wide to make the column, how to find a row by an encrypted value, and what an encrypted column can no longer do.

## Mark the fields

```java
@Entity
@Table(name = "readers")
@Getter
@Setter
@NoArgsConstructor
public class Reader extends SimpliXBaseEntity<String> {

    @Id
    @UuidV7Generator
    @Column(name = "reader_id")
    private String readerId;

    @Column(nullable = false, length = 80)
    private String name;

    // Stored encrypted, read back as plain text
    @Convert(converter = AesEncryptionConverter.class)
    @Column(length = 512)
    private String email;

    // Finds the row without decrypting anything
    @Column(name = "email_hash", length = 44)
    private String emailHash;

    @Convert(converter = AesEncryptionConverter.class)
    @Column(length = 128)
    private String phone;

    public void setEmail(String email) {
        this.email = email;
        this.emailHash = email == null ? null : HashingUtils.hash(email.trim().toLowerCase());
    }

    @Override
    public String getId() {
        return readerId;
    }

    @Override
    public void setId(String id) {
        this.readerId = id;
    }
}
```

The converter encrypts when the entity is written and decrypts when it is read. Services, DTOs and JSON see `ursula@example.com`; the table holds a value such as `v2:<iv>:<ciphertext>`. A `null` and an empty text are stored as they are; neither is encrypted.

Every other value is encrypted, whatever it looks like. A value your code has encrypted with `EncryptionService` belongs in a column without a converter: the converter would encrypt it a second time, and the entity would hold the ciphertext after a read.

## Make the column wide enough

An encrypted value is longer than its text: the version, a 16-character IV and the ciphertext in Base64, which grows by a third and carries a 16-byte tag. The lengths below were measured with a 6-character version name.

| Text | Latin letters | Hangul |
|---|---|---|
| 10 characters | 60 | 88 |
| 20 characters | 72 | 128 |
| 50 characters | 112 | 248 |
| 100 characters | 180 | 448 |
| 255 characters | 388 | 1068 |
| 1000 characters | 1380 | 4048 |

The length is the length of the version, plus 18, plus four characters for every three bytes of the text and its tag: `version + 18 + 4 × ceil((bytes + 16) / 3)`. A Hangul character is three bytes in UTF-8. Size the column for the longest text you accept and for the longest version name you will use, or use a `TEXT` column.

## Find a row by an encrypted value

Two encryptions of the same text differ, so `WHERE email = ?` never matches. Keep a hash of the normalised value in a second column and search by that.

```java
public interface ReaderRepository extends SimpliXBaseRepository<Reader, String> {

    Optional<Reader> findByEmailHash(String emailHash);
}

public Optional<Reader> findByEmail(String email) {
    return readerRepository.findByEmailHash(HashingUtils.hash(email.trim().toLowerCase()));
}
```

Normalise the value the same way when it is stored and when it is searched. Put a unique index on the hash column to keep the value unique.

### Hash with a key

`HashingUtils.hash` uses no key. Whoever has a copy of the table can hash a list of known addresses and compare. With the [rotating provider](en/encryption/choosing-a-key-provider.md) the bean `KeyedHasher` computes an HMAC-SHA256 with the key of a purpose instead, which nobody can repeat without the key. Store the version of the key beside the hash.

```java
    // HMAC-SHA256 in hexadecimal, and the version of the key it was made with
    @Column(name = "email_hash", length = 64)
    private String emailHash;

    @Column(name = "email_hash_version", length = 20)
    private String emailHashVersion;
```

```java
public interface ReaderRepository extends SimpliXBaseRepository<Reader, String> {

    Optional<Reader> findByEmailHashIn(Collection<String> emailHashes);
}
```

```java
@Component
@RequiredArgsConstructor
public class ReaderEmails {

    private final KeyedHasher keyedHasher;
    private final ReaderRepository readerRepository;

    public void change(Reader reader, String email) {
        KeyedHash hash = keyedHasher.hash("email-hash", normalise(email));
        reader.setEmail(email);
        reader.setEmailHash(hash.value());
        reader.setEmailHashVersion(hash.keyVersion());
    }

    public Optional<Reader> find(String email) {
        List<String> hashes = keyedHasher.candidates("email-hash", normalise(email)).stream()
            .map(KeyedHash::value)
            .toList();
        return readerRepository.findByEmailHashIn(hashes);
    }

    static String normalise(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
```

- Remove the method `setEmail` from the entity of [Mark the fields](#mark-the-fields), since a setter must no longer write the hash without a key. Lombok then generates one that sets the address alone. `change` is the only place that writes the address, and it writes both hash columns with it.
- `email-hash` is a purpose of the application, declared as `convert` under `simplix.encryption.rotating.purposes`.
- `hash(purpose, text)` uses the key that new data is written with and returns 64 hexadecimal digits with the version of the key. For a `null` or empty text it returns `null`, so check an optional value first.
- `candidates(purpose, text)` returns one hash for every key the application holds. After a rotation the rows carry hashes of the old and of the new key until all of them are converted, so search with `IN` over all candidates. An empty text has no candidates.
- The text is hashed as it is given. Trimming it and changing it to lower case is up to your code, in the same way for storing and for searching.
- A unique index does not keep the value unique while rows of two key versions exist, since the same address has a different hash under each. Search with `candidates` before you save a new one.
- Register a `KeyUsage` for the hash column, so that the rows are moved to a new key and an old key is not deleted too early: see [Rotating keys](en/encryption/rotating-keys.md).

## Write changed columns only

On an update Hibernate writes every column of an entity, also the ones nobody has changed. Put `@DynamicUpdate` on an entity with encrypted or hashed columns, and an update writes only the columns whose value has changed.

```java
@Entity
@DynamicUpdate
@Table(name = "readers")
@Getter
@Setter
@NoArgsConstructor
public class Reader extends SimpliXBaseEntity<String> {
```

It matters in two cases.

- A job converts the rows to a new key while the application runs. An entity that was read before the conversion holds the old hash and its old key version, and an update of all columns writes both back.
- A key is lost and the application was started without it. The converters then read the values made with this key as empty, and an update of all columns stores the empty text over the ciphertext, which a restored key could have read: see [Keeping keys safe](en/encryption/keeping-keys-safe.md).

## What an encrypted column cannot do

| Not possible | Instead |
|---|---|
| an index or a unique constraint on the value | index the hash column |
| `LIKE` and other partial matches | keep a searchable part in its own column, such as the domain of an e-mail address, when the part is not sensitive |
| sorting by the value | sort in memory after reading, or by another column |
| comparing the column in SQL, JPQL or a native query | read the entity and compare in Java |

## Encrypt a table that already has data

1. Widen the column, then add the converter. A row that still holds plain text is read as it is: the converter returns a value that is not in the encrypted format unchanged.
2. From then on a value is written encrypted when it changes. A save that leaves it as it was does not encrypt it: with `@DynamicUpdate` the column is not part of the update, and an entity without any change is not written at all. The plain text of these rows stays in the table.
3. Encrypt the rows that are left with `EncryptionService.encrypt` and an `UPDATE` that compares the old value, in batches.

```java
@Transactional
public String encryptPlainRows(String afterId, int batchSize) {
    List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
        SELECT reader_id, email FROM readers
        WHERE email <> '' AND reader_id > ? ORDER BY reader_id LIMIT ?
        """, afterId, batchSize);

    for (Map<String, Object> row : rows) {
        String stored = (String) row.get("email");
        if (!encryptionService.isEncrypted(stored)) {
            // Changes nothing when the application has written the value in the meantime
            jdbcTemplate.update("UPDATE readers SET email = ? WHERE reader_id = ? AND email = ?",
                encryptionService.encrypt(stored).getData(), row.get("reader_id"), stored);
        }
    }
    return rows.isEmpty() ? null : (String) rows.get(rows.size() - 1).get("reader_id");
}
```

Call it with an empty text first and then with the ID it returned, until it returns `null`. Plain text of three parts separated by colons that begins with `v` or `static`, such as `visitor:Kim:Seoul`, looks encrypted and is passed over: correct such a row by hand. With the rotating provider the maintenance encrypts the plain rows, as [Rotating keys](en/encryption/rotating-keys.md) describes.

## Check what is stored

```sql
SELECT reader_id, email FROM readers;
-- 01a2...  v2:kYp1c0Vd3mF6Qw9x:Zm9vYmFyYmF6...
```

A native query shows the stored value, since it does not pass the converter. A value without the version prefix is a plain row that was not migrated yet.

## Related documents

- [Encrypting values in code](en/encryption/encrypting-values-in-code.md)
- [Rotating keys](en/encryption/rotating-keys.md)
- [Protecting sensitive data](en/core/protecting-sensitive-data.md)
