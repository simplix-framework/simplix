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

변환기를 거치면 평문이 반환되므로 쿼리로 컬럼을 직접 조회합니다. 반환되는 행이 없을 때까지 반복하세요.

## 3단계. 이전 키 제거

이전 접두어를 사용하는 행이 없으면 설정이나 저장소에서 이전 버전을 제거합니다. 이 키로 암호화한 백업을 보관하는 동안에는 키 사본을 보관하세요. 백업을 복원할 때 필요합니다.

## rotating 프로바이더의 키 교체

키는 모듈에서 생성하고, 모든 인스턴스는 같은 시각에 새 키로 전환합니다. 애플리케이션에서는 키로 만든 데이터를 등록하고 작업 두 개를 실행합니다. 하나는 오래된 키를 교체하는 작업이고, 다른 하나는 데이터를 새 키로 변환한 뒤 이전 키를 삭제하는 작업입니다.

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

- `countByVersion`은 키가 필요한 모든 행을 값에 기록된 버전별로 집계합니다. 빈 문자열처럼 버전이 아닌 값은 `invalid` 버전으로 보고됩니다. 이런 행이 있으면 애플리케이션이 시작되지 않고, 키도 삭제하지 않습니다.
- `convert`는 `afterId` 다음 행부터 ID 순서로 최대 `limit`개를 처리하고, 마지막으로 확인한 ID를 반환합니다. 남은 행이 없으면 `null`을 반환합니다. 모듈은 `null`을 받을 때까지 이 메서드를 호출합니다. 실패한 행은 건너뛰고 다음 실행에서 다시 처리합니다.
- `UPDATE`는 이전 값을 조건으로 비교하므로, 같은 시각에 애플리케이션이 기록한 값을 덮어쓰지 않습니다.
- `Failure`에는 행의 ID와 `unreadable`처럼 직접 정한 코드를 넣습니다. 코드는 로그와 이벤트에 기록되므로, 저장된 값이나 예외 메시지를 넣지 마세요.
- `KeyUnavailableException`은 처리하지 말고 그대로 전달하세요. 이 예외가 발생하면 실행을 끝내고, 남은 행은 다음 실행에서 처리합니다.
- 키 사용처는 생성되는 동안 암호화를 실행하는 빈에 의존하면 안 됩니다. 새 환경에서 처음 시작할 때는 키를 생성하기 전에 키 사용처를 호출하므로, 이런 의존성이 있으면 순환 참조 오류로 시작에 실패합니다.

평문 행이 남아 있는 테이블에서는 집계 조건에 `AND email LIKE 'v%:%:%'`를 추가하세요. 추가하지 않으면 평문 행이 `invalid`로 보고됩니다. 위의 변환은 첫 실행에서 평문 행도 암호화하므로, 그 뒤에는 이 조건을 제거해도 됩니다.

> ⚠ 한 용도의 데이터는 빠짐없이 키 사용처로 등록하세요. 등록한 데이터에서 사용하지 않는 키는 삭제하며, 그 키로 만든 데이터 중 등록하지 않은 데이터는 더 이상 읽을 수 없습니다. 같은 테이블의 `phone` 컬럼과 [simplix-auth](../../../simplix-auth/docs/ko/rotating-keys.md)가 암호화해 저장하는 로그인 키도 등록 대상입니다. 용도에 키 사용처가 하나도 없으면 그 용도의 키는 삭제하지 않습니다. 하지만 키 저장소가 유실되면 새 환경으로 판단하고, 기존 행을 읽을 수 없는 새 키로 시작합니다.

### 해시 컬럼 등록

`KeyedHasher`로 만든 해시는([컬럼 암호화](./encrypting-columns.md)) 키 버전을 별도 컬럼에 저장하고, 원본 값에서 다시 계산합니다. 키 사용처는 위와 같은 형태의 빈입니다. 이름은 `readers.email_hash`, 용도는 `email-hash`로 지정하고, 세 번째 의존성으로 `KeyedHasher`를 추가하세요. 나머지 두 메서드는 다음과 같습니다.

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

규칙이 `keep`인 용도의 키 사용처는 집계만 합니다. `convert`는 호출되지 않으므로 `UnsupportedOperationException`을 발생시키도록 작성하세요.

### 작업 예약

큰 테이블의 변환은 몇 시간이 걸릴 수 있으므로, 두 작업에는 전용 스케줄러와 작업이 실행되는 동안 계속 연장되는 잠금이 필요합니다. 예제에서는 ShedLock으로 잠금을 획득하며, [여러 인스턴스에서 실행](../../../simplix-scheduler/docs/ko/running-on-several-instances.md)에서 설명하는 `shedlock` 테이블을 사용합니다.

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

키 노출이 의심되거나 절차를 연습할 때는 기간이 지나기 전에 교체하세요.

```java
KeyRotation.Change change = keyRotation.next("encryption", "v1");
VersionRecord record = keyRotation.rotate(change);
```

`next`는 교체할 내용을 반환하며 아무것도 변경하지 않습니다. 예제에서는 `v1`에서 `v2`로 교체하는 내용입니다. 관리자가 먼저 확인한 뒤 실행하도록 만들 수 있습니다. 두 번째 인자는 호출하는 쪽에서 현재 버전으로 알고 있는 버전이며, `null`이면 현재 버전을 확인하지 않습니다. `VersionRecord`의 `current`는 새 키의 버전, `previous`는 이전 키의 버전, `switchAt`은 전환 시각입니다.

두 메서드와 `due`는 교체할 수 없을 때 `KeyRotationException`을 발생시킵니다. 사유는 `reason()`으로 확인합니다.

| 사유 | 의미 |
|---|---|
| `SWITCH_PENDING` | 직전에 교체한 키의 전환 시각이 지나지 않았습니다. 전환 시각은 `switchAt()`이 반환합니다 |
| `UNEXPECTED_VERSION` | 현재 버전이 예상한 버전과 다릅니다 |
| `CHANGED_BY_ANOTHER` | 다른 인스턴스에서 먼저 교체했습니다. 추가로 할 일은 없습니다 |
| `READ_BACK_DIFFERS` | 저장소에서 다시 읽은 키가 기록한 키와 다릅니다. 현재 키를 계속 사용합니다 |
| `NO_RECORD` | 용도에 버전 기록이 없습니다. [키 안전하게 운영하기](./keeping-keys-safe.md)를 참고하세요 |

`KeyProvider.rotateKey()`는 rotating 프로바이더에서 지원하지 않으며, 호출하면 `UnsupportedOperationException`이 발생합니다.

## 관련 문서

- [키 프로바이더 선택](./choosing-a-key-provider.md)
- [키 안전하게 운영하기](./keeping-keys-safe.md)
- [코드에서 값 암호화](./encrypting-values-in-code.md)
