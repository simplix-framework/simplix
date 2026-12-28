# 키 교체

사용자를 로그아웃시키지 않고 토큰 암호화 키를 교체하는 방법을 설명합니다. 키 교체 모드에서는 키를 암호화해 데이터베이스에 보관합니다. 새 키로 새 토큰을 암호화하고, 이전 키로는 이전에 발급한 토큰을 계속 복호화합니다.

![교체 후에는 새 키로 새 토큰을 암호화합니다. 이전 키는 복호화에만 사용하며, 가장 긴 토큰 유효 시간과 버퍼가 지나면 삭제할 수 있습니다.](../../../docs/assets/figures/auth-rotating-keys-lifecycle.ko.svg)

## 준비

- [simplix-encryption](../../../simplix-encryption/README.ko.md) 설정. 키를 저장하기 전에 이 모듈로 암호화합니다.
- 키를 저장할 테이블

## 1단계. 키 저장소 구현

데이터베이스 테이블을 사용하는 `JweKeyStore`를 구현합니다. 키의 생성과 암호화는 모듈이 처리하고, 저장소는 키를 저장하고 조회하는 역할만 합니다.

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

| `JweKeyData` 필드 | 내용 |
|---|---|
| `version` | `jwe-v1795531864917-a1dc1bfc` 같은 키 식별자. 토큰의 `kid`로 사용합니다 |
| `encryptedPublicKey`, `encryptedPrivateKey` | 암호화한 키 쌍 |
| `active` | 새 토큰을 암호화하는 키인지 여부 |
| `createdAt` | 키의 생성 시각 |
| `expiresAt` | 키를 삭제할 수 있는 시각. 활성 키이면 `null`입니다 |
| `initializationMarker` | 여러 인스턴스가 동시에 같은 키를 만들지 않도록 하는 표시. 첫 키는 `INITIAL`, 다른 키를 교체한 키는 `AFTER-<version>`입니다. 이 컬럼에 유일 제약을 지정하세요 |

- `findCurrent`는 활성 키 중에서 `createdAt`이 가장 최근인 키를 반환합니다. 교체가 중간에 중단되면 활성 키가 두 개 남을 수 있습니다. 이때 더 오래된 키를 반환하면 이후의 모든 교체를 다른 인스턴스에서 이미 실행한 것으로 판단합니다.
- `expireAt`은 교체된 키의 만료 시각을 지정하고, 활성 키에 만료 시각이 있으면 제거합니다. 기본 구현은 키를 읽어 `save`에 전달하므로, `save`가 행을 추가하기만 한다면 이 메서드를 재정의하세요. 위 예제처럼 `expires_at`만 갱신하면 같은 시각에 변경된 다른 값을 되돌리지 않습니다.
- `expires_at` 컬럼은 `null`을 허용해야 합니다. 데이터베이스가 `null`을 거부하면 `rotateKey()`에서 `JweKeyException`이 발생하고 키는 생성되지 않습니다.
- 교체할 때 기록하는 `initialization_marker` 값은 33자 이상입니다. 컬럼이 이보다 짧으면 키를 교체할 수 없습니다.
- `findExpired`는 삭제할 수 있는 키를 반환합니다. 위 저장소 메서드처럼 활성 상태가 아니면서 `expiresAt`이 지난 키만 반환하세요. 만료 시각이 없는 키는 만료되지 않은 키입니다.
- `deleteByVersion`과 `findExpired`의 기본 구현은 아무것도 삭제하지 않습니다. 이 메서드를 구현하지 않은 저장소는 모든 키를 계속 보관합니다. `cleanupExpiredKeys()`가 호출하는 `deleteExpired()`에도 기본 구현이 있습니다. 기본 구현은 `findExpired()`가 반환한 키를 `deleteByVersion`으로 하나씩 삭제하고 삭제한 키의 수를 반환합니다. 저장소에서 SQL 문 하나로 삭제할 수 있으면 이 메서드를 재정의하세요.
- `initialization_marker`에 유일 제약을 지정하면 여러 인스턴스가 동시에 시작하거나 키를 교체해도 한 인스턴스만 키를 저장합니다. 나머지 인스턴스는 저장된 키를 읽습니다. 저장이 거부되었을 때는 저장소에 `initialization_marker` 값이 같은 키가 있거나 교체 대상이 아닌 다른 키가 현재 키일 때만 다른 인스턴스에서 먼저 교체한 것으로 판단합니다. 그 밖의 이유로 거부되면 예외가 발생합니다.

