# 저장된 파일 다루기

`FileStorageService`로 저장 경로를 처리하는 방법과 CloudFront로 파일 하나의 열람을 허용하는 방법을 설명합니다. 파일 읽기, 전체 또는 일부 전송, 링크 생성, 정보 조회, 삭제를 다루며, 같은 호출이 로컬 디스크와 S3에서 모두 동작합니다.

## 저장 경로

```text
uploads
├── documents
│   └── 2026/03/01/3f1c9a52-....pdf
└── images
    └── 2026/03/01/8d2e7b10-....webp
```

파일은 디렉터리, 날짜, 확장자를 유지한 무작위 이름으로 저장됩니다: `documents/2026/03/01/<uuid>.pdf`. 이 경로가 파일의 식별자입니다. 애플리케이션의 테이블에 보관하세요. 다른 모든 호출은 이 경로를 인자로 받습니다. 사용자가 지정한 이름은 경로에 포함되지 않으므로 `report.pdf`를 여러 번 업로드해도 충돌하지 않고, 파일 이름이 파일 시스템에 전달되지 않습니다. 확장자는 ASCII 영문자와 숫자 1~16자일 때만 유지합니다. `a.mp4/../x`처럼 확장자가 이 형식이 아닌 이름은 확장자 없이 무작위 이름만으로 저장합니다.

## 연산

| 호출 | 동작 | 로컬 저장소의 결과 |
|---|---|---|
| `store(inputStream, originalName, directory)`, `store(..., mimeType, directory)`, `store(..., mimeType, directory, cacheControl)` | 업로드를 거치지 않은 스트림을 저장합니다. 마지막 형식은 파일을 읽을 때 저장소가 반환할 `Cache-Control`을 지정합니다 | `StoredFileInfo`. `Cache-Control`은 무시합니다 |
| `retrieve(storedPath)` | 파일을 스트림으로 읽는 `Resource`로 반환합니다 | 파일. 존재하지 않는 경로는 호출 즉시 `PATH_NOT_FOUND` 코드의 `StorageException`을 발생시킵니다 |
| `exists(storedPath)` | 파일의 존재 여부를 반환합니다 | `true` 또는 `false` |
| `describe(storedPath)`, `describe(storedPath, false)` | `StoredObjectInfo`를 반환합니다: `storedPath`, `size`, `contentType`, `lastModified`. 두 번째 인자가 false가 아니면 `checksum`도 포함합니다 | 크기 15, 타입 `application/pdf`, SHA-256 체크섬 |
| `getPublicUrl(storedPath)` | 파일의 URL | `/files/documents/2026/03/01/<uuid>.pdf` |
| `getDownloadUrl(storedPath, validFor, downloadFileName)` | 내려받기용 링크. 서명된 링크를 지원하는 저장소에서는 지정한 파일 이름으로 내려받습니다 | 공개 URL과 같은 값 |
| `getThumbnail(storedPath, width, height)`, `getThumbnailUrl(...)` | 이미지의 썸네일과 URL | [이미지 처리](ko/file/processing-images.md) 참고 |
| `delete(storedPath)` | 파일과 그 썸네일을 삭제합니다 | 파일과 썸네일이 하나도 남지 않으면 `true`(이미 없던 파일 포함). 파일이나 썸네일을 삭제하지 못하면 `false`이며, 이때는 삭제를 다시 시도해야 합니다 |
| `supportsDirectUpload()`, `createDirectUpload(...)` | 브라우저가 저장소로 직접 업로드하게 합니다 | 지원하지 않습니다. [S3에 파일 저장](ko/file/storing-files-in-s3.md) 참고 |
| `isConfigured()` | 저장소에 필요한 설정이 있는지 반환합니다 | `true` |

## 원본 이름으로 내려받기

```java
@GetMapping("/attachments/{id}")
public ResponseEntity<Resource> download(@PathVariable String id) {
    Attachment attachment = attachments.findById(id).orElseThrow();
    Resource file = fileStorageService.retrieve(attachment.getStoredPath());

    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType(attachment.getMimeType()))
        .contentLength(attachment.getSize())
        .header(HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment().filename(attachment.getOriginalName(), StandardCharsets.UTF_8).build().toString())
        .body(file);
}
```

파일은 애플리케이션 레코드의 식별자로 조회하세요. 클라이언트가 보낸 경로는 사용하지 않습니다. 열람 권한은 이 레코드를 기준으로 판단합니다. 콘텐츠 타입을 지정하지 않으면 `Resource`가 JSON 변환기의 출력으로 기록됩니다.

## 파일의 일부 전송

위 엔드포인트는 `Range` 헤더가 있는 요청에도 응답합니다. 영상 플레이어는 사용자가 재생 위치를 옮길 때 이 요청을 보냅니다. Spring MVC는 본문이 `Resource`이면 요청한 범위의 바이트를 206으로 응답하며, 두 저장소 모두 그 범위만 읽습니다.

