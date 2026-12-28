# simplix-encryption 문제 해결

암호화를 사용할 때 발생하는 증상과 원인, 조치를 정리합니다.

| 증상 | 원인 | 조치 |
|---|---|---|
| 행을 읽을 때 `DecryptionException: Failed to decrypt data`로 실패함 | 저장된 값이 변경되었거나, 프로바이더에 해당 버전의 키가 없습니다 | 해당 버전의 키를 복원하세요. configurable 프로바이더에서는 행이 남아 있는 버전을 모두 유지합니다 |
| 설정을 변경한 뒤 저장된 값을 모두 읽을 수 없음 | simple 프로바이더의 `static-key`를 변경했습니다. 이 프로바이더는 키를 하나만 유지합니다 | 이전 값을 복원하고, 키를 변경하기 전에 버전을 지원하는 프로바이더로 전환하세요 |
| `prod` 같은 프로파일에서 애플리케이션이 시작되지 않음 | 프로파일과 속성에 맞는 키 프로바이더가 없습니다 | `simplix.encryption.provider`를 명시하고, `vault`를 사용한다면 Spring Vault를 추가하세요 |
| configurable 프로바이더에서 애플리케이션 시작이 거부됨 | `current-version`이 없거나, 키 목록에 없거나, deprecated 상태이거나, 키가 32바이트가 아닙니다 | 설정을 바로잡으세요. 키는 `openssl rand -base64 32`로 생성합니다 |
| 값이 컬럼 길이를 초과해 저장에 실패함 | 암호화한 값은 원문보다 깁니다 | [컬럼 암호화](ko/encryption/encrypting-columns.md)의 표를 기준으로 컬럼 크기를 정하세요 |
| 암호화한 컬럼으로 조회하면 결과가 없음 | 같은 원문도 암호화할 때마다 값이 달라집니다 | 해시 컬럼으로 검색하세요 |
| 테이블의 일부 행이 평문으로 표시됨 | 변환기를 추가하기 전에 기록된 뒤 값이 바뀌지 않은 행입니다. 값을 바꾸지 않고 저장하면 암호화하지 않습니다 | [컬럼 암호화](ko/encryption/encrypting-columns.md)의 방법으로 `EncryptionService.encrypt`와 이전 값을 비교하는 `UPDATE`를 사용해 암호화하세요 |
| 로그에 `SimpleKeyProvider initialized - DO NOT USE IN PRODUCTION`이 기록됨 | simple 프로바이더가 활성화되어 있습니다 | 개발 환경이 아니면 `configurable`, `managed`, `vault`, `rotating` 중에서 선택하세요 |
| `simplix.encryption.vault.namespace`가 적용되지 않음 | 이 속성을 읽는 코드가 없습니다 | 네임스페이스는 `spring.cloud.vault.namespace`로 지정하세요 |
| 애플리케이션이 시작되지 않음: `Vault initialization failed` | `secret/` 마운트가 버전 2의 키-값 엔진이거나 `secret/encryption/keys/current`가 없습니다 | `secret/`에 버전 1 마운트를 사용하고, 처음 시작하기 전에 첫 키와 `current` 항목을 기록하세요 |

## rotating 프로바이더로 시작되지 않을 때

