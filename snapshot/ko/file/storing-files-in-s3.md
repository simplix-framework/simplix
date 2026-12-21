# S3에 파일 저장

AWS S3나 MinIO 같은 S3 호환 저장소에 파일을 보관하고, 만료되는 링크를 제공하고, 브라우저가 버킷으로 직접 업로드하게 하는 방법을 설명합니다.

## 1단계. 버킷 설정

```yaml
# AWS S3
simplix:
  file:
    storage:
      provider: s3
      s3:
        bucket: library-files
        region: ap-northeast-2
        access-key: ${AWS_ACCESS_KEY_ID}
        secret-key: ${AWS_SECRET_ACCESS_KEY}
        path-style-access: false
```

```yaml
# MinIO
simplix:
  file:
    storage:
      provider: s3
      s3:
        endpoint: http://localhost:9000
        bucket: library-files
        access-key: ${MINIO_ACCESS_KEY}
        secret-key: ${MINIO_SECRET_KEY}
        path-style-access: true
```

- `bucket`은 필수입니다. `credentials`가 기본값 `static`이면 `access-key`, `secret-key`도 필수입니다. 하나라도 없으면 애플리케이션은 시작되지만 `isConfigured()`가 false를 반환하고, 모든 연산이 누락된 설정 이름이 포함된 `NOT_CONFIGURED` 코드의 `StorageException`을 발생시킵니다.
- `endpoint`에는 AWS가 아닌 저장소를 지정합니다. AWS S3에서는 지정하지 않습니다.
- `path-style-access`의 기본값은 MinIO에 필요한 `true`입니다. AWS S3에서는 `false`를 사용합니다.
- 버킷이 없으면 저장소를 처음 사용할 때 생성합니다. 인증 정보에 생성 권한이 있어야 합니다.

### 설정 밖에 둔 인증 정보로 서명

`credentials`는 저장소가 요청에 서명할 때 쓰는 인증 정보를 어디서 가져올지 지정합니다.

| `credentials` | 서명에 쓰는 인증 정보 | 필수 설정 |
|---|---|---|
| `static` (기본값) | 이 설정의 `access-key`와 `secret-key` | `bucket`, `access-key`, `secret-key` |
| `chain` | AWS SDK 기본 자격 증명 체인(default credentials chain) | `bucket` |

```yaml
# AWS S3 on ECS, signed with the task role
simplix:
  file:
    storage:
      provider: s3
      s3:
        credentials: chain
        bucket: library-files
        region: ap-northeast-2
        path-style-access: false
```

체인은 아래 위치를 순서대로 확인하고, 인증 정보가 있는 첫 위치의 값을 사용합니다.

1. Java 시스템 속성 `aws.accessKeyId`, `aws.secretAccessKey`
2. 환경 변수 `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`
3. 웹 ID 토큰(EKS의 서비스 계정용 IAM 역할)
4. `~/.aws/credentials`와 `~/.aws/config`의 프로필
5. 컨테이너 자격 증명 엔드포인트(ECS 작업 역할, EKS Pod Identity)
6. EC2 인스턴스 메타데이터

- `chain`은 AWS 전용이 아닙니다. 1, 2, 4번 위치 중 한 곳에 MinIO, RustFS 같은 S3 호환 저장소의 키를 두면 그 저장소에도 서명합니다. 3, 5, 6번 위치는 AWS 인증 정보만 제공합니다.
- `credentials` 속성을 비워 두면 기본값 `static`으로 동작합니다. `StorageConfigurationSource`가 `credentials` 값 없이 설정을 반환하면 저장소는 설정되지 않은 상태가 되고, 누락된 설정으로 `credentials`를 보고합니다.
- `chain`에서는 `access-key`와 `secret-key`를 사용하지 않습니다. 둘 중 하나라도 지정하면 저장소는 설정되지 않은 상태가 되어, `isConfigured()`가 false를 반환하고 모든 연산이 해당 설정 이름이 포함된 `NOT_CONFIGURED`를 발생시킵니다.
- 인증 정보는 첫 요청에서 조회합니다. 저장소가 시작할 때 수행하는 버킷 확인이 첫 요청입니다. ECS에서는 컨테이너 자격 증명 엔드포인트에서 인증 정보를 바로 받습니다. 인증 정보가 있는 위치가 하나도 없으면 인스턴스 메타데이터 조회가 시간 초과된 뒤에 조회를 마치고, 저장소가 SDK의 메시지를 로그에 기록합니다.
- 서명된 링크는 서명에 쓴 인증 정보가 만료되면 함께 만료됩니다. 작업 역할처럼 임시 인증 정보를 쓰면 링크에 지정한 유효 시간보다 먼저 만료될 수 있습니다.

## 2단계. 같은 코드 사용

업로드, 썸네일, [저장된 파일 다루기](ko/file/working-with-stored-files.md)의 호출은 변경 없이 동작합니다. 바이트가 저장되는 위치와 URL의 형태만 달라집니다.

