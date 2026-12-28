# 키 교체

암호화 키를 교체하는 방법을 설명합니다. 저장된 값마다 키 버전이 기록되어 있으므로 일괄 전환 시점이 필요 없습니다. 새 값은 즉시 새 키를 사용하고, 기존 값은 계속 읽을 수 있으며, 기존 행은 원하는 속도로 재암호화합니다.

아래 단계는 `configurable`, `managed`, `vault` 프로바이더에 적용합니다. `rotating` 프로바이더에서는 애플리케이션을 실행하면서 예약 작업으로 처리합니다. [rotating 프로바이더의 키 교체](#rotating-프로바이더의-키-교체)를 참고하세요.

## 1단계. 새 키 추가

configurable 프로바이더에서는 버전을 추가해 현재 버전으로 지정하고, 이전 버전을 deprecated로 표시합니다. 그다음 인스턴스를 재시작합니다.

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

managed 프로바이더는 현재 키가 `rotation.days`보다 오래되면 새 키를 직접 생성하고, vault 프로바이더는 Vault에 지정된 버전을 따릅니다.

## 2단계. 기존 행 재암호화

버전 접두어가 현재 버전이 아닌 값을 찾아 `reencrypt`로 다시 저장하세요. 사용량이 적은 시간에 배치 단위로 처리합니다.

```java
@Transactional
public String reencryptReaders(String afterId, int batchSize) {
    List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
        SELECT reader_id, email FROM readers
        WHERE email <> '' AND email NOT LIKE ? AND reader_id > ?
        ORDER BY reader_id LIMIT ?
        """, keyProvider.getCurrentVersion() + ":%", afterId, batchSize);

    for (Map<String, Object> row : rows) {
        String readerId = (String) row.get("reader_id");
        String stored = (String) row.get("email");
        try {
            String renewed = encryptionService.reencrypt(stored).getData();
            // Changes nothing when the application has written the value in the meantime
            jdbcTemplate.update("UPDATE readers SET email = ? WHERE reader_id = ? AND email = ?",
                renewed, readerId, stored);
        } catch (EncryptionService.DecryptionException e) {
            // Passed over, so that one row does not end the batch
            log.warn("The email of reader {} cannot be decrypted and was left as it is", readerId);
        }
    }
    return rows.isEmpty() ? null : (String) rows.get(rows.size() - 1).get("reader_id");
}
```

변환기를 거치면 평문이 반환되므로 쿼리로 컬럼을 직접 조회합니다. 메서드를 처음 호출할 때는 빈 문자열을 전달하고, 그다음부터는 반환된 ID를 전달해 `null`이 반환될 때까지 호출하세요.

복호화할 수 없는 행은 그대로 두고 행의 ID를 로그에 기록합니다. 이런 행에는 콜론이 있는 평문이나 키를 읽을 수 없는 값이 저장되어 있습니다. 행을 수정하거나 키를 복구한 뒤 빈 문자열부터 다시 호출하세요.

## 3단계. 이전 키 제거

이전 접두어를 사용하는 행이 없으면 설정이나 저장소에서 이전 버전을 제거합니다. 이 키로 암호화한 백업을 보관하는 동안에는 키 사본을 보관하세요. 백업을 복원할 때 필요합니다.

## rotating 프로바이더의 키 교체

키는 모듈에서 생성하고, 모든 인스턴스는 같은 시각에 새 키로 전환합니다. 애플리케이션에서는 키로 만든 데이터를 등록하고 작업 두 개를 실행합니다. 하나는 오래된 키를 교체하는 작업이고, 다른 하나는 데이터를 새 키로 변환한 뒤 이전 키를 삭제하는 작업입니다.

| 구분 | 하는 일 |
|---|---|
| 모듈 | 첫 키를 생성하고, 모든 인스턴스를 같은 시각에 새 키로 전환하고, 교체 · 변환 · 삭제 · 복원을 실행하는 메서드를 제공합니다 |
| 애플리케이션 | 데이터를 등록하고, 작업 두 개를 예약하고, 관리자가 키를 교체하거나 복원할 화면이나 명령을 만듭니다 |

모듈에는 예약 작업, 화면, 터미널 명령이 없습니다. 터미널 명령의 예제는 [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md#키-복원)에 있습니다.

### 키를 사용하는 데이터 등록

키로 만든 컬럼이나 그 밖의 데이터마다 `KeyUsage` 빈을 하나씩 등록하세요. 이 빈이 키 사용처(key usage)입니다. 모듈은 애플리케이션을 시작할 때, 데이터를 변환할 때, 키를 삭제하기 전에 키 사용처를 호출합니다. 다음은 암호화한 컬럼 `readers.email`의 키 사용처입니다.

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
                String renewed = (encryptionService.isEncrypted(stored)
                    ? encryptionService.reencrypt(stored)
                    : encryptionService.encrypt(stored)).getData();
                // Changes nothing when the application has written the value in the meantime
                converted += jdbcTemplate.update(
                    "UPDATE readers SET email = ? WHERE reader_id = ? AND email = ?", renewed, readerId, stored);
            } catch (EncryptionService.DecryptionException | KeyDeclaredMissingException e) {
                // Writes nothing: a key that is declared missing may still be restored
                failures.add(new Failure(readerId, "unreadable"));
            }
        }
        String lastId = rows.size() < limit ? null : (String) rows.get(rows.size() - 1).get("reader_id");
        return new Batch(lastId, converted, failures);
    }
}
```

- `countByVersion`은 키가 필요한 모든 행을 값에 기록된 버전별로 집계합니다. 빈 문자열처럼 버전이 아닌 값은 `invalid` 버전으로 보고됩니다. 이런 행이 있으면 애플리케이션이 시작되지 않고, 키도 삭제하지 않습니다.
- `convert`는 `afterId` 다음 행부터 ID 순서로 최대 `limit`개를 처리하고, 마지막으로 확인한 ID를 반환합니다. 남은 행이 없으면 `null`을 반환합니다. 모듈은 `null`을 받을 때까지 이 메서드를 호출합니다. 실패한 행은 건너뛰고 다음 실행에서 다시 처리합니다.
- `UPDATE`에서는 이전 값을 조건으로 비교하세요. 비교하지 않으면 행을 읽은 뒤에 사용자가 저장한 값을 변환한 값으로 덮어씁니다.
- `allow-missing`에 지정한 유실된 키로 만든 값은([키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md)) 다시 기록하면 안 됩니다. `EncryptionService`는 이 값을 복호화할 때 `KeyDeclaredMissingException`을 발생시키고, 변환기는 빈 값으로 읽습니다. 행을 그대로 두고 `Failure`로 보고하세요. 나중에 키를 복원하면 값을 다시 읽을 수 있습니다.
- `Failure`에는 행의 ID와 `unreadable`처럼 직접 정한 코드를 넣습니다. 코드는 로그와 이벤트에 기록되므로, 저장된 값이나 예외 메시지를 넣지 마세요.
- `KeyUnavailableException`은 처리하지 말고 그대로 전달하세요. 이 예외가 발생하면 실행을 끝내고, 남은 행은 다음 실행에서 처리합니다.
- 키 사용처는 생성되는 동안 암호화를 실행하는 빈에 의존하면 안 됩니다. 새 환경에서 처음 시작할 때는 키를 생성하기 전에 키 사용처를 호출하므로, 이런 의존성이 있으면 순환 참조 오류로 시작에 실패합니다.

평문 행이 남아 있는 테이블에서는 집계 조건에 `AND REGEXP_LIKE(email, '^v[0-9]+:[^:]+:[^:]+$')`를 추가하세요. 추가하지 않으면 평문 행이 `invalid`로 보고되어 애플리케이션이 시작되지 않습니다. 이 조건을 추가하면 콜론으로 구분한 세 부분으로 되어 있고 첫 부분이 `v`와 숫자인 값만 집계합니다. 이 함수는 H2와 PostgreSQL 15 이상에서 사용할 수 있습니다.

변환할 때는 `isEncrypted`가 `false`를 반환하는 값을 모두 암호화하며, `note: moved`나 `10:30:45`처럼 콜론이 있는 평문도 암호화합니다. 실행 보고서에 `unreadable`로 보고된 행이 없으면 이 조건을 제거하세요. 다음 평문은 변환한 뒤에도 남습니다.

- 세 부분으로 되어 있고 첫 부분이 `v`나 `static`으로 시작하는 평문(예: `visitor:Kim:Seoul`): `isEncrypted`는 `true`를 반환하지만 복호화할 수는 없으므로, 실행할 때마다 이 행을 `unreadable`로 보고합니다. 직접 수정하세요. 조건을 제거하면 이 행이 `invalid`로 집계되어 애플리케이션이 시작되지 않습니다.
- 세 부분으로 되어 있고 첫 부분이 `v`와 숫자인 평문(예: `v2:Kim:Seoul`): 키 `v2`를 사용하는 행으로 집계하므로, 키 저장소에 이 키가 없으면 애플리케이션이 시작되지 않습니다. rotating 프로바이더로 전환하기 전에 이런 행을 찾아 직접 수정하세요.
- 현재 버전과 콜론으로 시작하는 평문(예: `v1: draft`): `convert`의 쿼리에서 제외되므로 다음에 키를 교체한 뒤에 암호화합니다.

> ⚠ 이 조건은 평문 행이 남아 있는 테이블에만 사용하세요. 다른 프로바이더에서 `v<number>` 형식이 아닌 버전으로 암호화한 값이 있는 테이블에는 사용하면 안 됩니다. 이런 값은 집계에서 제외되므로 애플리케이션이 그대로 시작됩니다. 버전이 `v`나 `static`으로 시작하지 않으면 변환할 때 평문으로 판단해 한 번 더 암호화합니다.

> ⚠ 한 용도의 데이터는 빠짐없이 키 사용처로 등록하세요. 키 저장소를 함께 사용하는 모든 애플리케이션과 모든 릴리스에 등록해야 합니다. 등록한 데이터에서 사용하지 않는 키는 다음 전환 시각에서 `deletion-delay`(기본값 24시간)가 지나면 삭제하며, 복원할 수 있는 기간이 지나면 완전히 없어집니다. 그 키로 만든 데이터 중 등록하지 않은 데이터는 더 이상 읽을 수 없습니다.

같은 테이블의 `phone` 컬럼과 SimpliX 모듈의 테이블도 등록 대상입니다. 모듈에는 이 테이블의 키 사용처가 포함되어 있지 않습니다.

| 테이블 | 암호화한 컬럼 | 등록이 필요한 애플리케이션 |
|---|---|---|
| `jwe_keys` 또는 직접 구현한 `JweKeyStore`의 테이블 | `encrypted_public_key`, `encrypted_private_key` | [simplix-auth](ko/auth/rotating-keys.md)의 키 교체 모드를 사용하는 애플리케이션 |
| `license_registration` | `product_key`, `license_token`, `activation_secret` | simplix-license의 등록 정보를 데이터베이스에 보관하는 애플리케이션 |

용도에 키 사용처가 하나도 없으면 그 용도의 키는 삭제하지 않습니다. 하지만 키 저장소가 유실되었거나 다른 저장소가 설정되어 있어도 새 환경과 구분할 수 없으므로, 기존 행을 읽을 수 없는 새 키로 애플리케이션이 시작됩니다. 시작할 때 이런 용도마다 경고를 로그에 기록하고, 첫 키를 생성할 때마다 로그를 한 줄 기록합니다.

```text
⚠ No KeyUsage is registered for key purpose 'visitor-hash': a lost or wrong key store cannot be told from a new environment, and no key of the purpose is ever deleted
ℹ Made the first key v1 of purpose 'visitor-hash', since the key store holds none and no registered KeyUsage counts a row that names one
```

### 해시 컬럼 등록

`KeyedHasher`로 만든 해시는([컬럼 암호화](ko/encryption/encrypting-columns.md)) 키 버전을 별도 컬럼에 저장하고, 원본 값에서 다시 계산합니다. 키 사용처는 위와 같은 형태의 빈입니다. 이름은 `readers.email_hash`, 용도는 `email-hash`로 지정하고, 세 번째 의존성으로 `KeyedHasher`를 추가하세요. 나머지 두 메서드는 다음과 같습니다.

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
                if (email == null || email.isBlank()) {
                    // The hash cannot be computed again without its original
                    failures.add(new Failure(readerId, "no-original"));
                    continue;
                }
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

원본 값이 없는 행은 코드 `no-original`로 실패하고, 기존 해시는 그대로 남습니다. 이런 행이 있는 동안에는 이전 키를 삭제하지 않으므로, 더 이상 필요 없는 행에서는 해시를 제거하세요.

규칙이 `keep`인 용도의 키 사용처는 집계만 합니다. `convert`는 호출되지 않으므로 `UnsupportedOperationException`을 발생시키도록 작성하세요.

### 작업 예약

큰 테이블의 변환은 몇 시간이 걸릴 수 있으므로, 두 작업에는 전용 스케줄러와 작업이 실행되는 동안 계속 연장되는 잠금이 필요합니다. 예제에서는 ShedLock으로 잠금을 획득하며, [여러 인스턴스에서 실행](ko/scheduler/running-on-several-instances.md)에서 설명하는 `shedlock` 테이블을 사용합니다.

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

- `due(purpose)`는 현재 키가 `rotation-age`(기본값 90일)보다 오래되었으면 교체할 내용을 반환하고, 그렇지 않으면 빈 값을 반환합니다. `rotate(change)`는 키를 생성하고 저장소에서 다시 읽어 확인한 뒤 게시합니다. 모든 인스턴스는 게시한 뒤 `switch-delay`(기본값 60초)가 지난 전환 시각부터 새 키로 기록합니다.
- `run(purpose, stop)`은 행을 현재 키로 변환하고, 사용하는 행이 없는 키를 삭제합니다. 규칙이 `keep`이면 변환하지 않습니다. `batch-size`(기본값 500)개씩 배치로 처리하며, 배치마다 먼저 `stop`을 확인합니다. `stop`이 `true`이면 실행을 끝내고, 남은 행은 다음 실행에서 처리합니다. 처리할 내용이 없으면 집계만 합니다.
- 작업마다 잠금이 따로 있습니다. 변환하는 동안에도 키를 교체할 수 있습니다. 이때 진행 중인 변환은 중단되고, 다음 실행에서 행을 더 새로운 키로 변환합니다.
- 잠금은 1분 동안 유효하고 30초마다 연장됩니다. 작업 중에 인스턴스가 중단되면 늦어도 1분 뒤에 잠금이 해제됩니다. `KeepAliveLockProvider`에는 30초보다 짧은 잠금 시간을 지정할 수 없습니다.
- `defaultCandidate = false`는 이 스케줄러를 다른 작업의 스케줄러와 분리합니다. 지정하지 않으면 Spring Boot가 기본 스케줄러를 등록하지 않아, 애플리케이션의 모든 작업이 이 스케줄러를 함께 사용합니다.
- 목록에는 규칙이 `keep`인 용도를 포함해 모든 용도를 넣으세요. `keep` 용도의 키도 오래되면 교체하고, 마지막 행이 없어지면 유지 관리 작업에서 삭제합니다.

### 실행 보고서 확인

```text
Report[purpose=encryption, state=ENDED, toVersion=v2, remaining={v1=1}, converted=4, failed=[FailedRows[usage=readers.email, reason=unreadable, rows=1, firstIds=[01a2af2b-8573-7909-a5f2-6597745c31e1]]], error=null, deleted=[]]
```

| 필드 | 내용 |
|---|---|
| `state` | `KeyMaintenance.State` 값. 현재 키의 전환 시각 전이면 `NOT_STARTED`, `stop`이 `true`를 반환했거나 실행 중에 키를 다시 교체했으면 `STOPPED`, 그 밖에는 `ENDED`입니다. 오류로 끝난 실행도 `ENDED`입니다 |
| `toVersion` | 행을 변환한 대상 버전 |
| `converted` | 변환한 행의 수 |
| `remaining` | 이전 버전을 사용하는 행의 버전별 개수. 버전이 없는 행은 `invalid`로 집계합니다 |
| `failed` | 변환하지 못한 행. 키 사용처와 사유별로 묶고, 처음 10개의 ID를 포함합니다 |
| `error` | 실행을 끝낸 예외의 클래스 이름. 예외가 없으면 `null` |
| `deleted` | 키를 삭제한 버전 |

`remaining`이 비어 있을 때 남은 행이 없다고 판단하려면 `state`가 `NOT_STARTED`가 아니고 `error`가 `null`이어야 합니다. 두 조건 중 하나라도 맞지 않으면 집계하기 전에 실행이 끝났을 수 있습니다.

다음 조건을 모두 충족하면 키를 삭제합니다.

- 실행이 중단되지 않았습니다.
- 현재 키로 전환한 뒤 `deletion-delay`(기본값 24시간)가 지났습니다.
- 용도에 등록된 키 사용처가 있고, 그 키를 사용하는 행과 `invalid` 행이 없습니다.
- 키와 함께 저장된 규칙이 설정과 같습니다.

### 즉시 교체

키 노출이 의심되거나, 키 저장소에서 유실된 현재 키를 복원할 수 없거나, 절차를 연습할 때는 기간이 지나기 전에 교체하세요.

```java
KeyRotation.Change change = keyRotation.next("encryption", "v1");
VersionRecord record = keyRotation.rotate(change);
```

`next`는 교체할 내용을 반환하며 아무것도 변경하지 않습니다. 예제에서는 `v1`에서 `v2`로 교체하는 내용입니다. 관리자가 먼저 확인한 뒤 실행하도록 만들 수 있습니다. 두 번째 인자는 호출하는 쪽에서 현재 버전으로 알고 있는 버전이며, `null`이면 현재 버전을 확인하지 않습니다. `VersionRecord`의 `current`는 새 키의 버전, `previous`는 이전 키의 버전, `switchAt`은 전환 시각입니다.

애플리케이션 없이 터미널에서 교체하려면 [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md#키-복원)의 명령을 사용하세요.

> ⚠ 키 저장소에서 현재 키가 유실되면 유지 관리 작업에서 사유가 `current`인 `KEY_MISSING` 이벤트를 발행합니다. 이때는 인스턴스를 재시작하거나 새로 배포하지 말고, 키도 교체하지 마세요. 유실된 키가 실행 중인 인스턴스의 메모리에만 남아 있을 수 있습니다. 먼저 키를 복원하세요. 복원할 수 없을 때만 용도의 키를 한 번 교체하고, 데이터를 모두 변환할 때까지 인스턴스를 재시작하거나 키를 다시 교체하지 마세요. 인스턴스는 현재 키와 직전 키만 보관합니다. 예제의 `v1`처럼 유실된 버전을 두 번째 인자로 지정하면, 키를 다시 교체하려고 할 때 `next`가 `UNEXPECTED_VERSION`으로 거부합니다. 자세한 절차는 [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md#사용할-수-있는-키가-없을-때)에서 설명합니다.

`rotate`에서 `KeyStoreException`이 발생해도 키가 이미 교체되었을 수 있습니다. 저장소에 기록한 뒤 응답만 받지 못한 경우입니다. 교체 여부를 확인하려면 예제처럼 이전 버전을 두 번째 인자로 지정해 `next`를 다시 호출하세요. 교체할 내용이 반환되면 키가 교체되지 않은 것이므로, 반환된 내용으로 교체하면 됩니다. `UNEXPECTED_VERSION`이 발생하면 키가 이미 교체된 것입니다. 두 번째 인자가 `null`이면 전환 시각까지는 `SWITCH_PENDING`이 발생합니다. 전환 시각이 지나면 그다음 교체 내용이 반환되며, 이때 `from()`은 새 버전입니다.

두 메서드와 `due`는 교체할 수 없을 때 `KeyRotationException`을 발생시킵니다. 사유는 `reason()`으로 확인합니다.

| 사유 | 의미 |
|---|---|
| `SWITCH_PENDING` | 직전에 교체한 키의 전환 시각이 지나지 않았습니다. 전환 시각은 `switchAt()`이 반환합니다 |
| `UNEXPECTED_VERSION` | 현재 버전이 예상한 버전과 다릅니다 |
| `CHANGED_BY_ANOTHER` | 다른 인스턴스에서 먼저 교체했거나, 이전 시도가 새 키를 저장한 뒤 게시하기 전에 중단되었습니다. `next`를 다시 호출하세요. 현재 버전이 그대로이면 키가 교체되지 않았으므로 새로 받은 내용으로 교체해야 합니다. 키가 노출되었을 때는 노출된 키를 계속 사용하고 있지 않은지 반드시 확인하세요 |
| `READ_BACK_DIFFERS` | 저장소에서 다시 읽은 키가 기록한 키와 다릅니다. 현재 키를 계속 사용합니다 |
| `NO_RECORD` | 용도에 버전 기록이 없습니다. [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md)를 참고하세요 |

`KeyProvider.rotateKey()`는 rotating 프로바이더에서 지원하지 않으며, 호출하면 `UnsupportedOperationException`이 발생합니다.

## 관련 문서

- [키 프로바이더 선택](ko/encryption/choosing-a-key-provider.md)
- [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md)
- [코드에서 값 암호화](ko/encryption/encrypting-values-in-code.md)