| 저장소 | `retrieve`가 반환하는 `Resource` | 범위 요청에서 읽는 내용 |
|---|---|---|
| 로컬 | 파일 | 디스크에서 해당 범위 |
| S3 | `S3ObjectResource` | 버킷에 범위 요청을 한 번 보내 해당 범위 |

S3에서 `retrieve`는 메타데이터 요청을 한 번 보내고 그 밖의 내용은 전송하지 않습니다. 반환된 `Resource`는 아래와 같이 동작합니다.

| `S3ObjectResource`의 호출 | 결과 |
|---|---|
| `contentLength()`, `lastModified()`, `getFilename()` | 메타데이터 요청으로 받은 길이와 수정 시각, 저장 경로의 마지막 부분. 요청을 보내지 않습니다 |
| `exists()` | `true` |
| `getInputStream()` | 호출할 때마다 새 스트림. 바이트 요청은 처음 읽을 때 보냅니다 |
| `getDescription()` | `S3 object [<stored path>]` |

- 처음 읽기 전에 `skip`을 호출하면 시작 위치만 옮기고, 요청을 보낼 때 그 위치부터 버킷에 요청합니다. Spring의 범위 요청은 이 방식으로 버킷까지 전달됩니다.
- 마지막 바이트를 읽기 전에 스트림을 닫으면 요청을 중단하므로 객체의 나머지를 전송하지 않습니다. 읽지 않고 닫은 스트림은 요청을 보내지 않습니다.
- 객체 전체를 메모리에 읽지 않습니다. 파일이 커져도 메모리 사용량은 늘지 않습니다.
- 직접 연 스트림은 try-with-resources로 모두 닫으세요. 열려 있는 스트림은 버킷 연결을 하나 사용합니다. Spring이 응답으로 기록하는 `Resource`의 스트림은 Spring이 닫습니다.
- `retrieve`와 처음 읽기 사이에 객체가 삭제되면, 처음 읽을 때 `PATH_NOT_FOUND` 코드의 `StorageException`이 발생합니다.

## CloudFront로 파일 하나 열람 허용

버킷 앞의 CloudFront 배포가 일부 경로에 서명된 쿠키를 요구할 때, `CloudFrontCookieSigner`는 지정한 시각까지 저장된 파일 하나만 열람할 수 있는 쿠키에 서명합니다. 브라우저는 CloudFront에서 파일을 읽으며, 바이트가 애플리케이션을 거치지 않습니다.

```yaml
simplix:
  file:
    cloudfront:
      domain: media.example.com
      key-pair-id: K2JCJMDEHXQW5F
      private-key: ${CLOUDFRONT_PRIVATE_KEY:}
      signed-prefixes:
        - videos
```

`cloudFrontCookieSigner` 빈은 `domain`, `key-pair-id`, `private-key`에 모두 값이 있을 때만 등록됩니다. CloudFront가 없는 환경에서도 실행하는 코드에서는 `ObjectProvider`로 주입하세요.

```java
@PostMapping("/lessons/{id}/video-access")
public SimpliXApiResponse<String> videoAccess(@PathVariable String id, HttpServletResponse response) {
    Lesson lesson = lessons.findById(id).orElseThrow();
    CloudFrontCookieSigner signer = cloudFrontCookieSigner.getIfAvailable();
    if (signer == null || !signer.supports(lesson.getVideoPath())) {
        return SimpliXApiResponse.success("/api/lessons/" + id + "/video");
    }

    SignedCookies signed = signer.sign(lesson.getVideoPath(), Instant.now().plusSeconds(600));
    signed.cookies().forEach((name, value) -> response.addHeader(HttpHeaders.SET_COOKIE,
        ResponseCookie.from(name, value).path(signed.url()).secure(true).httpOnly(true).build().toString()));
    return SimpliXApiResponse.success(signed.url());
}
```

| 멤버 | 내용 |
|---|---|
| `supports(storedPath)` | 경로가 `signed-prefixes` 중 하나의 아래에 있는지 여부. `videos`는 `videos/2026/a.mp4`에 해당하고 `videosx/a.mp4`에는 해당하지 않습니다. `videos/../static/a`처럼 빈 세그먼트나 `.`, `..` 세그먼트가 있는 경로에는 항상 `false`를 반환합니다 |
| `sign(storedPath, expiresAt)` | `https://<domain>/<storedPath>`에 대한 `SignedCookies` |
| `SignedCookies.url()` | 배포에서 파일의 경로(`/<storedPath>`) |
| `SignedCookies.cookies()` | 전송할 순서대로 정렬된 쿠키 이름과 값: `CloudFront-Expires`, `CloudFront-Signature`, `CloudFront-Key-Pair-Id` |
| `SignedCookies.expiresAt()` | 쿠키가 만료되는 시각. 초 단위입니다 |