|  | 로컬 | S3 |
|---|---|---|
| `getPublicUrl` | `public-url-prefix`와 저장 경로 | `s3.public-url-prefix`가 있으면 접두어와 경로. 없으면 `presigned-url-expiration`분(기본 60분) 동안 유효한 서명된 링크 |
| `getDownloadUrl` | 공개 URL | 전달한 유효 시간과 내려받기 파일 이름이 적용된 서명된 링크 |
| `store` | 파일을 기록합니다. `Cache-Control`은 무시합니다 | 버킷으로 스트리밍합니다. `multipart-part-size`보다 긴 스트림은 멀티파트 업로드로 전송합니다. `Cache-Control`은 객체와 함께 저장합니다 |
| `retrieve` | 파일을 엽니다 | 객체의 메타데이터를 읽고, 바이트는 스트림을 읽는 만큼 전송합니다. [저장된 파일 다루기](ko/file/working-with-stored-files.md) 참고 |
| 썸네일 | 캐시 폴더. 파일과 함께 삭제합니다 | 버킷의 `thumbnail.s3-prefix` 아래. 파일과 함께 삭제합니다 |
| 직접 업로드 | 지원하지 않음 | 지원 |

## 내려받기 링크 제공

```java
String url = fileStorageService.getDownloadUrl(
    attachment.getStoredPath(),
    Duration.ofMinutes(5),
    attachment.getOriginalName()
);
```

브라우저가 버킷에서 원본 이름으로 직접 내려받으며, 바이트가 애플리케이션을 거치지 않습니다. `retrieve`는 파일 크기와 관계없이 전체를 메모리에 읽지 않고 전송하지만, 바이트가 애플리케이션을 거칩니다. 브라우저가 버킷에서 직접 읽어도 되는 파일에는 링크를 사용하세요. 링크의 유효 시간은 7일을 넘을 수 없습니다. `s3.public-url-prefix`를 지정하면 버킷이 공개 상태이거나 CDN 뒤에 있는 것으로 간주해, URL 메서드가 서명 없이 접두어를 추가한 경로를 반환합니다.

## 브라우저에서 버킷으로 직접 업로드

```java
@PostMapping("/attachments/upload-ticket")
public SimpliXApiResponse<PresignedUpload> ticket(@RequestBody @Valid UploadTicketRequest request) {
    PresignedUpload upload = fileStorageService.createDirectUpload(
        "documents", request.fileName(), request.contentType(), request.size(), Duration.ofMinutes(10));
    return SimpliXApiResponse.success(upload);
}

@PostMapping("/attachments/confirm")
public SimpliXApiResponse<Void> confirm(@RequestBody @Valid UploadConfirmRequest request) {
    StoredObjectInfo stored = fileStorageService.describe(request.storedPath());
    attachments.register(request.storedPath(), request.fileName(), stored.contentType(), stored.size(), stored.checksum());
    return SimpliXApiResponse.success(null);
}
```

1. 클라이언트가 파일의 이름, 타입, 크기를 전달해 애플리케이션에 업로드 티켓을 요청합니다.
2. 애플리케이션이 `PresignedUpload`를 반환합니다. 파일이 저장될 `storedPath`, `url`, HTTP `method`, 전송할 `headers`, `expiresAt`으로 구성됩니다.
3. 클라이언트가 해당 메서드와 헤더로 `url`에 파일을 전송합니다. 크기와 타입이 서명에 포함되므로 다른 파일을 보내면 저장소가 거부합니다. `headers`에는 `if-none-match: *`도 들어 있어, 티켓 하나로 객체를 한 번만 생성할 수 있습니다.
4. 클라이언트가 완료를 알리면, 애플리케이션은 레코드를 생성하기 전에 `describe`로 객체를 조회합니다. 이 조회로 업로드가 실제로 완료되었는지 확인합니다.

요청 한 건으로 전송할 수 있는 크기는 최대 5GB입니다. 직접 업로드는 `FileProcessingService`를 거치지 않으므로 검증, 크기 조정, 변환이 적용되지 않습니다. 타입과 크기는 티켓을 요청할 때 확인하고 `describe` 결과로 다시 확인하세요. 로컬 저장소에서도 실행되는 코드에서는 먼저 `supportsDirectUpload()`를 호출하세요.

### 티켓 하나에 업로드 한 번

모든 티켓은 `If-None-Match: *` 헤더를 서명에 포함하고, `headers`에 `if-none-match`로 반환합니다.

