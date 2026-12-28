# 설정 레퍼런스

`simplix.encryption` 아래에 있는 모듈의 모든 속성을 정리합니다.

| 속성 | 기본값 | 의미 |
|---|---|---|
| `enabled` | `true` | 모듈 사용 |
| `provider` | `simple` | `simple`, `configurable`, `managed`, `vault`, `rotating` 중 하나 |
| `static-key` | 개발용 문자열 | simple 프로바이더가 키를 파생하는 문자열 |
| `simple.allow-rotation` | `false` | simple 프로바이더가 교체 호출을 받도록 허용합니다. 어느 경우에도 키는 하나만 유지합니다 |
| `configurable.current-version` | 없음 | 새 값을 암호화하는 버전 |
| `configurable.keys.<version>.key` | 없음 | Base64로 인코딩한 32바이트 키 |
| `configurable.keys.<version>.deprecated` | `false` | 복호화 전용 버전으로 지정 |
| `key-store-path` | 없음 | managed 프로바이더의 키 파일 디렉터리 |
| `master-key`, `salt` | 없음 | managed 프로바이더가 첫 키를 파생하는 값 |
| `rotation.enabled` | `true` | managed 프로바이더의 경과 일수 기반 교체 |
| `rotation.days` | `90` | 키를 교체하는 경과 일수 |
| `auto-rotation` | `true` | 주기적으로 경과 일수 확인 |
| `vault.enabled` | `true` | vault 프로바이더의 Vault 호출 허용 |
| `vault.path` | `secret/encryption` | 효과가 없습니다. 이 값을 읽는 코드가 없습니다. 키는 항상 `secret/encryption/keys` 아래에 있습니다 |
| `vault.namespace` | 없음 | 효과가 없습니다. 이 값을 읽는 코드가 없으므로 `spring.cloud.vault.namespace`를 사용하세요 |

## rotating 프로바이더

이 속성은 `provider: rotating`일 때만 사용합니다. 값이 잘못되면 애플리케이션이 시작되지 않으며, 메시지에 속성 이름이 표시됩니다.

