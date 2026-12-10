# simplix-file 문제 해결

파일을 저장하고 제공할 때 발생하는 증상과 원인, 조치를 정리합니다.

| 증상 | 원인 | 조치 |
|---|---|---|
| 거부된 업로드가 상태 500과 `GEN_INTERNAL_SERVER_ERROR`로 응답됨 | 스타터의 예외 핸들러는 `FileUploadException`을 처리하지 않습니다 | [시작하기](ko/file/getting-started.md)의 어드바이스를 추가하세요 |
| 수 MB가 넘는 업로드가 컨트롤러 실행 전에 상태 500으로 응답됨 | Spring의 멀티파트 한도에서 거부되었습니다 | `spring.servlet.multipart.max-file-size`와 `max-request-size`를 늘리고, 어드바이스에서 `MaxUploadSizeExceededException`을 처리하세요 |
| 내려받기 응답이 파일이 아닌 JSON으로 반환됨 | 응답에 콘텐츠 타입이 없어 JSON 변환기가 `Resource`를 기록했습니다 | `describe`나 애플리케이션 레코드의 값으로 콘텐츠 타입을 지정하세요 |
| 파일 URL이 404로 응답하거나 로그인 페이지로 리다이렉트됨 | 모듈은 URL만 구성하고 파일을 제공하지 않습니다. `/api` 밖의 경로는 폼 로그인으로 처리됩니다 | 내려받기 엔드포인트를 작성하고 `public-url-prefix`를 그 경로에 맞추세요 |
| 파일이 예상과 다른 디렉터리에 저장됨 | 요청에 디렉터리를 지정하지 않으면 MIME 타입에 따라 저장합니다. 이미지는 `images`, 영상은 `videos`, 그 밖의 파일은 `files`입니다 | 요청에 디렉터리를 지정하거나 `simplix.file.directories`에 규칙을 추가하세요. 경로는 결과에서 읽으세요 |
| 애플리케이션이 `simplix.file.directories: '...' is listed under both '...' and '...'` 메시지와 함께 시작하지 않음 | 같은 MIME 값을 두 디렉터리에 등록했거나, `images`나 `videos`의 기본 규칙에 있는 값을 다른 이름으로 등록했습니다 | 값을 한 곳에만 등록하세요. `image/*`나 `video/*`의 디렉터리를 바꾸려면 기본 규칙과 같은 이름으로 규칙을 등록하세요 |
| PNG가 WebP나 JPEG로 저장됨 | 크기 한도를 넘는 이미지는 크기를 조정하고, 일정 크기 이상이면 변환합니다 | 결과의 타입을 저장하세요. 원본을 유지하려면 `enableWebpOptimization(false)`를 지정하거나 한도를 늘리세요 |
| 빈 파일이 저장됨 | `processAndStoreGenericFile`과 `processAndStoreImage`는 검증을 건너뜁니다 | 사용자가 보낸 파일에는 `processAndStore`를 사용하세요 |
| 확장자가 맞지 않는 파일이 허용됨 | 확장자와 콘텐츠 타입이 일치하지 않아도 로그에만 기록합니다 | 필요하면 애플리케이션 코드에서 확장자를 검사하세요 |
| `No image reader found for the input` | 내용이 이미지가 아니거나 HEIC처럼 리더가 없는 형식입니다 | JPEG, PNG, GIF, WebP를 허용하고, 이 예외에는 상태 400으로 응답하세요 |
| 모든 S3 호출이 `NOT_CONFIGURED`를 발생시킴 | 버킷, 액세스 키, 시크릿 키 중 누락된 값이 있습니다. 메시지에 해당 항목이 포함됩니다 | 누락된 속성을 지정하거나 `StorageConfigurationSource`로 제공하세요 |
| 모든 S3 호출이 `access-key (not used with credentials=chain)`가 포함된 `NOT_CONFIGURED`를 발생시킴 | `credentials`가 `chain`인데 키도 지정되어 있습니다 | 키를 삭제하거나 `credentials`를 `static`으로 지정하세요 |
| S3 호출이 `Unable to load credentials from any of the providers in the chain`으로 실패함 | `credentials`가 `chain`인데 체인이 확인하는 위치에 인증 정보가 없습니다 | 작업에 역할을 부여하거나, 체인이 확인하는 위치 중 한 곳에 키를 두세요 |
| S3 파일의 링크가 1시간 뒤에 동작하지 않음 | `s3.public-url-prefix`가 없으면 `getPublicUrl`이 만료되는 서명된 링크를 반환합니다 | 링크는 필요할 때 생성하고 저장하지 마세요. 저장 경로를 보관하세요 |
| 파일을 여러 번 읽은 뒤 S3 호출이 연결을 기다림 | `retrieve`가 반환한 `Resource`에서 연 스트림을 닫지 않았습니다. 열린 스트림마다 연결을 하나 사용합니다 | 직접 연 스트림은 try-with-resources로 모두 닫으세요 |
| S3에 영상을 저장할 때 `Access Denied`로 실패함 | 버킷 정책에 접두어를 나열했는데 `videos/*`가 없습니다. 디렉터리를 지정하지 않은 영상은 `videos`에 저장됩니다 | [S3에 파일 저장](ko/file/storing-files-in-s3.md)의 안내에 따라 디렉터리를 허용하세요 |
| `CloudFrontCookieSigner` 빈이 없음 | `simplix.file.cloudfront.domain`, `key-pair-id`, `private-key` 중 값이 없거나 비어 있는 항목이 있습니다 | 세 값을 모두 지정하세요. 서명기가 없어도 되는 코드에서는 `ObjectProvider`로 주입하세요 |
| 애플리케이션이 `simplix.file.cloudfront.private-key cannot be read` 메시지와 함께 시작하지 않음 | 값이 PKCS#8이나 PKCS#1 PEM 형식의 RSA 비공개 키가 아니거나, 설정에 넣는 과정에서 줄 구조가 바뀌었습니다 | `BEGIN` 줄과 `END` 줄을 포함한 PEM을 변경 없이 전달하세요 |

## 관련 문서

- [simplix-file 동작 방식](ko/file/how-it-works.md)
- [설정 레퍼런스](ko/file/configuration-reference.md)
