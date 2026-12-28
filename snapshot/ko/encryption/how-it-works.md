# simplix-encryption 동작 방식

모듈의 구성 요소, 값을 암호화하고 다시 읽는 과정, 키 프로바이더가 선택되는 방식을 설명합니다.

## 구성 요소

| 구성 요소 | 클래스 | 역할 |
|---|---|---|
| 변환기 | `AesEncryptionConverter`, `AesEncryptionBytesConverter` | 데이터베이스에 기록할 때 속성을 암호화하고 읽을 때 복호화합니다 |
| 서비스 | `EncryptionService` | AES-GCM으로 암호화 · 복호화하고 모든 값에 키 버전을 기록합니다 |
| 키 프로바이더 | `KeyProvider`: `SimpleKeyProvider`, `ConfigurableKeyProvider`, `ManagedKeyProvider`, `VaultKeyProvider`, `RotatingKeyProvider` | 서비스에 현재 키와, 버전으로 지정한 이전 키를 제공합니다 |

`SimpliXEncryptionAutoConfiguration`이 이 구성 요소를 등록하고 `simplix.encryption`을 `SimpliXEncryptionProperties`에 바인딩합니다. `simplix.encryption.enabled: false`를 지정하면 모듈을 등록하지 않습니다. 프로바이더는 `KeyProviderConfiguration`에 프로바이더별 구성으로 선언되어 있고, `rotating`은 `RotatingKeyConfiguration`에 선언되어 있습니다. 프로파일과 속성 조건은 [키 프로바이더 선택](ko/encryption/choosing-a-key-provider.md)에 있습니다.

Hibernate는 엔티티 매니저가 속한 Spring 컨텍스트에서 변환기를 받고, 변환기는 첫 값을 변환할 때 그 컨텍스트에서 `EncryptionService`를 가져옵니다. 따라서 변환기는 자기 애플리케이션 컨텍스트의 키로 암호화하며, 캐시된 테스트 컨텍스트처럼 한 JVM에 컨텍스트가 여러 개 있어도 서비스를 공유하지 않습니다. 직접 생성한 변환기에는 `setEncryptionService`로 서비스를 지정합니다.

## 값 처리 과정

1. 기록할 때 변환기는 `null`과 빈 문자열을 제외한 모든 문자열을 서비스에 전달합니다. 내용은 확인하지 않으므로, 이미 암호화된 문자열도 다시 암호화합니다.
2. 서비스는 프로바이더에 현재 키와 버전을 요청하고, 12바이트 IV를 새로 생성해 암호화합니다.
3. 저장되는 값은 `<version>:<iv>:<ciphertext>` 형식입니다.
4. 읽을 때 서비스는 값에서 버전을 읽고 프로바이더에 해당 키를 요청해 복호화합니다. 형식에 맞지 않는 값은 변경하지 않고 반환합니다.
5. 암호문이나 태그가 변경된 값은 `EncryptionService.DecryptionException`으로 실패하고, 암호화에 실패하면 `EncryptionService.EncryptionException`이 발생합니다. rotating 프로바이더의 두 예외 `KeyUnavailableException`과 `KeyDeclaredMissingException`은 다른 예외로 바꾸지 않고 그대로 전달합니다. 예외 목록은 [코드에서 값 암호화](ko/encryption/encrypting-values-in-code.md)에 있습니다.

## rotating 프로바이더의 키 전환 방식

키 저장소에는 용도마다 폴더가 있고, 폴더에는 버전별 키(`v1`, `v2`)와 버전 기록(version record)이 있습니다.

```json
{"previous":"v1","current":"v2","switch_at":"2026-12-25T21:46:35.825367090Z"}
```

1. 키를 교체하면 다음 번호의 키를 생성해 용도의 규칙(`DataRule`)과 함께 저장하고, 다시 읽어 확인합니다. 그다음 새 키를 `current`로, `switch-delay`가 지난 시각을 전환 시각으로 지정한 버전 기록을 저장합니다.
2. 모든 인스턴스는 버전 기록을 주기적으로 조회합니다. 버전 기록이 바뀌었으면 키를 읽어 새 키를 메모리에 보관합니다. 이때부터 새 키로 복호화할 수 있습니다.
3. `switch_at` 전에는 모든 인스턴스가 `previous`의 키로 기록하고, 그 시각부터는 `current`의 키로 기록합니다.
4. 마지막으로 성공한 조회에서 `reference-time`이 지난 인스턴스는 키를 제공하지 않습니다. 전환 시각에 새 버전 기록을 읽지 못한 인스턴스는 데이터를 기록하지 않게 됩니다. `switch-delay`는 이 시간과 인스턴스 사이의 시계 차이를 합한 값 이상이어야 합니다.
5. 유지 관리 작업에서 데이터를 현재 키로 변환합니다. 키를 사용하는 행이 없어지면 키를 삭제합니다.

키 저장소에는 조건을 붙여 기록합니다. 키는 같은 이름이 없을 때만 저장하고, 버전 기록은 읽은 뒤에 바뀌지 않았을 때만 교체합니다. 여러 인스턴스가 동시에 시작하거나 키를 교체하면 한 인스턴스만 성공하므로, 인스턴스 사이의 잠금이 필요하지 않습니다.

키는 웹 서버가 요청을 받기 전에 확인합니다. 새 환경에서는 시작할 때 용도마다 키 `v1`을 생성합니다. 행에 기록된 버전의 키가 저장소에 없으면 애플리케이션이 시작되지 않습니다. 용도에 버전 기록이 없을 때도 그 용도의 키를 사용하는 행이 있거나, 저장소에 `v1` 하나 외의 키가 있으면 시작되지 않습니다. 키 저장소를 읽을 수 없을 때도 시작되지 않습니다. 생성되는 동안 암호화를 실행하는 빈은 그 시점에 키를 받습니다.