- 쿠키는 URL 하나만 지정하는 미리 준비된 정책(canned policy)을 사용합니다. CloudFront는 요청마다 요청 URL로 정책을 다시 구성하므로, 한 파일의 쿠키로 다른 파일을 열람할 수 없습니다.
- 서명기는 쿠키의 이름과 값만 반환합니다. `Path`, `Secure`, `HttpOnly`, `SameSite`, `Domain`은 응답을 작성하는 코드에서 지정하세요. 쿠키를 설정한 도메인에 페이지와 배포가 함께 속해야 브라우저가 CloudFront로 쿠키를 보냅니다.
- 저장 경로는 변환 없이 URL에 사용합니다. 경로가 비어 있거나, 슬래시로 시작하거나, URL 경로에서 인코딩되는 문자(공백, `?`, `%`, ASCII 범위 밖의 문자 등)를 포함하거나, 빈 세그먼트나 `.`, `..` 세그먼트가 있으면 `sign`이 `IllegalArgumentException`을 던집니다. 모듈이 생성한 저장 경로는 항상 통과합니다.
- 비공개 키는 애플리케이션이 시작할 때 읽으며 로그에 기록하지 않습니다. 값이 PKCS#8이나 PKCS#1 PEM 형식의 RSA 비공개 키가 아니면 애플리케이션이 시작하지 않습니다. 이때 메시지에는 `simplix.file.cloudfront.private-key`만 포함되고 키는 포함되지 않습니다.
- 서명은 CloudFront가 기본으로 검증하는 SHA-1 기반 RSA 방식입니다. AWS SDK의 CloudFront 라이브러리는 필요하지 않습니다.

## 레코드와 함께 삭제

```java
@Transactional
public void remove(String id) {
    Attachment attachment = attachments.findById(id).orElseThrow();
    attachments.delete(attachment);
    fileStorageService.delete(attachment.getStoredPath());
}
```

모듈은 어느 레코드가 파일을 참조하는지 알지 못하며, 파일을 자체적으로 삭제하지 않습니다. 레코드를 삭제할 때 파일도 삭제하세요. 삭제하지 않은 파일은 공간만 차지합니다.

`delete`는 파일의 썸네일을 먼저 삭제하고 파일을 마지막에 삭제합니다. 로컬 저장소는 썸네일 캐시의 크기 폴더를 모두 확인합니다. S3 저장소는 `simplix.file.thumbnail.s3-prefix` 아래의 크기 폴더를 한 번 나열하고, 각 폴더에 있는 그 파일의 키를 한 번의 일괄 요청으로 삭제합니다. 그 크기가 있는지는 먼저 확인하지 않습니다. 썸네일을 삭제하지 못하면 파일을 남기고 `false`를 반환합니다. 실패한 삭제를 다시 시도하는 호출은 그때 썸네일을 삭제합니다. S3에서는 파일 하나를 세 번의 요청(나열, 일괄 삭제, 파일 삭제)으로 삭제하며, 썸네일을 만든 적이 없으면 두 번입니다. 버전 관리를 켠 버킷에서는 없던 키에 삭제 마커가 남습니다. `ExpiredObjectDeleteMarker`를 지정한 수명 주기 규칙이 이런 마커를 정리합니다.

## 저장소 밖을 가리키는 경로

로컬 저장소는 모든 경로를 기본 폴더 기준으로 해석하고, 기본 폴더 밖을 가리키는 경로를 거부합니다. `retrieve("../../etc/passwd")`, `describe`, `getThumbnail`은 `INVALID_PATH` 코드의 `StorageException`을 발생시키고, 기본 폴더 밖으로 이어지는 디렉터리를 지정한 `store`도 같은 예외를 발생시킵니다. `exists`와 `delete`는 `false`를 반환하고 파일을 변경하지 않습니다.

| `StorageException`의 코드 | 의미 |
|---|---|
| `PATH_NOT_FOUND` | 해당 경로에 파일이 없음 |
| `INVALID_PATH` | 이 저장소의 저장 경로가 아님 |
| `WRITE_FAILED`, `READ_FAILED`, `DELETE_FAILED` | 저장소에서 해당 연산이 실패함 |
| `PERMISSION_DENIED`, `STORAGE_FULL` | 권한이나 공간이 부족해 저장소가 거부함 |
| `CHECKSUM_CALCULATION_FAILED` | 체크섬을 계산하지 못함 |
| `NOT_CONFIGURED` | S3 저장소에 필요한 설정이 없습니다. 메시지에 누락된 설정이 포함됩니다 |
| `UNSUPPORTED_OPERATION` | 저장소가 지원하지 않는 연산. 로컬 저장소의 직접 업로드가 여기에 해당합니다 |

## 관련 문서

- [파일 업로드](ko/file/uploading-files.md)
- [S3에 파일 저장](ko/file/storing-files-in-s3.md)
- [설정 레퍼런스](ko/file/configuration-reference.md)
