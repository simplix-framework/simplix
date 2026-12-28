# 컬럼 암호화

엔티티에서는 평문을 다루면서 데이터베이스의 컬럼을 암호화해 보관하는 방법을 설명합니다. 필드에 지정할 내용, 컬럼 너비, 암호화한 값으로 행을 찾는 방법, 암호화한 컬럼에서 사용할 수 없는 기능을 다룹니다.

## 필드 지정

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

변환기는 엔티티를 기록할 때 암호화하고 읽을 때 복호화합니다. 서비스, DTO, JSON에서는 `ursula@example.com`을 사용하고, 테이블에는 `v2:<iv>:<ciphertext>` 형식의 값이 저장됩니다. `null`과 빈 문자열은 암호화하지 않고 그대로 저장합니다.

그 밖의 값은 형식과 관계없이 모두 암호화합니다. 코드에서 `EncryptionService`로 암호화한 값은 변환기가 없는 컬럼에 저장하세요. 변환기가 있는 컬럼에 저장하면 값이 두 번 암호화되고, 다시 읽은 엔티티의 속성에는 평문이 아닌 암호문이 있습니다.

## 컬럼 너비 산정

암호화한 값은 원문보다 깁니다. 버전, 16자의 IV, Base64로 표현한 암호문으로 구성되며, 암호문은 원문보다 3분의 1 길어지고 16바이트 태그가 추가됩니다. 아래 길이는 버전 이름이 6자일 때 측정한 값입니다.

| 원문 | 라틴 문자 | 한글 |
|---|---|---|
| 10자 | 60 | 88 |
| 20자 | 72 | 128 |
| 50자 | 112 | 248 |
| 100자 | 180 | 448 |
| 255자 | 388 | 1068 |
| 1000자 | 1380 | 4048 |

길이는 버전 길이에 18을 더하고, 원문과 태그의 3바이트마다 4자를 더한 값입니다: `버전 + 18 + 4 × ceil((바이트 수 + 16) / 3)`. 한글 한 글자는 UTF-8에서 3바이트입니다. 허용하는 가장 긴 원문과 사용할 가장 긴 버전 이름을 기준으로 컬럼 크기를 정하거나 `TEXT` 컬럼을 사용하세요.

## 암호화한 값으로 행 조회

같은 원문을 암호화해도 결과가 매번 다르므로 `WHERE email = ?` 조건은 일치하지 않습니다. 정규화한 값의 해시를 별도 컬럼에 보관하고 해시로 검색하세요.

```java
public interface ReaderRepository extends SimpliXBaseRepository<Reader, String> {

    Optional<Reader> findByEmailHash(String emailHash);
}

public Optional<Reader> findByEmail(String email) {
    return readerRepository.findByEmailHash(HashingUtils.hash(email.trim().toLowerCase()));
}
```

저장할 때와 검색할 때 같은 방식으로 값을 정규화하세요. 값의 유일성은 해시 컬럼에 유일 인덱스를 지정해 보장합니다.

### 키를 사용한 해시

`HashingUtils.hash`는 키를 사용하지 않으므로, 테이블의 사본을 확보한 사람이 이미 알고 있는 주소 목록을 해싱해 비교할 수 있습니다. [rotating 프로바이더](ko/encryption/choosing-a-key-provider.md)를 사용하면 `KeyedHasher` 빈으로 HMAC-SHA256을 계산할 수 있습니다. 이 해시는 용도별 키로 계산하므로 키가 없는 사람은 같은 값을 만들 수 없습니다. 해시를 계산한 키의 버전도 해시와 함께 저장하세요.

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

