# 키 프로바이더 선택

암호화 키의 출처를 설명합니다. 키 프로바이더는 현재 키와 버전별 이전 키를 암호화 서비스에 제공합니다. 사용할 프로바이더는 `simplix.encryption.provider`와 활성 Spring 프로필로 정해집니다.

| 프로바이더 | 키 보관 위치 | 교체 | 적합한 환경 |
|---|---|---|---|
| `simple` | 설정에 지정한 문자열 하나 | 없음 | 개발과 테스트 |
| `configurable` | 설정의 버전별 항목 | 설정 변경으로 교체 | Kubernetes Secret처럼 설정으로 비밀 값을 관리하는 배포 환경 |
| `managed` | 디스크의 파일 | 경과 일수에 따른 자동 교체 | 시크릿 관리 도구가 없는 서버 |
| `vault` | HashiCorp Vault | Vault에서 처리 | Vault를 사용하는 운영 환경 |
| `rotating` | S3 버킷이나 디렉터리. 버전마다 키 하나 | 실행 중인 애플리케이션의 예약 작업으로 교체 | 인스턴스가 여러 개이거나, 키를 데이터베이스와 설정 밖에 보관하거나, 용도가 다른 키를 함께 사용하는 환경 |

## 활성 프로바이더

| 프로바이더 | 등록 조건 |
|---|---|
| `configurable` | `provider: configurable`. 프로필과 관계없습니다 |
| `rotating` | `provider: rotating`. 프로필과 관계없습니다 |
| `vault` | `prod`, `staging`, `vault` 프로필 중 하나가 활성이고, Spring Vault가 클래스패스에 있으며, `provider`가 `vault`이거나 지정되지 않음 |
| `managed` | `file-based`, `managed`, `staging` 프로필 중 하나가 활성이고 `provider: managed` |
| `simple` | `dev`, `test`, `local` 프로필 중 하나가 활성이거나 활성 프로필이 없고, 위 조건에 해당하지 않음 |

> ⚠ `prod` 같은 프로필에서 Spring Vault도 없고 `provider`를 `configurable`이나 `rotating`으로 지정하지도 않으면 키 프로바이더가 등록되지 않습니다. 개발 환경이 아닌 모든 환경에서는 프로바이더를 명시적으로 지정하세요.

`KeyProvider` 빈을 직접 등록하면 `rotating`을 제외한 모든 프로바이더를 대체합니다. `provider: rotating`에서는 다른 `KeyProvider` 빈이 있어도 모듈의 프로바이더로 암호화합니다.

## Simple

```yaml
simplix:
  encryption:
    static-key: ${ENCRYPTION_STATIC_KEY}
```

키는 `static-key`에서 파생합니다. 지정하지 않으면 내장된 개발용 문자열을 사용하며, 시작할 때 `SimpleKeyProvider initialized - DO NOT USE IN PRODUCTION`을 기록합니다. 버전을 관리하지 않으므로 문자열을 바꾸면 저장된 데이터를 읽을 수 없습니다.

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

새 값은 `current-version`의 키로 암호화합니다. 목록에 있는 모든 버전으로 복호화할 수 있으며, `deprecated`로 표시한 버전은 복호화에만 사용합니다. `current-version`이 없거나, 키 목록에 없거나, deprecated로 표시되어 있거나, 키가 32바이트가 아니면 애플리케이션이 시작되지 않습니다.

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

키는 `key-store-path` 아래의 파일로 보관하며 `metadata.json`에 목록을 기록합니다. 디렉터리와 파일은 애플리케이션 사용자만 읽을 수 있습니다. 첫 키는 `master-key`와 `salt`에서 PBKDF2로 파생합니다. 키가 `rotation.days`보다 오래되면 새 키를 생성합니다. ShedLock `LockProvider` 빈이 있으면 교체에 잠금을 사용하므로, 디렉터리를 공유하는 여러 인스턴스에서 한 번만 교체합니다.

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

