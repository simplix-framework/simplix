# 파일 업로드

`FileProcessingService`가 업로드한 파일을 검증하고 저장하는 과정, 업로드별로 제한을 지정하는 방법, 결과에 포함된 정보를 설명합니다.

## 업로드 저장 방식

| 메서드 | 검증 | 저장 위치 |
|---|---|---|
| `processAndStore(request)` | 빈 파일, 크기, 허용 타입 | 요청에 지정한 디렉터리. 지정하지 않으면 MIME 타입으로 판정한 디렉터리. 이미지는 먼저 이미지 처리를 적용합니다 |
| `processAndStoreImage(file, maxWidth, maxHeight)` | 내용이 이미지인지 여부 | MIME 타입으로 판정한 디렉터리. 크기를 조정하고 변환합니다 |
| `processAndStoreGenericFile(file, directory)` | 없음 | 지정한 디렉터리. `null`이면 MIME 타입으로 판정한 디렉터리. 파일을 그대로 저장합니다 |

사용자가 보낸 파일에는 `processAndStore`를 사용하세요. 나머지 메서드는 검증을 건너뜁니다. `processAndStoreGenericFile`에 빈 파일을 전달하면 0바이트 파일로 저장됩니다.

## 업로드별 제한 지정

```java
// A directory you name
FileProcessingRequest.of(file, "documents");

// No directory: the MIME type decides
FileProcessingRequest.builder(file).build();

// An image, with the largest side it may keep
FileProcessingRequest.forImage(file, 1200, 1200);

// Limits of this upload
FileProcessingRequest request = FileProcessingRequest.builder(file)
    .directory("contracts")
    .maxFileSize(DataSize.ofMegabytes(20))
    .allowedMimeTypes(Set.of("application/pdf"))
    .build();

ProcessedFileResult result = fileProcessingService.processAndStore(request);
```

| `FileProcessingRequest`의 필드 | 기본값 | 의미 |
|---|---|---|
| `file` | 필수 | 업로드한 파일 |
| `directory` | 지정하지 않음. MIME 타입으로 판정합니다 | 저장 경로의 첫 부분 |
| `maxFileSize` | `simplix.file.default-max-size`(10MB) | 허용하는 최대 크기 |
| `allowedMimeTypes` | `simplix.file.allowed-mime-types` | 허용하는 콘텐츠 타입 |
| `maxWidth`, `maxHeight` | `simplix.file.image.default-max-width`, `-height`(2048) | 이미지를 축소하는 기준 크기 |
| `enableWebpOptimization` | 설정을 따름 | `false`이면 이 이미지를 WebP로 변환하지 않습니다 |
| `cacheControl` | 지정하지 않음. 저장하지 않습니다 | S3 저장소가 파일과 함께 저장하고 읽기 요청마다 반환하는 `Cache-Control`(예: `private, no-store`). 로컬 저장소는 무시합니다 |

## 저장 디렉터리 결정

저장 경로의 첫 부분은 아래 순서로 정합니다.

1. 요청에 지정한 디렉터리. 처리한 이미지를 포함해 모든 파일에 적용합니다.
2. 정확한 MIME 타입이 등록된 규칙의 디렉터리.
3. MIME 타입의 범위(예: `image/*`)가 등록된 규칙의 디렉터리.
4. `files`. MIME 타입이 없는 업로드도 여기에 저장합니다.

판정에는 저장할 내용의 MIME 타입을 사용합니다. WebP로 변환한 이미지는 `image/webp`로 판정합니다. 대소문자와 `; charset=utf-8` 같은 매개변수는 비교하지 않습니다.

| 기본 규칙 | 디렉터리 |
|---|---|
| `image/*` | `images` |
| `video/*` | `videos` |

규칙은 `simplix.file.directories`에 추가합니다. 키는 디렉터리이고, 값은 정확한 타입이나 `type/*` 형태의 범위를 적은 목록입니다.