키 값은 로그, 예외, 이벤트에 기록하지 않습니다. S3에서 받은 키가 전송 중에 변경되었으면 AWS SDK의 메시지에 체크섬(CRC32)이 포함될 수 있지만, 체크섬으로 키를 계산할 수는 없습니다.

| 빈 | 역할 |
|---|---|
| `KeyStore` | 키와 버전 기록을 읽고 저장합니다. 구현은 `FileKeyStore`와 `S3KeyStore`입니다 |
| `KeyRing` | 인스턴스가 사용하는 키를 메모리에 보관하고 저장소를 조회합니다 |
| `KeyBootstrap` | 첫 키를 생성하고 시작할 때 저장소를 확인합니다 |
| `RotatingKeyProvider` | 용도 `encryption`의 키를 `EncryptionService`에 제공합니다 |
| `KeyedHasher` | 용도별 키로 해시를 계산합니다 |
| `KeyRotation` | 키를 교체합니다 |
| `KeyMaintenance` | 데이터를 변환하고 사용하지 않는 키를 삭제합니다 |
| `KeyRestore` | 삭제한 키나 버전 기록을 복원합니다 |

운영 명령처럼 빈 없이 실행하는 코드에서는 설정으로 같은 객체를 생성합니다. `KeyStores.settings(environment)`로 설정을 읽고 `KeyStores.create(settings)`로 저장소를 엽니다. 저장소의 `verify()`는 시작할 때와 같은 확인을 실행합니다. `KeyRotation.create(settings, store)`, `KeyRestore.create(settings, store)`, `KeyMaintenance.create(settings, store, usages, events)`에 설정과 저장소를 전달하세요. `S3KeyStore`는 사용한 뒤 `close()`로 닫습니다.

## 키 프로바이더 직접 작성

클라우드 키 서비스처럼 모듈에서 지원하지 않는 위치에서 키를 가져오려면 `KeyProvider`를 구현한 빈을 선언하세요. 이 빈은 rotating 프로바이더를 제외한 모든 내장 프로바이더를 대체합니다. `AbstractKeyProvider`는 메모리 키 캐시, 버전 이름 생성, 교체 주기 검사를 제공하는 기반 클래스입니다.

| `KeyProvider`의 메서드 | 반환 |
|---|---|
| `getCurrentKey()` | 새 값을 암호화하는 키 |
| `getCurrentVersion()` | 해당 키의 버전. 모든 값의 앞에 기록됩니다 |
| `current()` | 두 값을 묶은 `VersionedKey`. `EncryptionService`는 이 값으로 암호화합니다. 두 호출 사이에 키가 바뀔 수 있으면 재정의하세요. 기본 구현은 `getCurrentVersion()`과 `getKey(version)`을 호출합니다 |
| `getKey(version)` | 복호화에 사용할 해당 버전의 키 |
| `rotateKey()` | 교체 후 새 키의 버전 |
| `isConfigured()` | 프로바이더가 키를 제공할 수 있는지 여부 |
| `getName()` | 로그에 기록하는 이름 |

## 그 밖의 공개 메서드

가이드에서는 작업에 필요한 메서드를 설명합니다. 가이드에 나온 타입은 아래 공개 메서드도 제공합니다.

| 타입 | 메서드 | 동작 |
|---|---|---|
| `ConfigurableKeyProvider` | `isDeprecated(version)` | 지정한 키 버전이 사용 중단으로 표시되어 있는지 반환합니다 |
| `ConfigurableKeyProvider` | `getAvailableVersions()` | 프로바이더가 보유한 모든 키 버전을 반환합니다 |
| `KeyRing` | `current(purpose)`, `key(purpose, version)`, `retained(purpose)` | 기록에 사용할 키, 지정한 버전의 키, 보유한 모든 키를 반환합니다. 암호화 연산을 직접 구현할 때 사용합니다 |
| `KeyRing` | `record(purpose)`, `available(purpose)` | 마지막으로 읽은 버전 기록과, 현재 키를 제공할 수 있는지 여부를 반환합니다 |

## 키 저장소의 예외

| 예외 | 오류 코드 | 발생 조건 |
|---|---|---|
| `KeyUnavailableException` | `EXT_SERVICE_UNAVAILABLE`(503) | 인스턴스가 지금은 키를 제공할 수 없습니다 |
| `KeyStoreException` | `EXT_SERVICE_ERROR`(502) | 키 저장소에 보낸 요청이 실패했거나, 버킷 또는 디렉터리가 키를 보관하기에 적합하지 않습니다 |
| `KeyRotationException` | `GEN_CONFLICT`(409). 다시 읽은 새 키가 기록한 키와 다르면 `EXT_SERVICE_ERROR` | 키를 교체할 수 없습니다. 사유는 [키 교체](ko/encryption/rotating-keys.md)에 있습니다 |
| `KeyRestoreException` | `GEN_CONFLICT`(409) | 키를 복원할 수 없습니다. 사유는 [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md)에 있습니다 |
| `KeyDeclaredMissingException` | 없음 | 애플리케이션을 시작할 때 제외한 키로 만든 값입니다 |

## 관련 문서

- [키 프로바이더 선택](ko/encryption/choosing-a-key-provider.md)
- [컬럼 암호화](ko/encryption/encrypting-columns.md)
- [문제 해결](ko/encryption/troubleshooting.md)