`spring-cloud-starter-vault-config`를 추가하세요. 키는 `secret/encryption/keys/<version>`에서 읽으며 각 키에는 Base64로 인코딩한 `key` 필드가 있습니다. 현재 버전은 `secret/encryption/keys/current`의 `version` 필드로 지정합니다. 경로는 고정되어 있습니다.

```bash
vault secrets enable -version=1 -path=secret kv
vault kv put secret/encryption/keys/v1 key="$(head -c 32 /dev/urandom | base64)"
vault kv put secret/encryption/keys/current version=v1
```

- `secret/` 마운트는 버전 1의 키-값 엔진이어야 합니다. 개발 모드의 Vault가 기본으로 생성하는 버전 2 마운트에서는 프로바이더가 경로를 읽지 못해 애플리케이션이 `Vault initialization failed` 오류로 시작되지 않습니다.
- 애플리케이션을 처음 시작하기 전에 첫 키와 `current` 항목을 기록하세요. 이 값이 없으면 프로바이더가 시작되지 않습니다.
- 키를 교체하려면 새 키를 새 버전으로 기록하고 `current`가 그 버전을 가리키도록 변경합니다. 이전 버전은 유지하세요. 이전 버전으로 암호화한 행은 해당 버전의 키로 복호화합니다.

## Rotating

키는 모듈에서 생성하고 키 저장소(key store)에 보관합니다. 키 저장소는 S3 버킷이나 디렉터리입니다. 첫 키는 애플리케이션을 처음 시작할 때 생성합니다. 모든 인스턴스가 짧은 주기로 키 저장소를 조회하고 같은 시각부터 새 키로 기록하므로, 재시작하지 않고 키를 교체할 수 있습니다.

애플리케이션에는 `KeyUsage` 빈과 예약 작업을 추가합니다. `KeyUsage` 빈으로는 키로 만든 데이터를 모듈에 등록하고, 예약 작업에서는 키를 교체하고 데이터를 새 키로 변환합니다. 작성 방법은 [키 교체](ko/encryption/rotating-keys.md)에서 설명합니다. 예약 작업이 없으면 첫 키를 계속 사용합니다.

> ⚠ 다른 프로바이더에서 `rotating`으로 변경해도 기존 키를 가져오지 않습니다. rotating 프로바이더는 새로 생성한 키로 시작하고, 저장된 값에는 이전 버전이 그대로 남습니다. 이런 값이 저장된 행이 있으면 애플리케이션이 시작되지 않습니다. 첫 값을 저장하기 전에 선택하거나, 저장된 값을 옮기는 절차를 직접 마련하세요.

### 용도와 규칙

용도(purpose)는 한 가지 목적에 사용하는 키의 묶음입니다. `EncryptionService`와 변환기는 용도 `encryption`을 사용하며, 이 용도는 설정하지 않아도 있습니다. [이메일 주소의 해시](ko/encryption/encrypting-columns.md)처럼 목적이 다른 키에는 용도를 따로 선언하세요. 키는 용도별로 교체합니다.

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

| 규칙 | 대상 데이터 | 키를 교체한 뒤 |
|---|---|---|
| `convert` | 다시 만들 수 있는 데이터. 암호화한 값이나, 원본도 암호화해 저장한 값의 해시 등 | 데이터를 새 키로 변환하고 이전 키를 삭제합니다 |
| `keep` | 원본을 저장하지 않아 다시 만들 수 없는 데이터. 방문증 번호의 해시 등 | 새 데이터에는 새 키를 사용하고, 이전 키는 그 버전을 사용하는 행이 있는 동안 유지합니다 |