- 저장소는 `storedPath`에 객체가 없을 때만 객체를 생성합니다. 같은 `url`로 보낸 두 번째 요청에는 상태 412로 응답하고 저장된 객체를 변경하지 않습니다. 따라서 애플리케이션이 `describe`로 이미 확인한 파일을 같은 티켓으로 교체할 수 없습니다.
- 이 헤더를 뺀 요청은 서명 검증에 실패하며, 저장소가 상태 403으로 응답합니다.
- 저장소는 객체가 있는지만 검사하고 티켓을 사용했는지는 검사하지 않습니다. 애플리케이션이 객체를 삭제하면 같은 티켓으로 `expiresAt`까지 객체를 다시 생성할 수 있습니다. 티켓의 유효 시간을 짧게 지정하세요.
- 브라우저는 버킷의 CORS 규칙이 허용하는 헤더만 전송합니다. 규칙에 허용할 요청 헤더를 나열했다면 `content-type`, `cache-control`과 함께 `if-none-match`를 추가하세요.

### 객체의 Cache-Control 지정

`createDirectUpload`의 여섯 번째 인자로 버킷이 객체와 함께 저장하는 `Cache-Control`을 지정합니다.

```java
PresignedUpload upload = fileStorageService.createDirectUpload(
    "videos", request.fileName(), request.contentType(), request.size(), Duration.ofMinutes(10),
    "private, no-store");
```

- 이 값은 크기, 타입과 마찬가지로 서명에 포함됩니다. 티켓의 `headers`에 `cache-control`이 들어가며, 클라이언트는 이 값을 그대로 전송해야 합니다. 헤더를 빼거나 다른 값을 보낸 업로드는 저장소가 상태 403으로 거부합니다.
- 버킷은 이후 객체를 읽는 모든 요청에 이 `Cache-Control`로 응답합니다. 서명된 링크로 읽을 때도 같고, 버킷 앞의 CDN도 이 헤더를 그대로 전달합니다. CDN에서 헤더를 추가할 수 없어 객체에 헤더를 지정해야 할 때 사용하세요.
- `null`이나 빈 값을 전달하면 이 인자가 없는 호출과 같이 헤더에 서명하지 않습니다. 제어 문자가 포함된 값은 `IllegalArgumentException`을 발생시킵니다.
- `store`는 다섯 번째 인자로 같은 값을 받습니다. 애플리케이션을 거치는 업로드에서는 `FileProcessingRequest.builder(file).cacheControl(...)`로 지정한 값을 `store`에 전달합니다. [파일 업로드](ko/file/uploading-files.md)를 참고하세요.

## 실행 중 설정 변경

저장소는 `StorageConfigurationSource`에서 설정을 읽습니다. 기본 구현은 속성 값을 반환합니다. 관리자가 수정하는 테이블처럼 다른 위치에 설정을 보관하려면 빈을 직접 선언하세요.

```java
@Component
@RequiredArgsConstructor
public class DatabaseStorageSettings implements StorageConfigurationSource {

    private final StorageSettingRepository settings;

    @Override
    public StorageProperties.S3StorageConfig s3() {
        return settings.current().toS3Config();
    }

    @Override
    public long revision() {
        return settings.currentRevision();
    }
}
```

`revision()`은 연산마다 호출됩니다. 반환 값이 달라지면 저장소는 다음 호출부터 `s3()`의 설정으로 새 클라이언트를 생성하고, 이전 클라이언트는 실행 중이던 호출이 끝난 뒤 종료합니다. 따라서 재시작이 필요하지 않습니다. `revision()`은 비용이 낮아야 합니다. 테이블을 조회하지 말고 캐시한 값을 반환하세요.

## 대용량 파일

| 속성 | 기본값 | 의미 |
|---|---|---|
| `simplix.file.storage.s3.multipart-part-size` | 8MB | 각 파트의 크기이자 `store`가 사용하는 버퍼 크기. 5MB에서 512MB 사이로 유지됩니다 |

업로드 한 건에 사용할 수 있는 파트는 최대 10,000개이므로, `store`가 처리할 수 있는 최대 파일 크기는 파트 크기의 10,000배입니다. 기본값에서는 약 80GB입니다. 더 큰 파일에는 파트 크기를 늘리세요.

## 버킷 권한

인증 정보에는 애플리케이션이 저장하는 모든 디렉터리의 객체를 쓰고 읽고 삭제할 권한이 있어야 합니다. 요청에 디렉터리를 지정하지 않은 파일은 MIME 타입에 따라 저장되며, 영상은 `videos/`에 저장됩니다. 정책에 `images/*`, `files/*`처럼 접두어를 나열했다면 `videos/*`와 `simplix.file.directories`의 모든 디렉터리도 추가하세요. 디렉터리를 정하는 순서는 [파일 업로드](ko/file/uploading-files.md)를 참고하세요. `thumbnail.s3-prefix` 아래에도 같은 권한이 필요하며, 버킷에 대한 `s3:ListBucket`도 필요합니다. 시작할 때의 버킷 확인(`HeadBucket`)과 썸네일 삭제에 사용합니다.

## 관련 문서

- [저장된 파일 다루기](ko/file/working-with-stored-files.md)
- [설정 레퍼런스](ko/file/configuration-reference.md)
- [문제 해결](ko/file/troubleshooting.md)