```yaml
simplix:
  file:
    directories:
      documents:
        - application/pdf
        - image/svg+xml
      sounds:
        - audio/*
```

| 업로드 | 저장 디렉터리 | 이유 |
|---|---|---|
| `application/pdf` | `documents` | 정확한 타입이 등록되어 있습니다 |
| `image/svg+xml` | `documents` | 정확한 타입이 범위 `image/*`보다 우선합니다 |
| `image/png` | `images` | 기본 규칙의 범위에 해당합니다 |
| `audio/mpeg` | `sounds` | 추가한 범위에 해당합니다 |
| `text/plain` | `files` | 해당하는 규칙이 없습니다 |

- 이름이 `images`나 `videos`인 규칙은 같은 이름의 기본 규칙을 대체합니다. `images: [image/png]`로 설정하면 GIF는 `files`에 저장됩니다.
- 디렉터리 이름의 앞뒤 슬래시는 제거합니다. 빈 이름과 `..`가 포함된 이름은 거부합니다.
- 같은 MIME 값이 두 디렉터리에 등록되어 있으면 애플리케이션이 시작하지 않습니다. 정확한 타입은 정확한 타입끼리, 범위는 범위끼리 비교합니다. 정확한 타입도 `image/*` 같은 범위도 아닌 값이 있을 때도 시작하지 않습니다. 메시지에는 겹친 값과 두 디렉터리 이름이 포함됩니다: `simplix.file.directories: 'application/pdf' is listed under both 'a' and 'b'`. `photos: [image/*]`처럼 기본 규칙에 이미 있는 범위를 다른 이름으로 등록해도 중복입니다. 이때는 기본 규칙과 같은 이름으로 규칙을 등록해 기본 규칙을 대체하세요.

규칙은 `FileDirectoryResolver` 타입의 빈 `fileDirectoryResolver`로 등록됩니다. `resolve(mimeType)`이 디렉터리를 반환하고, `FileDirectoryResolver.FALLBACK_DIRECTORY`의 값은 `files`입니다. 직접 업로드처럼 `FileProcessingService`를 거치지 않는 파일도 같은 디렉터리에 저장하려면 이 빈을 호출하세요.

```java
PresignedUpload upload = fileStorageService.createDirectUpload(
    fileDirectoryResolver.resolve(request.contentType()),
    request.fileName(), request.contentType(), request.size(), Duration.ofMinutes(10));
```

애플리케이션이 `FileDirectoryResolver` 빈을 직접 선언하면 모듈의 빈 대신 그 빈을 사용합니다.

## 검증 항목

1. 파일이 비어 있지 않은지 확인합니다. 비어 있으면 `EMPTY_FILE`입니다.
2. 크기가 한도 이내인지 확인합니다. 초과하면 `FILE_SIZE_EXCEEDED`이며 `File size 15 bytes exceeds maximum 5 bytes` 같은 메시지가 포함됩니다.
3. 콘텐츠 타입이 허용 목록에 있는지 확인합니다. `application/x-msdownload`처럼 목록에 없으면 `INVALID_FILE_TYPE`입니다.
4. 확장자를 콘텐츠 타입과 비교합니다. `photo.png`를 `application/pdf`로 보낸 것처럼 일치하지 않으면 로그에 경고를 기록하고 파일을 저장합니다.

콘텐츠 타입은 클라이언트가 보낸 값입니다. 이 검증은 파일 내용을 열어 보지 않으므로, 브라우저가 올바르게 표시한 타입은 걸러내지만 의도적으로 타입을 속인 파일은 걸러내지 못합니다. 기본 허용 타입은 JPEG, PNG, GIF, WebP, SVG 이미지와 PDF, Word, Excel, PowerPoint 형식, 일반 텍스트, CSV입니다.

## 결과 확인