## 2단계. 키 교체 모드 설정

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

키 교체 모드를 켤 때 `encryption-key`와 `encryption-key-location`을 제거하세요. 키 교체 모드의 키가 생성되면 정적 키는 더 이상 사용하지 않으며, 정적 키로 암호화한 토큰은 거부됩니다.

`auto-initialize`가 켜져 있으면 애플리케이션을 시작할 때 저장소가 비어 있는 경우 첫 키를 생성합니다. 로그에서 확인할 수 있습니다.

```
JWE key rotation completed, new version: jwe-v1795531864917-a1dc1bfc
JweKeyRotationService configured - keySize: 2048 bits, retention: 604800 + 86400 seconds, autoCleanup: false
```

## 3단계. 주기적 교체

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

`rotateKey()`는 키를 생성해 활성 키로 지정하고, 교체된 키의 만료 시각을 지정한 뒤 새 버전을 반환합니다. 같은 시각에 다른 인스턴스에서 먼저 새 키를 만든 것이 저장소에서 확인되면 `null`을 반환합니다. 새 키를 저장한 뒤에 예외가 발생하면 새 키는 이미 사용 중이며, 끝나지 않은 처리는 다음 교체에서 완료합니다. 정리에 실패하면 로그에만 기록합니다.

`cleanupExpiredKeys()`는 `expiresAt`이 지난 키를 삭제하고 삭제한 수를 반환합니다. 활성 키는 삭제하지 않습니다. 잠금을 사용하면 여러 인스턴스가 동시에 교체하지 않습니다. [simplix-scheduler](../../../simplix-scheduler/README.ko.md)를 참고하세요.

`refresh()`는 저장소에서 키를 다시 읽습니다. 모든 인스턴스에서 주기적으로 호출하고, 주기는 `buffer-seconds`보다 짧게 지정하세요. 교체를 실행하지 않은 인스턴스는 이 메서드를 호출할 때까지 교체된 키로 토큰을 암호화합니다. 이 기간이 버퍼보다 길어지면 마지막 토큰이 아직 유효한데도 교체된 키를 삭제하게 되고, 그 토큰은 거부됩니다.

## 키 보관 기간

활성 키에는 생성된 지 얼마나 지났는지와 관계없이 만료 시각이 없습니다. 키를 교체하면 교체된 키의 `expiresAt`을 교체 시각에 리프레시 토큰 유효 시간과 `buffer-seconds`를 더한 시각으로 지정합니다. 기본값으로는 8일 뒤입니다. 교체 직전에 암호화한 토큰은 리프레시 토큰 유효 시간 동안 유효하고, 버퍼는 모든 인스턴스가 새 키를 사용할 때까지 걸리는 시간을 고려한 여유입니다.

`cleanupExpiredKeys()`는 저장소의 `findExpired()`가 반환한 키를 삭제합니다. `auto-cleanup: true`를 지정하면 교체가 끝날 때 정리도 함께 실행합니다.

## 교체 주기 선택

교체 주기는 키 하나로 보호하는 범위를 줄이고, 보존 기간은 보관하는 키의 수를 결정합니다. 키는 교체된 뒤 리프레시 토큰 수명에 버퍼를 더한 시간 동안 유지되므로, 테이블의 키 수는 이 시간을 교체 주기로 나눈 값에 1을 더한 정도입니다.

| 교체 주기 | 기본 수명(7일, 버퍼 1일)을 사용할 때 |
|---|---|
| 매월 | 활성 키 하나. 교체 후 8일 동안은 이전 키 하나를 함께 보관합니다 |
| 매주 | 활성 키 하나와 이전 키 한두 개 |
| 매일 | 활성 키 하나와 이전 키 약 여덟 개 |

## 정적 키에서 전환