| 메시지 | 원인 | 조치 |
|---|---|---|
| `simplix.encryption.rotating.store is not set. It is file or s3` 또는 `Not set, and required with ...` | 필수 속성이 없습니다 | 메시지에 표시된 속성을 지정하세요 |
| `... is 24ms and cannot be below the switch-delay of 60s. A number without a unit is read as milliseconds`, `... is 30ms and cannot be below 100ms. A number without a unit is read as milliseconds` 또는 `The times of simplix.encryption.rotating.* do not fit together` | 단위가 없는 시간이거나, 시간 사이의 규칙에 맞지 않습니다 | 단위를 지정하고 [설정 레퍼런스](ko/encryption/configuration-reference.md)의 규칙에 맞추세요 |
| `simplix.encryption.rotating.purposes has the purpose 'email.hash'` | 용도 `email-hash`를 환경 변수로 지정했습니다. 환경 변수에는 붙임표를 표현할 방법이 없습니다 | 설정 파일에 선언하세요 |
| `The key store bucket '...' does not have versioning enabled`, `... has no default encryption` 또는 `... does not exist` | 버킷이 준비되지 않았습니다 | [키 프로바이더 선택](ko/encryption/choosing-a-key-provider.md)의 방법으로 버킷을 준비하세요 |
| `Cannot ... in the key store bucket '...'` | 버킷에 연결할 수 없거나, 역할에 권한이 없습니다. 확인이 한 번만 실패해도 시작되지 않습니다 | 엔드포인트, 자격 증명, 권한을 확인하세요. 일시적인 장애였으면 복구된 뒤에 애플리케이션을 다시 시작하세요 |
| `Cannot use the key store directory ...` 또는 `Cannot write to the key store directory ...` | 애플리케이션 사용자에게 디렉터리의 쓰기 권한이 없습니다 | 디렉터리의 소유자나 `rotating.file.directory`를 바로잡으세요 |
| `Rows name key versions that the key store does not hold` | 키가 삭제되었거나 유실되었습니다. 또는 이전과 다른 키 저장소를 사용합니다 | 버킷이나 디렉터리가 맞는지 확인하세요. 맞으면 다음 순서로 조치합니다. 복원할 수 있는 기간 안에 삭제한 키는 복원하고, 복원할 수 없으면 그 키가 있는 버킷이나 디렉터리를 복구하고, 둘 다 불가능하면 키 없이 시작하세요. 각 방법은 [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md)에서 설명합니다 |
| `provider`를 `rotating`으로 변경한 뒤 같은 메시지가 표시됨 | 프로바이더를 변경해도 기존 키를 가져오지 않습니다. 저장된 값에 이전 프로바이더의 버전이 기록되어 있습니다 | 이전 프로바이더로 되돌리세요. 저장된 값을 옮기는 절차를 마련한 뒤에 다시 변경해야 합니다 |
| 같은 메시지에 `version invalid`가 표시됨 | `KeyUsage`가 버전이 없는 행까지 집계했습니다. 마이그레이션 중인 테이블의 평문 행 등이 해당합니다 | 평문 행은 변환할 때까지 집계에서 제외하고, 그 밖의 행은 바로잡으세요 |
| `Purpose '...' has no version record, the key store holds no key of it, and rows name keys of it` | 키 저장소 전체가 유실되었거나, 다른 저장소가 설정되어 있거나, `provider`를 `rotating`으로 변경했습니다 | 먼저 설정을 확인하세요. 설정이 맞으면 다음 순서로 조치합니다. 복원할 수 있는 기간 안에 삭제한 키와 버전 기록은 복원하고, 복원할 수 없으면 버킷이나 디렉터리를 복구하고, 둘 다 불가능하면 키 없이 시작하세요. 메시지에는 이 용도의 설정만 표시되므로 모든 용도의 값을 설정 하나에 모으세요 |
| `Purpose '...' has no version record, the key store holds the keys ... Restore the version record` | 버전 기록만 유실되었습니다 | 운영 명령에서 `KeyRestore.restoreRecord`를 호출하거나, 버전 기록이 있는 버킷이나 디렉터리를 복구하세요. 버전 기록 없이 시작하는 설정은 없습니다 |
| `No request can be accepted without a key to write with` | 사용하는 행은 없지만 현재 키가 저장소에 없거나, 저장소를 읽을 수 없습니다 | 키를 복원하거나, 메시지에서 용도 뒤에 표시된 조치를 따르세요 |
| `The new key v1 of purpose '...' does not read back as it was written` | 저장소에서 다시 읽은 값이 기록한 값과 다릅니다 | 저장소를 점검하세요. 이 키로 암호화한 데이터는 없습니다 |
| `The key usage '...' is of purpose '...', which has no data rule` | `KeyUsage`에 선언하지 않은 용도가 지정되어 있습니다 | `rotating.purposes` 아래에 용도를 선언하세요 |
| 처음 시작할 때만 `KeyUsage` 빈이 포함된 순환 참조 오류가 발생함 | 키 사용처가 의존하는 빈이 생성되는 동안 암호화를 실행합니다 | 키 사용처에서는 그 빈을 사용하지 말고 `JdbcTemplate`으로 데이터를 읽으세요 |

## rotating 프로바이더 운영 중 증상

| 증상 | 원인 | 조치 |
|---|---|---|
| `Key for purpose '...' is unavailable: ...` | 인스턴스가 키 저장소를 읽지 못했거나, 기록에 사용할 키가 인스턴스의 메모리와 저장소에 모두 없습니다 | 저장소나 키를 복구하세요. 다음 조회에 성공하면 재시작하지 않아도 키를 다시 제공합니다 |
| 모든 요청이 성공하는데 사유가 `current`인 `KEY_MISSING` 이벤트가 발생하고 로그에 `The key store has lost the current key ...`가 기록됨 | 기록에 사용할 키가 저장소에서 유실되었습니다. 실행 중인 인스턴스는 메모리에 있는 키를 계속 사용합니다 | 인스턴스를 재시작하거나 새로 배포하지 말고, 키도 교체하지 마세요. 먼저 키를 복원하세요. 복원할 수 없을 때만 용도의 키를 한 번 교체하고, 데이터를 모두 변환할 때까지 인스턴스를 재시작하거나 키를 다시 교체하지 마세요. 절차는 [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md#사용할-수-있는-키가-없을-때)에서 설명합니다 |
| 다른 인스턴스에서 교체하지 않았는데 `rotate`가 `CHANGED_BY_ANOTHER`로 실패함 | 이전 시도가 새 버전의 키를 저장한 뒤 게시하기 전에 중단되었습니다 | `KeyRotation.next`를 다시 호출해 새로 받은 내용으로 교체하세요 |
| 평문이 저장된 행을 유지 관리 작업에서 `unreadable`로 보고함 | 평문의 형식이 암호화한 값과 같습니다. 콜론으로 구분한 세 부분으로 되어 있고 `v`나 `static`으로 시작합니다 | [키 교체](ko/encryption/rotating-keys.md)의 설명에 따라 행을 직접 수정하세요 |
| 같은 장애에서 503이 아닌 500으로 응답함 | Hibernate가 예외를 감쌌고, 원인에서 이 예외를 찾는 핸들러가 없습니다 | [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md)의 핸들러를 추가하세요 |
| 암호화한 컬럼을 읽은 값이 `v2:...` 형식임 | 변환기가 암호화하기 전에 코드에서 이미 값을 암호화했습니다 | 변환기에는 평문을 전달하거나, 컬럼에서 변환기를 제거하세요 |
| `rotation-age`가 지났는데 키가 교체되지 않음 | `KeyRotation.due`와 `rotate`를 호출하는 작업이 없습니다 | [키 교체](ko/encryption/rotating-keys.md)의 방법으로 작업을 예약하세요 |
| 이전 키가 삭제되지 않음 | 키를 사용하는 행이나 `invalid` 행이 있거나, 용도에 `KeyUsage`가 없거나, 저장된 규칙이 설정과 다릅니다 | 보고서의 `remaining`과 `JOB_FAILED` 이벤트를 확인하세요 |

## 관련 문서

- [simplix-encryption 동작 방식](ko/encryption/how-it-works.md)
- [키 프로바이더 선택](ko/encryption/choosing-a-key-provider.md)