- 선언한 용도는 기본값 `encryption: convert`에 추가됩니다. 이름에는 영문 소문자와 숫자를 사용하고, 그 사이에 붙임표를 하나씩 넣을 수 있습니다.
- 붙임표가 있는 용도는 설정 파일에 선언하세요. 환경 변수에는 붙임표를 표현할 방법이 없습니다. `SIMPLIX_ENCRYPTION_ROTATING_PURPOSES_EMAIL_HASH`는 `email.hash`로 해석되어 애플리케이션이 시작되지 않습니다.
- 규칙은 첫 키를 생성하기 전에 정하세요. 규칙은 키와 함께 저장되며, 저장된 규칙이 설정과 다른 키는 삭제하지 않습니다.
- 설정은 애플리케이션을 시작할 때 Spring `Environment`에서 읽습니다. 코드에서 `SimpliXEncryptionProperties` 빈의 값을 바꾸어도 적용되지 않습니다.

### 디렉터리에 키 보관

`store: file`은 개발과 테스트에 사용합니다. 디렉터리가 없으면 애플리케이션 사용자만 읽을 수 있게 생성하며(디렉터리 `rwx------`, 파일 `rw-------`), 파일 시스템이 하드 링크를 지원해야 합니다. 용도마다 폴더가 하나씩 있습니다. 폴더에는 `keys/encryption/v1`처럼 키마다 파일이 하나씩 있고, 현재 키의 버전을 저장한 `version` 파일이 있습니다. 삭제한 키는 `recovery` 기간(기본값 30일) 동안 `.deleted` 아래에 보관합니다.

### S3 버킷에 키 보관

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

AWS S3에서는 `endpoint`를 빼고 `region`을 지정하세요. `credentials: chain`으로 설정하면 컨테이너의 역할과 같은 AWS SDK 기본 자격 증명 체인으로 요청에 서명하며, 이때 `access-key`와 `secret-key`는 지정할 수 없습니다. 모듈의 종단 간 테스트는 RustFS로 실행합니다.

클래스패스에 AWS SDK for Java 2.29.21 이상이 있어야 합니다. 스타터에는 simplix-file의 의존성으로 포함되어 있습니다. simplix-encryption만 사용하는 애플리케이션에는 `software.amazon.awssdk:s3`를 추가하세요.

서버는 조건부 쓰기를 지원해야 합니다. 조건부 쓰기는 `If-None-Match`나 `If-Match` 헤더를 지정한 `PutObject` 요청입니다. 여러 인스턴스가 동시에 키를 생성할 때 한 인스턴스만 저장하는 데 사용합니다. 두 헤더를 무시하는 서버에서는 한 인스턴스가 다른 인스턴스의 키를 덮어쓸 수 있습니다.

키만 보관하는 버킷을 데이터베이스마다 하나씩 사용하고, 여러 환경에서 함께 사용하지 마세요. 유지 관리 작업은 자신의 데이터베이스에 있는 행만 집계하므로, 버킷을 함께 사용하면 다른 데이터베이스에서 사용하는 키를 삭제합니다. 버킷은 애플리케이션을 처음 시작하기 전에 준비하세요.

```bash
aws s3api create-bucket --bucket library-keys
aws s3api put-bucket-versioning --bucket library-keys --versioning-configuration Status=Enabled
aws s3api put-bucket-encryption --bucket library-keys --server-side-encryption-configuration \
  '{"Rules":[{"ApplyServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"}}]}'
aws s3api put-bucket-lifecycle-configuration --bucket library-keys --lifecycle-configuration \
  '{"Rules":[{"ID":"recovery","Status":"Enabled","Filter":{"Prefix":"keys/"},"NoncurrentVersionExpiration":{"NoncurrentDays":30}}]}'
```

`us-east-1`이 아닌 리전에서는 `create-bucket`에 `--create-bucket-configuration LocationConstraint=<region>`도 지정하세요. S3 호환 서버에서는 모든 명령에 `--endpoint-url <endpoint>`를 추가하세요.