1. 테이블과 저장소를 만들고, 키 롤링을 끈 상태로 먼저 배포합니다.
2. 같은 배포에서 `key-rolling.enabled`를 켜고 `encryption-key`와 `encryption-key-location`을 제거합니다.
3. 클라이언트가 다시 로그인하도록 안내합니다. 정적 키로 암호화한 토큰은 저장소에 없는 키를 사용하므로 전환 후 거부됩니다.

## 여러 인스턴스

모든 인스턴스가 같은 저장소에서 키를 읽습니다. 인스턴스가 보유하지 않은 `kid`의 토큰을 받으면 그 키를 불러와 토큰을 읽을 수 있지만, 새 토큰은 계속 기존 키로 암호화합니다. 새 키를 현재 키로 바꾸는 메서드는 `DatabaseJweKeyProvider.refresh()`뿐이므로, 위의 작업에서는 모든 인스턴스가 이 메서드를 호출합니다.

## 암호화 키도 교체하는 환경

키 쌍은 simplix-encryption의 현재 키로 암호화해 저장합니다. [rotating 프로바이더](../../../simplix-encryption/docs/ko/rotating-keys.md)를 사용하면 이 암호화 키도 교체되므로, 저장된 키 쌍을 새 키로 변환해야 합니다.

> ⚠ `jwe_keys` 테이블에 용도가 `encryption`인 `KeyUsage`를 등록하세요. 키 저장소를 함께 사용하는 모든 애플리케이션과 모든 릴리스에 등록해야 합니다. 등록하지 않으면 다음 전환 시각에서 하루(기본값)가 지난 뒤 유지 관리 작업에서 로그인 키에 필요한 암호화 키를 삭제합니다. 그러면 다음에 시작할 때부터 토큰을 읽거나 발급할 수 없습니다.

그 문서에 있는 암호화한 컬럼의 예제를 바탕으로 작성하고 두 메서드를 다음과 같이 바꾸세요.

- `countByVersion`은 `encrypted_public_key`와 `encrypted_private_key`에 기록된 버전을 모두 집계합니다.
- `convert`는 한 행의 두 컬럼을 새로 암호화해 `UPDATE` 하나로 저장하고, 두 컬럼의 이전 값을 조건으로 비교합니다. `allow-missing`에 지정한 유실된 키로 암호화한 행은 그대로 두고 `Failure`로 보고합니다.