```java
ProcessedFileResult result = fileProcessingService.processAndStore(FileProcessingRequest.of(file, "documents"));

attachment.setStoredPath(result.getStoredPath());     // documents/2026/03/01/<uuid>.pdf
attachment.setOriginalName(result.getOriginalName()); // Reading list.pdf
attachment.setMimeType(result.mimeType());            // application/pdf
attachment.setSize(result.getFileSize());             // 15
attachment.setChecksum(result.getChecksum());         // 64 hexadecimal characters
```

| `ProcessedFileResult`의 멤버 | 내용 |
|---|---|
| `storedInfo()` | `StoredFileInfo`: `originalName`, `storedName`, `storedPath`, `mimeType`, `fileSize`, `extension`, `checksum` |
| `getStoredPath()`, `getOriginalName()`, `getFileSize()`, `getExtension()`, `getChecksum()` | 같은 값을 반환하는 단축 메서드 |
| `category()` | `FileCategory`: `IMAGE`, `VIDEO`, `AUDIO`, `DOCUMENT`, `ARCHIVE`, `OTHER`. `isImage()`, `isVideo()`, `isAudio()`, `isDocument()`로 판정합니다 |
| `mimeType()`, `originalMimeType()` | 저장한 파일의 타입과 전송된 파일의 타입. 변환했으면 `wasMimeTypeChanged()`가 true입니다 |
| `width()`, `height()` | 저장한 이미지의 크기 |
| `wasOptimized()` | 이미지를 WebP로 변환했는지 여부 |

저장 경로, 원본 이름, 타입, 크기는 애플리케이션의 테이블에 보관하세요. 저장 이름은 무작위 식별자에 확장자를 추가한 값이고, 확장자가 ASCII 영문자와 숫자 1~16자가 아니면 식별자만 사용합니다. 그래서 사용자가 지정한 이름은 원본 이름에만 남습니다. 체크섬은 저장한 바이트의 SHA-256 값입니다.

## 오류

거부된 업로드는 `FileErrorCode`가 포함된 `FileUploadException`을 발생시킵니다. 스타터의 예외 핸들러는 이 예외를 처리하지 않으므로, [시작하기](ko/file/getting-started.md)의 예시처럼 어드바이스에서 직접 응답하세요.

| 코드 | 발생 조건 |
|---|---|
| `EMPTY_FILE` | 파일에 내용이 없음 |
| `FILE_SIZE_EXCEEDED` | 파일이 한도보다 큼 |
| `INVALID_FILE_TYPE` | 허용되지 않는 콘텐츠 타입 |
| `INVALID_IMAGE`, `IMAGE_PROCESSING_FAILED` | 이미지를 읽거나 처리하지 못함 |
| `STORAGE_WRITE_FAILED` | 저장소가 쓰기를 거부함 |
| `INVALID_EXTENSION`, `VIRUS_DETECTED`, `STORAGE_QUOTA_EXCEEDED`, `CHECKSUM_MISMATCH`, `MAX_FILES_EXCEEDED` | 모듈에서는 발생시키지 않습니다. 애플리케이션이 추가하는 검증에 사용합니다 |

## `FileProcessingService`의 기타 메서드

| 메서드 | 반환값 |
|---|---|
| `determineCategory(file)` | 저장하지 않고, 서비스가 업로드에 지정할 `FileCategory`를 반환합니다 |
| `shouldOptimizeToWebp(file)` | 이미지 설정에 따라 이 업로드를 WebP로 변환하는지 여부를 반환합니다 |
| `changeExtensionToWebp(filename)`, `extractExtension(filename)` | 확장자를 WebP로 바꾼 파일 이름과 파일 이름의 확장자를 반환합니다. 정적 메서드는 `StoredFileInfo.extractExtension(filename)`입니다 |

## 관련 문서

- [이미지 처리](ko/file/processing-images.md)
- [저장된 파일 다루기](ko/file/working-with-stored-files.md)
- [설정 레퍼런스](ko/file/configuration-reference.md)