| 버킷 설정 | 이유 | 시작할 때 확인 여부 |
|---|---|---|
| 버전 관리 사용 | 삭제한 키와 교체된 버전 기록을 이전 객체 버전에서 복원할 수 있습니다 | 확인합니다 |
| 기본 암호화 SSE-S3(`AES256`) | 서버가 키를 암호화해 디스크에 저장합니다 | 기본 암호화의 설정 여부만 확인하고 방식은 확인하지 않습니다 |
| 최신이 아닌 객체 버전(noncurrent version)을 제거하는 수명 주기 규칙 | 삭제한 키를 복원할 수 있는 기간을 정합니다. 규칙이 없으면 삭제한 키가 버킷에 계속 남습니다 | 확인하지 않습니다 |
| 퍼블릭 액세스 차단, 다른 주체의 요청과 TLS를 사용하지 않는 요청을 거부하는 버킷 정책. AWS에서는 애플리케이션의 VPC 엔드포인트를 거치지 않은 요청도 거부할 수 있습니다 | 버킷을 읽을 수 있는 사람은 키도 읽을 수 있습니다. 버킷에는 애플리케이션만 기록해야 합니다 | 확인하지 않습니다 |

애플리케이션의 역할이나 사용자에게는 다음 권한이 필요합니다.

| 권한 | 대상 | 필요한 작업 |
|---|---|---|
| `s3:ListBucket`, `s3:ListBucketVersions` | 버킷 | 키 목록 조회, 복원할 때 삭제한 키 조회 |
| `s3:GetBucketVersioning`, `s3:GetEncryptionConfiguration` | 버킷 | 시작할 때의 확인. RustFS에서는 두 번째 권한의 이름이 `s3:GetBucketEncryption`입니다 |
| `s3:GetObject`, `s3:GetObjectVersion`, `s3:GetObjectTagging` | `keys/*` | 키, 버전 기록, 규칙 읽기 |
| `s3:PutObject`, `s3:PutObjectTagging` | `keys/*` | 새 키와 규칙 저장, 버전 기록 저장 |
| `s3:DeleteObject` | `keys/*`. `keys/*/version`에는 거부 | 사용하지 않는 키 삭제. 버전 기록은 삭제하지 않습니다 |

AWS S3에서는 역할의 권한을 더 제한해 이미 있는 키를 덮어쓰지 못하게 할 수 있습니다. `s3:PutObject`를 다음 조건에서만 허용하세요. 이 조건은 AWS S3에 추가로 적용하는 설정이며, AWS S3를 포함한 어떤 서버에서도 동작을 확인하지 않았습니다.

| `s3:PutObject` 대상 | 필요한 조건 키 |
|---|---|
| `keys/*` | `s3:if-none-match`. 새 키와 첫 버전 기록을 저장할 때 사용합니다 |
| `keys/*/version` | `s3:if-none-match` 또는 `s3:if-match`. `s3:if-match`는 버전 기록을 교체할 때 사용합니다 |

`s3:DeleteObjectVersion`과 버킷 설정을 바꾸는 권한은 부여하지 마세요. 이 권한이 없으면 애플리케이션을 탈취한 사람도 수명 주기 규칙으로 제거되기 전의 삭제된 키를 완전히 없앨 수 없습니다.

> ⚠ RustFS에서는 서버에 환경 변수 `RUSTFS_SSE_S3_MASTER_KEY`(Base64로 인코딩한 무작위 32바이트)를 지정해야 이 기본 암호화를 설정한 버킷에 기록할 수 있습니다. 이 값의 사본을 서버 밖에 보관하세요. 값이 유실되면 버킷에 있는 모든 키도 유실됩니다.

### 이전 릴리스로 롤백

이전 릴리스에는 이후 릴리스에서 암호화하기 시작한 컬럼의 `KeyUsage` 빈이 없으므로, 그 컬럼의 행을 집계하지 않습니다. 이전 릴리스의 유지 관리 작업은 마지막 전환 시각에서 `deletion-delay`(기본값 24시간)가 지나면 이 행에 필요한 키를 삭제합니다. 이런 롤백을 할 때는 유지 관리 작업도 중지하고, 이후 릴리스를 다시 배포한 뒤에 실행하세요.

## 관련 문서

- [키 교체](ko/encryption/rotating-keys.md)
- [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md)
- [설정 레퍼런스](ko/encryption/configuration-reference.md)