키 저장소에서 현재 암호화 키가 유실되면 유지 관리 작업에서 사유가 `current`인 `KEY_MISSING` 이벤트를 발행합니다. 이때는 인스턴스를 재시작하거나 새로 배포하지 말고, 키도 교체하지 마세요. 유실된 키가 실행 중인 인스턴스의 메모리에만 남아 있을 수 있습니다. 먼저 키를 복원하세요. 복원할 수 없을 때만 용도 `encryption`의 키를 한 번 교체하고, 유지 관리 작업에서 행을 모두 변환할 때까지 인스턴스를 재시작하거나 키를 다시 교체하지 마세요. 절차는 [키 안전하게 운영하기](../../../simplix-encryption/docs/ko/keeping-keys-safe.md#사용할-수-있는-키가-없을-때)에서 설명합니다.

### 암호화 키가 유실된 뒤의 조치

암호화 키가 유실되면 simplix-encryption의 `allow-missing` 설정을 지정해야 애플리케이션이 시작되며, 그 키로 암호화한 로그인 키는 읽을 수 없습니다. 로그에 다음 내용이 기록됩니다.

```text
None of the 1 stored JWE keys can be loaded. When the key they are encrypted with is lost for good, call JweKeyRotationService.rotateKey() once: it makes a new JWE key, and everybody has to sign in again
```

시작한 뒤 `rotateKey()`를 한 번 호출하세요. 이전 로그인 키를 읽지 않고 새 로그인 키를 생성합니다. 모든 사용자는 다시 로그인해야 합니다.

### 암호화 키가 노출된 뒤의 조치

노출된 암호화 키와 백업 등에서 얻은 `jwe_keys`의 사본이 있으면 로그인 키를 복호화할 수 있습니다. 로그인 키를 확보한 사람은 토큰을 읽을 수 있고, 애플리케이션이 유효한 것으로 처리하는 토큰을 임의의 사용자로 만들 수 있습니다. 암호화 키를 교체해도 유지 관리 작업은 같은 로그인 키를 새로 암호화할 뿐이므로 이 문제가 해결되지 않습니다. `rotateKey()`만 호출해도 마찬가지입니다. 애플리케이션은 활성 여부와 관계없이 저장소에 있는 모든 로그인 키로 토큰을 복호화합니다. 인스턴스의 메모리에 있는 로그인 키도 `refresh()`가 저장소에서 삭제된 것을 확인할 때까지 계속 사용합니다.

1. 암호화 키를 교체하고 전환 시각까지 기다립니다. 새 로그인 키를 새 암호화 키로 저장하기 위해서입니다.
2. 저장된 로그인 키를 삭제하고 새 로그인 키를 생성합니다. 반드시 이 순서로, 한 트랜잭션에서 실행합니다. 이 단계를 실행하려면 `JweKeyStore`에 `deleteByVersion`이 구현되어 있고, 저장소가 이 트랜잭션에 참여해야 합니다.
3. 모든 인스턴스에서 `refresh()`를 호출하거나 인스턴스를 재시작합니다. 그 전까지는 인스턴스가 교체된 로그인 키의 토큰을 계속 허용합니다.
4. 모든 인스턴스에 반영된 뒤 사용자의 HTTP 세션을 삭제합니다. `simplix.auth.token.create-session-on-token-issue`(기본값 `true`)를 사용하면 토큰을 발급할 때마다 세션을 시작하며, 로그인 키를 교체해도 세션은 종료되지 않습니다.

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

이 클래스는 2단계를 처리하고, 이 코드를 실행한 인스턴스의 3단계도 처리합니다. 다른 인스턴스는 위의 작업에서 `refresh()`를 호출할 때, 늦어도 5분 안에 반영합니다. 그 전까지는 새 토큰도 교체된 로그인 키로 만들며, 이 토큰은 다른 인스턴스에서 거부합니다. 사용자가 바로 다시 로그인할 수 있게 하려면 `refresh()`를 더 자주 호출하세요. 모든 사용자는 다시 로그인해야 합니다.

- 교체된 로그인 키와 새 로그인 키를 함께 보유한 인스턴스는 위조한 리프레시 토큰을 받아 새 로그인 키의 토큰을 발급합니다. 이 토큰은 교체가 끝난 뒤에도 유효합니다. 먼저 삭제하면 `rotateKey()`는 새 로그인 키만 읽고, 다른 인스턴스는 커밋하기 전의 키나 커밋한 뒤의 키 중 하나만 읽습니다.
- 예외가 발생하면 트랜잭션을 롤백하고 이전 로그인 키를 유지하므로 로그인이 막히지 않습니다. 다시 호출하세요.
- Spring Session을 데이터베이스에 저장한다면 4단계는 세션 테이블의 `DELETE`입니다. 반드시 커밋하세요. 커넥션 풀의 `auto-commit`이 꺼져 있으면 트랜잭션 밖에서 실행한 문장은 저장되지 않습니다.

> ⚠ 교체된 로그인 키를 메모리에서 제거하는 순간에 처리 중이던 갱신 요청은 이전 리프레시 토큰을 이미 읽었으므로 새 로그인 키의 토큰으로 응답합니다. 이 응답을 막으려면 응답을 작성하기 전에 리프레시 토큰 헤더의 `kid`가 `keyProvider.getAvailableVersions()`에 있는지 확인하세요. 예를 들어 `SimpliXAuthTokenController`에 적용하는 `ResponseBodyAdvice`에서 확인하고, 없으면 `TokenValidationException`을 발생시킵니다.

### 암호화 키를 일시적으로 사용할 수 없을 때

이때도 인스턴스는 메모리에 있는 로그인 키로 토큰을 계속 읽고 암호화합니다. 메모리에 없는 키가 필요한 요청에는 503으로 응답합니다. [토큰 발급과 갱신](./issuing-and-refreshing-tokens.md)을 참고하세요.

## 관련 문서

- [simplix-encryption](../../../simplix-encryption/README.ko.md)
- [토큰 발급과 갱신](./issuing-and-refreshing-tokens.md)
- [설정 레퍼런스](./configuration-reference.md)