| 속성 | 기본값 | 의미 |
|---|---|---|
| `rotating.purposes.<purpose>` | `encryption: convert` | 용도의 규칙. `convert`는 데이터를 새 키로 변환하고, `keep`은 기존 데이터에 이전 키를 계속 사용합니다. 선언한 용도는 기본값에 추가됩니다 |
| `rotating.store` | 없음, 필수 | 키를 보관할 위치. `file` 또는 `s3`. 버킷이나 디렉터리는 데이터베이스마다 하나씩 사용하고, 여러 환경에서 함께 사용하지 마세요 |
| `rotating.file.directory` | 없음, `store: file`이면 필수 | 키를 보관할 디렉터리. 없으면 생성합니다 |
| `rotating.s3.bucket` | 없음, `store: s3`이면 필수 | 키를 보관할 버킷 |
| `rotating.s3.region` | `us-east-1` | 버킷의 리전 |
| `rotating.s3.endpoint` | 없음 | S3 호환 서버의 엔드포인트. AWS에서는 비워 둡니다 |
| `rotating.s3.path-style-access` | `true` | 버킷 이름을 호스트 이름 대신 경로에 넣습니다. RustFS와 MinIO에 필요합니다 |
| `rotating.s3.credentials` | `static` | `static`은 아래의 두 키로, `chain`은 AWS SDK 기본 자격 증명 체인으로 요청에 서명합니다 |
| `rotating.s3.access-key`, `rotating.s3.secret-key` | 없음 | `static`이면 필수입니다. `chain`이면 둘 다 지정할 수 없습니다 |
| `rotating.allow-missing` | 없음 | 유실된 키 없이 시작할 때 지정하는 키. `<purpose>:v<number>` 형식이며 여러 개는 쉼표로 구분합니다 |
| `rotating.poll-interval` | `30s` | 키 저장소를 조회하는 주기 |
| `rotating.retry-interval` | `10s` | 사용할 수 있는 키가 없는 동안 다시 조회하는 주기 |
| `rotating.poll-timeout` | `3s` | 버킷에 보내는 요청의 최대 시간. 재시도하는 시간을 포함합니다. 응답이 없는 읽기 요청은 이 시간의 3분의 1이 지나면 다시 보내므로, 버킷에서 가장 오래 걸리는 읽기 시간의 3배 이상으로 지정하세요. 나머지가 기본값일 때 `5s`보다 길게 지정하려면 `reference-time`과 `switch-delay`도 늘려야 합니다. [시간 속성 사이의 규칙](#시간-속성-사이의-규칙)에서 설명합니다 |
| `rotating.reference-time` | `35s` | 마지막으로 성공한 조회 이후 인스턴스가 보유한 키를 사용하는 시간 |
| `rotating.clock-margin` | `25s` | 두 인스턴스 사이에 허용하는 시계 차이. 버전 기록을 저장하는 요청이 지연되면 최대 `poll-timeout`만큼 줄어듭니다 |
| `rotating.switch-delay` | `60s` | 새 키를 게시한 뒤 처음 사용할 때까지의 시간 |
| `rotating.rotation-age` | `90d` | `KeyRotation.due`가 새 키를 요구하는 경과 시간 |
| `rotating.deletion-delay` | `24h` | 전환한 뒤 이전 키를 삭제하지 않고 기다리는 시간 |
| `rotating.unavailable-notice-after` | `60s` | 용도에 사용할 수 있는 키가 없는 상태에서 `STORE_UNAVAILABLE` 이벤트가 발생할 때까지의 시간 |
| `rotating.recovery` | `30d` | `store: file`에서 삭제한 키와 교체된 버전 기록을 보관하는 기간. S3에서는 버킷의 수명 주기 규칙으로 정합니다 |
| `rotating.batch-size` | `500` | 변환 배치 하나에서 처리하는 최대 행 수. 1 이상이어야 합니다 |

### 시간 속성 사이의 규칙

| 규칙 | 이유 |
|---|---|
| `reference-time`은 `poll-interval`과 `poll-timeout`의 합 이상 | 이보다 짧으면 조회에 계속 성공해도 인스턴스가 키를 제공하지 않는 시간이 생깁니다 |
| `switch-delay`는 `reference-time`과 `clock-margin`의 합 이상 | 이보다 짧으면 다른 인스턴스가 새 키로 전환한 뒤에도 이전 키로 기록하는 인스턴스가 있을 수 있습니다 |
| `rotation-age`, `deletion-delay`, `recovery`는 `switch-delay` 이상 | 이보다 짧으면 기록에 사용 중인 키를 교체하거나, 삭제하거나, 완전히 제거할 수 있습니다 |

`poll-interval`과 `retry-interval`은 100밀리초 이상이어야 합니다. `poll-timeout`, `reference-time`, `switch-delay`는 0보다 커야 하고, `clock-margin`과 `unavailable-notice-after`에는 음수를 지정할 수 없습니다.

시간은 `30s`, `24h`, `90d`처럼 단위와 함께 지정하세요. 단위가 없는 숫자는 밀리초로 해석합니다. 이 때문에 최솟값보다 작아진 시간은 거부합니다. 다음은 `deletion-delay: 24`로 지정했을 때의 메시지입니다.

```text
simplix.encryption.rotating.deletion-delay is 24ms and cannot be below the switch-delay of 60s. A number without a unit is read as milliseconds
```

`poll-timeout`, `clock-margin`, `unavailable-notice-after`에는 이런 최솟값이 없습니다. `clock-margin: 25`는 거부되지 않으며, 시계 차이를 25밀리초까지만 허용합니다.

## 관련 문서

- [키 프로바이더 선택](ko/encryption/choosing-a-key-provider.md)
- [키 교체](ko/encryption/rotating-keys.md)