- [필드 지정](#필드-지정)의 엔티티에서 `setEmail` 메서드를 제거하세요. 키를 사용하지 않는 해시를 setter에서 저장하면 안 되기 때문입니다. 메서드를 제거하면 Lombok이 주소만 저장하는 setter를 생성합니다. 주소는 `change`에서만 저장하고, 이때 두 해시 컬럼도 함께 저장합니다.
- `email-hash`는 애플리케이션에서 정한 용도입니다. `simplix.encryption.rotating.purposes` 아래에 `convert`로 선언합니다.
- `hash(purpose, text)`는 새 데이터를 기록하는 키로 해시를 계산해 16진수 64자리와 키 버전을 반환합니다. `null`이나 빈 문자열에는 `null`을 반환하므로, 필수가 아닌 값은 먼저 확인하세요.
- `candidates(purpose, text)`는 애플리케이션에 있는 키마다 해시를 하나씩 반환합니다. 키를 교체한 뒤 모든 행을 변환할 때까지는 이전 키의 해시와 새 키의 해시가 테이블에 함께 있으므로, 모든 후보를 `IN` 조건으로 검색하세요. 빈 문자열에는 후보가 없습니다.
- 문자열은 전달받은 그대로 해싱합니다. 앞뒤 공백 제거와 소문자 변환은 애플리케이션 코드에서 처리하고, 저장할 때와 검색할 때 같은 방식을 사용하세요.
- 두 키 버전의 행이 함께 있는 동안에는 같은 주소라도 버전마다 해시가 다르므로, 유일 인덱스로 값의 유일성을 보장할 수 없습니다. 새 값을 저장하기 전에 `candidates`로 검색하세요.
- 해시 컬럼에도 `KeyUsage`를 등록하세요. 등록하지 않으면 행을 새 키로 변환하지 못하고, 행에서 사용 중인 이전 키를 삭제할 수 있습니다. 등록 방법은 [키 교체](ko/encryption/rotating-keys.md)에서 설명합니다.

## 변경한 컬럼만 저장

Hibernate는 엔티티를 갱신할 때 변경하지 않은 컬럼까지 모두 기록합니다. 암호화한 컬럼이나 해시 컬럼이 있는 엔티티에 `@DynamicUpdate`를 지정하면 값이 바뀐 컬럼만 기록합니다.

```java
@Entity
@DynamicUpdate
@Table(name = "readers")
@Getter
@Setter
@NoArgsConstructor
public class Reader extends SimpliXBaseEntity<String> {
```

다음 두 경우에 필요합니다.

- 애플리케이션이 실행되는 동안 행을 새 키로 변환할 때: 변환하기 전에 읽은 엔티티에는 이전 해시와 이전 키 버전이 있습니다. 모든 컬럼을 갱신하면 변환한 행에 이 두 값을 다시 기록합니다.
- 키가 유실되어 그 키 없이 애플리케이션을 시작했을 때: 변환기는 그 키로 만든 값을 빈 값으로 읽습니다. 모든 컬럼을 갱신하면 암호문을 빈 문자열로 덮어쓰므로, 나중에 키를 복원해도 값을 읽을 수 없습니다. [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md)에서 자세히 설명합니다.

## 암호화한 컬럼의 제약

| 사용할 수 없는 기능 | 대안 |
|---|---|
| 값에 대한 인덱스나 유일 제약 | 해시 컬럼에 인덱스 지정 |
| `LIKE` 등 부분 일치 검색 | 이메일 주소의 도메인처럼 민감하지 않은 부분을 별도 컬럼에 보관 |
| 값 기준 정렬 | 조회 후 메모리에서 정렬하거나 다른 컬럼으로 정렬 |
| SQL, JPQL, 네이티브 쿼리에서 컬럼 비교 | 엔티티를 읽어 Java에서 비교 |

## 기존 데이터가 있는 테이블 암호화

1. 컬럼 너비를 늘린 뒤 변환기를 추가합니다. 아직 평문인 행은 그대로 읽습니다. 변환기는 암호화 형식이 아닌 값을 변경하지 않고 반환합니다.
2. 이후에는 값이 바뀔 때 암호화해 기록합니다. 값을 바꾸지 않고 저장하면 암호화하지 않습니다. `@DynamicUpdate`를 지정하면 바뀌지 않은 컬럼은 갱신에서 제외하고, 바뀐 내용이 없는 엔티티는 기록하지 않기 때문입니다. 이런 행의 평문은 테이블에 그대로 남습니다.
3. 남은 행은 `EncryptionService.encrypt`로 암호화하고, 이전 값을 비교하는 `UPDATE`로 배치 단위로 저장합니다.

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

처음에는 빈 문자열을 전달하고, 그다음부터는 반환된 ID를 전달해 `null`이 반환될 때까지 호출하세요. `visitor:Kim:Seoul`처럼 콜론으로 구분한 세 부분으로 되어 있고 `v`나 `static`으로 시작하는 평문은 암호화한 값으로 판단해 건너뜁니다. 이런 행은 직접 수정하세요. rotating 프로바이더에서는 유지 관리 작업에서 평문 행을 암호화합니다. [키 교체](ko/encryption/rotating-keys.md)에서 설명합니다.

## 저장된 값 확인

```sql
SELECT reader_id, email FROM readers;
-- 01a2...  v2:kYp1c0Vd3mF6Qw9x:Zm9vYmFyYmF6...
```

네이티브 쿼리는 변환기를 거치지 않으므로 저장된 값을 그대로 조회합니다. 버전 접두어가 없는 값은 아직 전환하지 않은 평문 행입니다.

## 관련 문서

- [코드에서 값 암호화](ko/encryption/encrypting-values-in-code.md)
- [키 교체](ko/encryption/rotating-keys.md)
- [민감한 데이터 보호](ko/core/protecting-sensitive-data.md)
