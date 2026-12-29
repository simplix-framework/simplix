# 변경 이력

SimpliX의 주요 변경 내용을 기록합니다. 항목에 연결된 GitHub 커밋에서 변경 내용을 자세히 볼 수 있습니다.

---

## 최근 변경 사항

### 2026-12

#### 새로운 기능
- **애플리케이션을 실행하면서 암호화 키 교체 (simplix-encryption)**
  - `simplix.encryption.provider: rotating`에서 키를 S3 버킷이나 디렉터리(`simplix.encryption.rotating.store`)에 보관. 프로필과 관계없이 사용. 처음 시작할 때 첫 키를 생성하고, 모든 인스턴스가 저장소를 주기적으로 조회해 같은 시각부터 새 키로 기록
  - 키는 용도별로 관리하고 용도마다 규칙을 지정. `convert`는 데이터를 새 키로 변환한 뒤 이전 키를 삭제하고, `keep`은 데이터를 만든 키를 그대로 사용. 용도 `encryption`은 기본으로 제공
  - `KeyRotation`으로 오래된 키를 교체하거나 즉시 교체하고, `KeyMaintenance`로 데이터를 변환하고 사용하지 않는 키를 삭제. `KeyRotation`과 `KeyMaintenance`는 애플리케이션의 작업에서 호출하며, 키로 만든 데이터마다 `KeyUsage`를 등록해야 함
  - `KeyedHasher`로 용도별 키를 사용한 HMAC-SHA256을 계산. 행을 검색하는 해시 컬럼에 사용
  - `KeyRestore`로 삭제한 키나 유실된 버전 기록을 복원. 행에 기록된 버전의 키가 저장소에 없으면 애플리케이션이 시작되지 않으며, 복원할 수 없는 키는 `simplix.encryption.rotating.allow-missing`에 지정해 그 키 없이 시작
  - 저장소 장애, 유실된 키, 교체된 키, 삭제된 키, 실패한 작업을 `KeyEvent`로 발행. 키가 없어 시작이 거부될 때는 거부하기 전에 이벤트를 발행. 사용할 수 있는 키가 없는 동안 암호화와 복호화는 503에 해당하는 오류 코드의 `KeyUnavailableException`으로 실패
  - `KeyProvider.current()`로 현재 키와 버전을 한 번에 조회. 직접 구현한 프로바이더는 변경할 필요가 없음

- **PostgreSQL을 스트림 브로커로 사용 (simplix-stream)**
  - `simplix.stream.distributed.broker: POSTGRES`에서 애플리케이션의 `DataSource`로 `LISTEN`/`NOTIFY`를 실행해 인스턴스 간에 스트림 데이터를 전달하고, 권고 잠금으로 수집 인스턴스를 선출. 다른 서버가 필요 없음
  - 인스턴스는 풀의 연결 하나로 `LISTEN`하고, 그 연결이 끊기면 5초마다 다시 시도. `DataSource`가 PostgreSQL이 아니면 시작을 거부
  - 끊겼던 `LISTEN`을 다시 시작한 인스턴스는 SSE 세션을 종료. 클라이언트는 다시 연결해 그동안 받지 못한 데이터를 조회. 처음 시작할 때는 종료하지 않음
  - `NOTIFY`로 보낼 수 없는 메시지(8000바이트 이상)는 이벤트가 발생한 인스턴스에만 전달하고 오류 로그를 기록
  - `simplix.stream.distributed.postgres.channel`로 채널 이름을 지정

- **설정 밖에 둔 인증 정보로 서명하는 S3 저장소 (simplix-file)**
  - `simplix.file.storage.s3.credentials`로 `static`(기본값, 기존처럼 `access-key`와 `secret-key` 사용) 또는 `chain`(ECS 작업 역할 같은 AWS SDK 기본 자격 증명 체인) 선택
  - `chain`에서는 버킷만 필수이고, 키를 함께 지정하면 저장소를 설정되지 않은 상태로 처리
  - `StorageConfigurationSource`가 `credentials` 값 없이 설정을 반환하면 오류로 중단하지 않고 설정되지 않은 상태로 처리

- **MIME 타입으로 저장 디렉터리 결정 (simplix-file)**
  - `FileDirectoryResolver`(빈 이름 `fileDirectoryResolver`)가 MIME 타입에 해당하는 디렉터리를 반환. `image/*`는 `images`, `video/*`는 `videos`, 그 밖의 타입과 타입이 없는 업로드는 `files`
  - `simplix.file.directories`로 규칙(디렉터리 이름과 MIME 값 목록)을 추가. 이름이 `images`나 `videos`인 규칙은 기본 규칙을 대체하고, 정확한 타입이 `image/*` 같은 범위보다 우선
  - 같은 MIME 값을 두 디렉터리에 등록하면 애플리케이션이 시작하지 않으며, 메시지에 겹친 값과 두 디렉터리 이름을 포함
  - 디렉터리를 지정하지 않은 요청은 판정한 디렉터리에 저장. `FileProcessingRequest.builder(file)`와 `FileProcessingRequest.forImage(...)`는 디렉터리를 지정하지 않음
  - 업그레이드 시 조치: 디렉터리를 지정하지 않은 영상의 저장 디렉터리가 `files`에서 `videos`로 바뀌므로, S3 인증 정보나 버킷 정책이 나열한 접두어만 허용한다면 업그레이드 전에 `videos/*`의 쓰기, 읽기, 삭제를 허용해야 함

- **저장된 파일 하나에 대한 CloudFront 서명된 쿠키 (simplix-file)**
  - `CloudFrontCookieSigner.sign(storedPath, expiresAt)`가 `https://<domain>/<storedPath>`에 대한 미리 준비된 정책(canned policy)의 쿠키 `CloudFront-Expires`, `CloudFront-Signature`, `CloudFront-Key-Pair-Id`와 URL 경로, 만료 시각을 `SignedCookies`로 반환. `supports(storedPath)`는 경로가 서명 대상 접두어 아래에 있는지 반환
  - `simplix.file.cloudfront` 아래의 설정: `domain`, `key-pair-id`, `private-key`(PKCS#8 또는 PKCS#1 PEM), `signed-prefixes`. 앞의 세 값이 모두 있을 때만 빈을 등록하고, 비공개 키를 읽을 수 없으면 시작하지 않으며 메시지에 키를 포함하지 않음
  - JDK로 서명하며 AWS SDK의 CloudFront 라이브러리를 추가하지 않음

- **직접 업로드한 객체의 Cache-Control 지정 (simplix-file)**
  - `FileStorageService.createDirectUpload(directory, originalName, mimeType, contentLength, validFor, cacheControl)`가 `Cache-Control`을 티켓의 서명에 포함. 클라이언트는 `PresignedUpload.headers()`의 `cache-control`을 그대로 전송하고, 버킷은 이 값을 객체와 함께 저장해 읽기 요청마다 반환
  - 헤더를 빼거나 다른 값을 보낸 업로드는 저장소가 거부. `null`이나 빈 값은 헤더에 서명하지 않으며, 이 인자가 없는 호출은 기존과 같이 동작
  - 인자 여섯 개 메서드의 기본 구현은 `null`이나 빈 값이면 인자 다섯 개 메서드의 티켓을 반환. 인자 다섯 개 메서드만 재정의한 `FileStorageService` 구현은 두 호출에 모두 응답하고, 그 밖의 값에는 `UNSUPPORTED_OPERATION`을 발생시킴

- **애플리케이션을 거쳐 저장하는 파일의 Cache-Control 지정 (simplix-file)**
  - `FileProcessingRequest.builder(file).cacheControl("private, no-store")`로 업로드의 `Cache-Control`을 지정하고, 스트림은 `FileStorageService.store(inputStream, originalName, mimeType, directory, cacheControl)`로 지정
  - S3 저장소는 단일 요청과 멀티파트 업로드 모두에서 이 값을 객체와 함께 저장하고, 버킷은 읽기 요청마다 이 값을 반환. 제어 문자가 포함된 값은 `IllegalArgumentException`을 발생시키고, `null`이나 빈 값이면 저장하지 않음
  - 로컬 저장소는 이 값을 무시. 레코드 `FileProcessingRequest`에 여덟 번째 구성 요소를 추가했으며, 인자 일곱 개 생성자는 기존처럼 `Cache-Control`이 없는 요청을 생성

#### 수정 사항
- **키를 사용할 수 없는 동안 토큰 요청에 503으로 응답하도록 수정 (simplix-auth)**
  - 암호화한 컬럼의 키나 로그인 키를 암호화한 키를 읽을 수 없을 때 토큰 필터, `/auth/token/issue`, `/auth/token/refresh`가 401로 응답해, 장애 중에 클라이언트가 사용자를 로그아웃시키던 문제를 수정. `EXT_SERVICE_UNAVAILABLE`과 기본 메시지로 503을 응답하고, 원인은 로그에만 기록
  - 리프레시 토큰은 새 토큰을 만든 뒤에만 폐기하므로 503 이후에도 사용할 수 있음. 기존 세션의 사용자는 토큰이 발급될 때까지 유지하고, 로그인 시도의 실패 핸들러는 호출하지 않음
  - 애플리케이션의 핸들러에서는 `UnavailableCause.of(exception)`으로 예외의 원인을 확인할 수 있음
  - 업그레이드 시 조치: 클라이언트는 503을 받으면 사용자를 로그아웃시키지 않고 토큰을 보관한 채 나중에 다시 요청해야 함

- **마지막 토큰이 만료될 때까지 로그인 키를 보관하도록 수정 (simplix-auth)**
  - `JweKeyRotationService`가 키를 생성할 때 만료 시각을 지정해, 토큰이 아직 유효한 교체된 키를 정리 과정에서 삭제할 수 있던 문제를 수정. 활성 키에는 만료 시각을 지정하지 않고, 교체된 키는 교체 시각에 리프레시 토큰 유효 시간과 `retention.buffer-seconds`를 더한 시각에 만료
  - `DatabaseJweKeyProvider.refresh()`가 가장 최근의 활성 키로 새 토큰을 암호화하고, 일시적으로 복호화할 수 없는 키는 보유한 키를 유지. `cleanupExpiredKeys()`는 활성 키를 삭제하지 않으며, 정리에 실패해도 교체는 실패하지 않음. 중간에 중단된 교체는 다음 교체에서 완료
  - 업그레이드 시 조치: `expires_at` 컬럼은 `null`을 허용하고 `initialization_marker` 컬럼은 33자를 저장할 수 있어야 함. `save`가 행을 추가하기만 하는 `JweKeyStore`는 새 메서드 `expireAt(version, expiresAt)`을 재정의해야 함. 모든 인스턴스에서 `buffer-seconds`보다 짧은 주기로 `refresh()`를 호출해야 함
  - 업그레이드하기 전에 교체된 키의 만료 시각은 바뀌지 않음
  - `rotateKey()`가 새 행의 저장이 거부된 모든 경우를 다른 인스턴스의 교체로 판단해, `expires_at`이 `null`을 허용하지 않을 때도 `null`을 반환하던 문제를 수정. 다른 인스턴스의 키가 저장소에서 확인될 때만 `null`을 반환하고, 그 밖의 이유로 거부되면 `JweKeyException`을 발생시킴

- **암호화 변환기가 모든 값을 암호화하도록 수정 (simplix-encryption)**
  - `AesEncryptionConverter`와 `AesEncryptionBytesConverter`가 값의 형식만으로 암호화 여부를 판단해, 암호문으로 판단한 평문을 암호화하지 않고 저장하던 문제를 수정. 비어 있지 않은 값을 모두 암호화. 읽는 방식은 기존과 같음
  - 업그레이드 시 조치: `EncryptionService`로 암호화한 값을 변환기에 전달하는 코드는 동작이 바뀜. 이런 값은 두 번 암호화되어 저장되고, 엔티티를 다시 읽으면 암호문이 나옴. 변환기에 평문을 전달하거나 컬럼에서 변환기를 제거해야 함

- **암호화 서비스를 생성할 수 없으면 애플리케이션이 시작되지 않도록 수정 (simplix-encryption)**
  - 키 저장소를 잠시 읽지 못하는 등의 이유로 암호화 서비스를 생성하지 못하면, Hibernate가 엔티티 매니저 팩토리를 생성할 때 `AesEncryptionConverter`나 `AesEncryptionBytesConverter`를 서비스 없이 만들어 사용하던 문제를 수정. 애플리케이션은 시작되었지만, 재시작할 때까지 그 변환기로 처리하는 모든 값이 `Encryption service not initialized`로 실패했음
  - 변환기는 첫 값을 변환할 때 애플리케이션 컨텍스트에서 서비스를 가져오며, 서비스를 생성할 수 없으면 애플리케이션이 시작되지 않음. 엔티티 매니저 팩토리가 필요한 애플리케이션의 `KeyProvider`에서도 같은 문제가 발생했으며 함께 수정
  - Spring은 `setEncryptionService`를 더 이상 호출하지 않음. 이 메서드는 직접 생성한 변환기에 서비스를 지정할 때 사용하고, 지정한 서비스가 컨텍스트의 서비스보다 우선함

- **복호화할 수 없는 값을 로그에 기록하지 않도록 수정 (simplix-encryption)**
  - `EncryptionService.decrypt`가 복호화할 수 없는 값의 앞 20자를 로그에 기록해, 컬럼에 평문이 있으면 개인정보가 로그에 남던 문제를 수정. 값 대신 키 버전과 예외 클래스 이름을 기록하며, 값에 키 버전이 없으면 `unknown`으로 기록

- **로그인 키 교체에 실패해도 저장된 키를 로그에 기록하지 않도록 수정 (simplix-auth)**
  - `JweKeyRotationService`가 저장소 예외의 메시지를 로그에 기록해, PostgreSQL과 같이 거부한 행을 메시지에 포함하는 데이터베이스에서는 그 행의 암호화된 로그인 키가 로그에 남던 문제를 수정. 교체, 정리, 초기화에 실패하면 메시지는 기록하지 않고, 예외와 원인 예외의 클래스 이름과 스택 프레임을 기록
  - `rotateKey()`가 발생시키는 예외는 기존과 같고 저장소 예외를 원인으로 포함하므로, 애플리케이션에서 이 예외를 로그에 기록하면 메시지도 기록됨

- **생성된 컨트롤러가 없는 레코드에 404로 응답하도록 수정 (`@simplix-boot/cli`)**
  - 없는 레코드의 조회, 수정 폼 조회, 수정, 삭제에 오류 코드 없이 상태 코드 200과 `type` `FAILURE`로 응답해, 클라이언트가 삭제된 레코드와 다시 시도할 수 있는 요청을 구분하지 못하던 문제를 수정. 수정 후에는 `GEN_NOT_FOUND`를 담은 `SimpliXGeneralException`을 발생시켜 상태 코드 404와 `type` `ERROR`로 응답. 생성된 웹 컨트롤러의 수정 페이지도 내부 서버 오류 대신 같은 코드로 응답
  - 자식이 있는 노드의 삭제처럼 생성된 트리 서비스가 거부한 요청은 그 예외의 오류 코드와 상태 코드로 응답. 이전에는 컨트롤러가 상태 코드 200의 실패 응답으로 변환했음
  - 엔티티 yml의 `notFoundMessageKey`는 `{key}` 형태로 예외에 담고, 예외 처리기가 요청 언어의 메시지로 변환. 따라서 `supportClasses.messages`가 필요 없음. 이 키를 읽는 내장 템플릿은 없으며, 설정에 남아 있어도 생성 결과는 같음
  - 업그레이드: 엔티티마다 `generate --force`와 `promote`를 실행. 이 요청들의 `type` `FAILURE`를 확인하던 클라이언트는 상태 코드 404나 `errorCode`를 확인하도록 변경

- **S3에서도 파일을 삭제하면 썸네일을 함께 삭제하도록 수정 (simplix-file)**
  - `S3FileStorageService.delete`가 객체만 삭제해, `getThumbnail`이 `simplix.file.thumbnail.s3-prefix` 아래에 저장한 썸네일이 이미지를 삭제한 뒤에도 버킷에 남던 문제를 수정
  - `delete`는 썸네일 접두어 아래의 크기 폴더를 한 번 나열하고, 각 폴더의 그 파일 키를 존재 여부를 확인하지 않고 한 번의 `DeleteObjects` 요청으로 삭제한 뒤 파일을 마지막에 삭제. 키 구조 `<s3-prefix>/<너비>x<높이>/<저장 경로>`는 그대로여서 업그레이드 전에 저장한 썸네일도 찾음
  - 나열이나 썸네일 삭제가 실패하면 파일을 남기고 `false`를 반환하므로, 실패한 삭제를 다시 시도하는 호출이 그때 썸네일을 삭제. 로컬 저장소도 썸네일을 먼저 삭제하고 같은 경우 `false`를 반환. 이전에는 파일 다음에 삭제하고 실패를 로그에만 남겼음
  - 두 저장소 모두 원본과 썸네일이 하나도 남지 않으면 `delete`가 `true`를 반환. 로컬 저장소는 이미 없는 파일에 `false`를 반환해, 이를 "아직 있음"으로 읽은 호출이 `exists`를 따로 확인했고 썸네일이 남은 경우를 구분하지 못하던 문제도 수정. 호출하는 쪽은 반환값만 확인하면 됨
  - `simplix.file.thumbnail.cache-enabled`가 false이면 S3도 로컬 저장소처럼 삭제할 때 썸네일을 찾지 않음
  - 업그레이드: 삭제에 버킷의 `s3:ListBucket`(시작 확인 `HeadBucket`이 이미 요구함)과 썸네일 접두어 아래의 삭제 권한이 필요. 버전 관리를 켠 버킷에서는 그 파일에 없던 크기의 키에 삭제 마커가 남음

- **애플리케이션 컨텍스트마다 자기 키로 암호화하도록 수정 (simplix-encryption)**
  - `AesEncryptionConverter`가 암호화 서비스를 static 필드에 보관해, 같은 JVM에서 마지막에 생성된 컨텍스트가 다른 모든 컨텍스트의 서비스를 바꾸던 문제를 수정. 그 뒤에 다시 사용하는 컨텍스트(캐시된 테스트 컨텍스트 등)가 다른 컨텍스트의 키로 값을 저장했고, 세 번째 컨텍스트가 생성되면 그 값을 읽지 못했음(`AEADBadTagException: Tag mismatch`)
  - 서비스를 변환기 인스턴스마다 보관하고, Hibernate는 변환기를 자기 컨텍스트에서 받아서 사용. `AesEncryptionBytesConverter`도 `setEncryptionService`로 서비스를 주입받음. 컨텍스트가 하나인 애플리케이션은 동작이 바뀌지 않음

- **SSE 응답의 첫 이벤트를 요청 스레드에서 전송하도록 수정 (simplix-stream)**
  - `connected`와 `reconnected`를 쓰기 스레드에서 전송해, 요청 스레드가 필터 체인을 빠져나오는 동안 쓰기 스레드가 응답을 커밋하던 문제를 수정. 커밋할 때 실행되는 작업을 두 스레드가 동시에 실행해 Spring Security 응답 헤더가 중복되거나 일부만 전송되었고, 연결이 Tomcat `MimeHeaders`의 `NullPointerException`으로 실패하거나, Spring Session을 사용하면 새 HTTP 세션을 두 번 저장해 `connected` 직후 스트림이 종료되었음
  - 첫 이벤트는 요청 스레드에서 전송하고 응답도 요청 스레드에서 커밋. 그동안 세션에 전송된 메시지는 첫 이벤트 뒤에 순서대로 전달. 이벤트 이름, 식별자, 페이로드는 기존과 같음
  - 응답을 시작하는 중에 실패한 연결의 세션을 타임아웃까지 유지하지 않고 바로 종료. 재연결 중이던 세션은 유예 기간 상태로 되돌림

- **파일 이름으로 저장 경로를 바꿀 수 없도록 수정 (simplix-file)**
  - 저장 이름이 원본 이름의 마지막 점 뒤 전체를 확장자로 사용해, `a.mp4/../../../../x` 같은 이름의 `/`와 `..`이 저장 경로에 포함되던 문제를 수정. 로컬 저장소는 날짜 폴더 밖에 파일을 기록했고, S3 키에는 `..` 세그먼트가 포함되었음
  - 확장자는 ASCII 영문자와 숫자 1~16자일 때만 유지. 확장자가 이 형식이 아닌 이름은 무작위 식별자만으로 저장하며, 이때 `StoredFileInfo.extension()`은 빈 값. `StoredFileInfo.extractExtension`의 반환값은 기존과 같음
  - 로컬 저장소는 기본 폴더 밖으로 이어지는 모든 경로를 `INVALID_PATH`로 거부. `store`와 썸네일 경로에도 적용하며, 캐시 폴더 밖의 썸네일을 삭제하지 않음

- **점 세그먼트가 있는 경로에 CloudFront 쿠키를 서명하지 않도록 수정 (simplix-file)**
  - `CloudFrontCookieSigner.supports`가 경로의 시작 부분만 비교하고 `sign`이 `.`과 `..`을 허용해, `videos/../static/a`를 서명 대상 경로로 판정하고 쿠키를 반환하던 문제를 수정
  - 빈 세그먼트나 `.`, `..` 세그먼트가 있는 경로에 `supports`는 `false`를 반환하고 `sign`은 `IllegalArgumentException`을 발생시킴

- **직접 업로드 티켓 하나로 객체를 한 번만 생성하도록 수정 (simplix-file)**
  - 서명된 PUT을 만료 전까지 다시 전송해, 애플리케이션이 이미 확인한 객체를 교체할 수 있던 문제를 수정. `createDirectUpload`가 `If-None-Match: *`를 서명에 포함하고 `PresignedUpload.headers()`에 `if-none-match`로 반환. 저장소는 두 번째 PUT에 상태 412로, 이 헤더가 없는 PUT에 상태 403으로 응답
  - 객체를 삭제하면 같은 티켓으로 만료 전까지 객체를 다시 생성할 수 있음
  - 업그레이드 시 조치: 티켓의 헤더를 그대로 전송하는 클라이언트는 변경할 필요가 없음. 버킷의 CORS 규칙에 허용할 요청 헤더를 나열했다면 `if-none-match`를 추가해야 함

- **요청에 지정한 디렉터리에 이미지를 저장 (simplix-file)**
  - `DefaultFileProcessingService`가 요청에 지정한 디렉터리와 관계없이 처리한 이미지를 모두 `images`에 저장하던 문제를 수정. 변환한 이미지, 크기를 조정한 이미지, 변경하지 않은 이미지 모두 다른 파일처럼 요청의 디렉터리에 저장
  - 업그레이드 시 조치: `FileProcessingRequest.of(file, "documents")`로 업로드한 이미지의 저장 디렉터리가 `images`에서 `documents`로 바뀌며, 이전에 업로드한 파일의 저장 경로는 그대로 유효함. 이미지를 계속 `images`에 저장하려면 디렉터리를 지정하지 않아야 함

- **S3 파일을 메모리에 읽지 않고 스트림으로 전송 (simplix-file)**
  - `S3FileStorageService.retrieve`가 객체 전체를 바이트 배열로 읽던 문제를 수정. 메타데이터 요청을 한 번 보내고 `S3ObjectResource`를 반환하며, 이 리소스의 스트림은 처음 읽을 때 바이트를 요청
  - 처음 읽기 전의 `skip`은 버킷에 보내는 범위 요청의 시작 위치가 되므로, `Resource`로 응답하는 HTTP `Range` 요청은 해당 범위만 읽음. 끝까지 읽기 전에 닫은 스트림은 요청을 중단
  - 없는 객체는 기존처럼 `retrieve`에서 `PATH_NOT_FOUND`로 실패
  - 업그레이드 시 조치: `retrieve`가 반환한 `Resource`에서 스트림을 여는 코드는 스트림을 닫아야 함(열려 있는 스트림은 버킷 연결을 하나 사용)

- **해싱 변환기가 로그에 값을 남기지 않고 실제 해시만 그대로 저장 (simplix-core)**
  - `HashingAttributeConverter`가 `TRACE` 로그에 해싱하는 값과 해시를 기록하지 않고 길이만 기록
  - `HashingUtils.isValidSha256Hash`와 이를 사용하는 변환기의 해시 판정이 `HashingUtils.hash`가 반환하는 형식(Base64 문자 43자 뒤에 `=` 하나)만 허용. 이 형식이 아닌 44자 평문(Base64로 표현한 33바이트 토큰, 44자 키 등)을 그대로 저장하지 않고 해싱
  - 이 형식과 정확히 같은 값은 기존처럼 그대로 저장하고, 저장된 해시로 조회해도 행을 찾음. 외부에서 받은 비밀 값은 조회 전에 직접 해싱해야 함(민감 정보 보호 문서 참고)

- **애플리케이션의 `@Scheduled` 메서드 실행 여부를 애플리케이션이 결정 (simplix-stream, simplix-cache, simplix-auth)**
  - simplix-stream, 스트림의 분산 관리 명령, 캐시 통계 수집이 애플리케이션 컨텍스트에 `@EnableScheduling`을 적용하지 않음. 이 어노테이션은 모든 빈의 `@Scheduled` 처리를 활성화하므로, 애플리케이션이 자기 작업을 끄려면 이 기능들을 꺼야 했음
  - 모듈의 작업은 애플리케이션 컨텍스트와 함께 시작하고 종료하는 모듈의 스레드에서, 기존과 같은 속성의 주기로 실행. 대상은 비활성 스트림 세션 종료, 스트림 인스턴스의 하트비트 기록과 중단된 인스턴스 검색, 관리 명령 조회와 삭제, 캐시 통계 수집, 메모리 토큰 블랙리스트의 만료 항목 삭제(기존에는 스케줄링을 활성화한 애플리케이션에서만 실행). `simplix-scheduler`는 이 작업들을 더 이상 기록하지 않음
  - 업그레이드 시 조치: 이 모듈들이 활성화한 스케줄링 때문에만 `@Scheduled` 메서드가 실행되던 애플리케이션은 직접 `@EnableScheduling`을 추가해야 함. simplix-license의 재검증과 하트비트 작업도 해당하며, 이 모듈의 문서는 이미 `@EnableScheduling`을 요구함

- **엔티티 이벤트를 엔티티가 속한 컨텍스트에 발행 (simplix-hibernate)**
  - `EntityEventPublishingListener`가 JVM 전체에서 발행기 하나(마지막에 시작한 애플리케이션 컨텍스트의 발행기)만 사용했으므로, 테스트가 캐시에 보관하는 컨텍스트처럼 JVM 하나에 컨텍스트가 여러 개 있으면 먼저 시작한 컨텍스트에서 저장한 엔티티의 이벤트가 마지막 컨텍스트에 발행되었음
  - 각 컨텍스트의 리스너 빈이 자신의 `EntityManagerFactory`에 발행기를 기록하고, 이벤트는 엔티티를 보유한 트랜잭션 세션의 컨텍스트에 발행. 빈으로 등록하지 않은 `HibernateJpaVendorAdapter`로 만든 팩토리(Hibernate가 리스너를 직접 생성)에서도 기존처럼 이벤트를 발행

- **Meta를 실행할 때마다 같은 엔티티 목록 설정을 생성 (spring-boot-starter-simplix)**
  - 컨트롤러 여러 개가 제공하는 엔티티의 `defaultSort`, `statusCounts`, `aggregates`가 핸들러 맵에서 마지막에 처리한 컨트롤러의 값으로 정해졌고, 이 순서는 시작할 때마다 달라졌음. 수정 후에는 `@Tag` 이름이 엔티티 이름과 같은 컨트롤러의 선언을 사용하고, 그 컨트롤러가 선언하지 않았으면 엔티티에도 설정이 없음
  - 이런 컨트롤러가 없으면 선언한 컨트롤러들의 공통 선언을 사용. 선언이 서로 다르면 하나를 고르지 않고 상태 409로 거부하며, 응답에 선언이 다른 컨트롤러를 표시
  - 검색 오퍼레이션에는 기존처럼 자기 컨트롤러의 설정이 들어감

- **HTTPS를 강제하는 애플리케이션이 시작되지 않던 문제 수정 (simplix-auth)**
  - `simplix.auth.security.require-https: true`에서 `NoClassDefFoundError`로 시작이 중단되던 문제를 수정. 웹 체인이 `requiresChannel` 대신 `redirectToHttps`로 리다이렉트. `requiresChannel`이 쓰는 클래스는 Spring Security 7에서 제거됨
  - 리다이렉트 동작은 그대로: HTTPS로 들어오지 않은 웹 체인의 요청을 HTTPS 주소로 리다이렉트

- **인스턴스 간 스트림 데이터 전달 (simplix-stream)**
  - `simplix.stream.distributed.broker: REDIS`와 `NATS`에서 시작되지 않던 문제를 수정. 브로커 구성을 Redis와 메시징 자동 구성 뒤에 평가하고, 브로드캐스터의 의존성 순환을 없앴으며, SSE와 WebSocket 전송이 사용 중인 브로드캐스터에 세션을 등록
  - 브로커를 두 모드 모두에 적용. 세션을 메모리에 보관하는 구성(`mode: local`)에서도 다른 인스턴스의 데이터를 수신
  - 이벤트가 발생한 인스턴스에 구독자가 없어도 이벤트를 발행
  - 브로커에 필요한 `StringRedisTemplate` 또는 NATS `Connection` 빈이 없으면 시작을 거부하고 빠진 빈을 표시
  - JPA를 자동 구성으로 쓰는 애플리케이션이 `mode: distributed`와 `persistence.enabled`에서 시작되지 않던 문제를 수정
  - 다른 인스턴스에서 받은 메시지가 전달되지 않던 문제를 수정. Redis 리스너가 채널을 직접 읽고, 메시지는 발생한 인스턴스가 직렬화한 JSON 그대로 전달되어 애플리케이션의 ObjectMapper로 다시 읽을 필요가 없음
  - Redis에 연결할 수 없어도 인스턴스가 시작되고, Redis가 응답하면 구독을 시작. Redis 발행을 메시지를 발생시킨 스레드에서 실행하지 않음

- **민감 정보 마스킹에서 식별자 보존 (simplix-core)**
  - `LogMasker`와 `@MaskSensitive(type = JSON)` 필드가 UUID를 그대로 유지. 그룹이 숫자로만 된 UUID를 전화번호로 판정해 바꾸었고, 그 결과 저장된 JSON의 식별자가 대상 레코드와 일치하지 않았음

- **세워서 찍은 사진을 바로 세워 저장하고 표시하도록 수정 (simplix-file)**
  - JPEG의 크기를 조정하거나 WebP로 변환하거나 썸네일을 생성할 때 EXIF의 `Orientation` 태그에 맞게 회전함. 이 태그가 나머지 EXIF와 함께 없어져, 크기 한도를 넘는 휴대폰 사진이 옆으로 누워 저장되고 더 작은 사진도 썸네일이 옆으로 눕던 문제를 수정
  - `ImageProcessingService`와 `ProcessedFileResult`의 크기는 화면에 표시되는 크기이고, 크기 한도도 이 크기에 적용
  - 업그레이드 시 조치: 이전에 저장한 이미지와 보관된 썸네일은 바뀌지 않음. 보관된 썸네일은 삭제하면 다시 생성되고, 크기를 조정했거나 변환한 사진은 다시 업로드해야 함

### 2026-11

#### 새로운 기능
- **코드 생성 CLI (`@simplix-boot/cli`)**
  - JPA 엔티티에서 서비스, REST 컨트롤러, DTO, 테스트를 생성하는 명령줄 도구 `simplix-boot`
  - 템플릿을 CLI에 내장하고, 프로젝트의 `.simplix/templates`에 있는 같은 상대 경로의 파일을 우선 사용
  - 생성 코드가 호출하는 애플리케이션 클래스를 `supportClasses` 설정으로 지정
  - 템플릿 렌더링에 실패하면 종료 코드 1로 종료

- **실제 전화번호 검증 (`@PhoneNumber`)**
  - 해당 국가에서 유효한 번호를 E.164로 적은 값만 허용(`+8212`, `010-1234-5678`은 거부)
  - 메시지 키는 `validation.phoneNumber`

#### 개선 사항
- **값 객체를 저장하는 JSON 컬럼**
  - simplix-hibernate가 hypersistence-utils의 JSON 컬럼 타입에 저장 형식을 유지하는 매퍼와 `Serializable`이 아닌 값도 복제하는 복제기를 지정
  - `simplix.hibernate.json-column.enabled`로 끌 수 있음
  - `@DataJpaTest` 슬라이스에도 애플리케이션과 같은 매퍼와 복제기를 적용

- **거부한 선언을 한 번에 응답**
  - `GET /dev/meta/dto`가 문서를 거부할 때 상태 409와 함께 거부한 선언을 모두 응답: `message`에 전체, `errorDetail`에 하나씩

- **템플릿 변경 시 import 유지**
  - 템플릿이 import를 삭제해도 파일에 직접 작성한 코드가 그 클래스를 사용하면 `promote`가 import를 남김

- **엔티티의 두 번째 컨트롤러 이름**
  - 엔티티와 이름이 다른 오퍼레이션 태그의 표시 이름을 SimpliX Meta가 `tags`로 제공함. `entities.<Tag>`, `entities.<Tag>._plural`, `entities.<Tag>._description`에서 읽음

- **계산 속성의 라벨**
  - 필드 없이 getter가 계산하는 속성은 getter에 `@FieldLabel`을 지정할 수 있고, SimpliX Meta가 그 라벨을 읽음

- **코드 생성 CLI의 파이프 출력**
  - 표준 출력을 읽는 프로세스가 먼저 종료해도(`simplix-boot generate Book | head`) 작업을 끝까지 수행하고 원래의 종료 코드로 종료

- **코드 생성 CLI의 릴리스 라인별 npm 태그**
  - Spring Boot 3 라인의 CLI를 `spring-boot-3x` 태그로 게시하고, `latest`는 Spring Boot 4 라인을 가리킴
  - `version` 명령과 버전 검사가 실행 중인 CLI와 같은 라인의 게시 버전만 조회

- **코드 생성 CLI의 설정 파일**
  - 프로젝트 설정 파일 이름을 `.simplix/simplix-boot.json`으로 변경
  - 이 파일이 없으면 `generator-simplix.json`을 읽고, `version --write`가 파일 이름을 새 이름으로 바꿈

#### 수정 사항
- **SimpliX Meta의 기본값이 있는 요청 매개변수**
  - 기본값을 선언한 요청 매개변수를 선택 항목으로 표시. 요청에 값이 없으면 Spring이 기본값을 사용하는데도 필수로 표시해, 문서에서 생성한 클라이언트가 항상 값을 전송해야 했음

- **컬렉션 본문의 검증**
  - 컬렉션 요소가 검증에 실패한 요청에 내부 서버 오류 대신 상태 400과 `VAL_VALIDATION_FAILED`로 응답하고, 실패한 필드마다 요소의 위치를 포함한 항목을 반환
  - 생성된 컨트롤러가 `PATCH <path>`와 `PATCH <path>/order` 본문의 모든 요소를 검증. 이전에는 검증 없이 받았음

- **Redis 캐시 모드와 분산 싱크 모드**
  - `simplix.cache.mode=redis`와 `simplix.sync.mode=DISTRIBUTED` 설정이 적용되도록 조건을 Redis 자동 구성과 메시징 자동 구성 이후에 평가

- **스트림 영속화**
  - Hibernate가 거부하던 세션·구독 갱신 쿼리가 `Instant` 값을 지정하도록 수정

- **simplix-scheduler의 ShedLock**
  - simplix-scheduler에 의존하는 애플리케이션의 클래스패스에 ShedLock 포함

- **생성된 서비스 테스트**
  - 엔티티에 감사 필드가 있을 때만 생성된 서비스 테스트가 감사 시각을 지정
  - 엔티티 yml에 감사 필드가 없어도 부모 클래스가 선언한 감사 시각을 지정

#### 빌드/의존성
- simplix-core에 libphonenumber 9.0.44 추가(`@PhoneNumber`)
- Spring Boot 4 라인은 searchable-jpa 2.1.2, Spring Boot 3 라인은 searchable-jpa 1.2.2로 변경(키워드 검색, 서버 범위 조건, 스크롤, 프로젝션, 집계 추가, 삽입 순서 정렬은 기본으로 비활성화)

### 2026-08

#### 새로운 기능
- **Excel/CSV 다국어 라벨**
  - `@ExcelColumn(name)`을 `{key}` 형태로 적으면 메시지 키로 해석
  - 열거형은 `enums.{클래스 단순명}.{상수명}` 키 → `SimpliXLabeledEnum.getLabel()` → `name()` 순으로 해석
  - 번들이 클래스패스 와일드카드로 병합된 애플리케이션을 위한 `ExcelLabelResolver` 빈
  - 번역이 없어도 파일 생성은 실패하지 않고 키가 그대로 남음

- **라이선스 검증 키 교체와 유출 키 허용 상한**
  - 검증 키를 `classpath:license-verification-keys.json` 한 자원에 여러 개 담아 서명 키 교체 시에도 이전 라이선스 유지
  - 키 이름과 공개키를 한 항목에 함께 담아 둘이 어긋나지 않음
  - 유출로 표시된 키로 서명된 토큰은 배포본이 이미 보유한 것보다 더 줄 수 없으며, 기능·수량 한도·만료·릴리스 상한 중 하나라도 높아지면 `SIGNING_KEY_COMPROMISED`로 거절
  - 아무것도 등록되지 않은 배포본은 허용 상한이 "보유한 것 없음"으로 고정
  - `VerificationKeyIdentity` 빈이 필요 없어짐

#### 개선 사항
- **CSV 셀 이스케이프**
  - 구분자·따옴표·줄바꿈을 담은 값을 따옴표로 감싸고 내부 따옴표를 중복
  - 천 단위로 구분한 숫자처럼 문자열이 아닌 값도 같은 규칙 적용
  - `=` `+` `-` `@`로 시작하는 값 앞에 작은따옴표를 붙여 스프레드시트가 수식으로 실행하지 않게 함 (`sanitizeFormulas`, 기본 켜짐)
  - `@ExcelColumn(format)`을 CSV 내보내기에서도 사용

- **논리값 표기 통일**
  - Excel이 참·거짓 셀 대신 CSV와 같은 표기(`format.booleanTrueValue` / `booleanFalseValue`)로 기록
  - 같은 목록을 Excel과 CSV로 내려받아도 불리언 값이 같은 표기로 표시됨

#### 빌드/의존성
- searchable-jpa 1.1.2
- license-sdk 1.0.8

### 2026-07

#### 새로운 기능
- **simplix-license 모듈 추가**
  - 빌드에 내장된 공개키로 서명된 라이선스 토큰 검증
  - 온라인 활성화와 폐쇄망을 위한 오프라인 활성화
  - 하트비트 갱신과 주기적 재검증
  - `@RequiresFeature` 기반 기능 게이팅, 관리자 활성화 연동
  - `QuotaCounter` 기반 수량 제한 (신규 등록만 차단)
  - 라이선스 상태별 요청 강제 필터와 최초 설치 게이트
  - JPA/파일 저장소 자동 선택, Actuator Health와 Micrometer 메트릭
  - 통합 스타터에 포함되지 않으며 개별 의존성으로 추가

- **스트림 연결 티켓**
  - `POST /api/stream/tickets`로 일회용 단기 티켓 발급
  - 헤더를 보낼 수 없는 `EventSource`가 세션 값을 쿼리 문자열에 노출하지 않고 인증
  - `simplix.stream.security.connect-ticket-validity`로 유효 시간 설정 (기본 30초)

#### 개선 사항
- **스트림 익명 세션 처리**
  - 인증되지 않은 연결의 세션 소유권 비교를 null 안전하게 변경
  - 공개 상태 페이지처럼 로그인 없이 구독하는 클라이언트가 첫 요청에서 실패하지 않음

- **OpenAPI 컴포넌트 키 검증**
  - 배열 타입처럼 OpenAPI 명세가 허용하지 않는 문자를 포함한 이름을 스키마 등록에서 제외
  - 컴포넌트 키를 검증하는 코드 생성기가 문서 전체를 읽지 못하던 문제 해소

### 2025-12

#### 새로운 기능
- **simplix-scheduler 모듈 추가**
  - Spring `@Scheduled` 메서드 실행 자동 로깅
  - AOP 기반 실행 시간 추적 및 상태 기록
  - database/in-memory 저장 전략 지원
  - ShedLock 통합으로 분산 환경 지원
  - `@SchedulerName` 어노테이션으로 커스텀 이름 지정
  - Spring `${...}` placeholder를 실제 값으로 치환하여 저장

- **@I18nTrans 중첩 모드 지원** [`799936f`](https://github.com/simplix-framework/simplix/commit/799936f)
  - `target` 속성 추가로 중첩 객체의 필드 번역 지원
  - Dot notation 경로 지원 (예: `tagGroup.nameI18n`)
  - 필드 레벨 `@JsonIncludeProperties` 어노테이션 호환
  - 직렬화 후 원본 객체 복원으로 side-effect 방지

- **정렬 가능한 트리 서비스** [`22c4864`](https://github.com/simplix-framework/simplix/commit/22c4864)
  - `SortableTreeEntity` 인터페이스 추가 (정렬 순서 변경 가능한 엔티티)
  - `SimpliXSortableTreeBaseService` 추가 (`reorderChildren()` 기본 구현)
  - 트리 유틸리티 메서드: `normalizeParentId()`, `validateNoCircularReference()`, `validateNoChildren()`
  - 트리 변환 메서드: `buildTreeFromFlatList()`, `mapToTreeDto()`

- **커스텀 로그아웃 핸들러 지원** [`9b2e2e1`](https://github.com/simplix-framework/simplix/commit/9b2e2e1)
  - `LogoutHandler` 빈 주입 지원 (감사 로깅, 토큰 블랙리스트 등)
  - `LogoutSuccessHandler` 빈 주입 지원 (커스텀 리다이렉트)
  - 토큰 컨트롤러 로그아웃 엔드포인트에서 `LogoutHandler` 호출

- **Hibernate6Module 통합** [`ef23597`](https://github.com/simplix-framework/simplix/commit/ef23597)
  - Jackson ObjectMapper에 Hibernate6Module 자동 등록
  - 지연 로딩된 엔티티의 직렬화 개선

- **Unique 검증에 Soft Delete 지원** [`dd56b31`](https://github.com/simplix-framework/simplix/commit/dd56b31)
  - `@UniqueField`, `@UniqueFields` 검증 시 Soft Delete 고려
  - 삭제된 레코드는 유니크 검증에서 제외

- **I18n 번역 설정 시스템** [`d093d92`](https://github.com/simplix-framework/simplix/commit/d093d92)
  - `SimpliXI18nConfigHolder`를 통한 중앙 집중식 설정
  - 기본 로케일 및 지원 로케일 목록 설정 가능

- **Unique 검증 어노테이션** [`9f4033d`](https://github.com/simplix-framework/simplix/commit/9f4033d)
  - `@UniqueField`: 단일 필드 유니크 검증
  - `@UniqueFields`: 복합 필드 유니크 검증
  - JPA 저장소 기반 중복 검사

#### 빌드/의존성
- **searchable-jpa 버전 업데이트** [`f22c4fe`](https://github.com/simplix-framework/simplix/commit/f22c4fe)
  - searchableJpaVersion 1.0.5로 업그레이드

---

## 관련 링크

- [릴리스와 릴리스 노트](https://github.com/simplix-framework/simplix/releases)
- [GitHub 저장소](https://github.com/simplix-framework/simplix)
- [이슈 트래커](https://github.com/simplix-framework/simplix/issues)
- [전체 커밋 이력](https://github.com/simplix-framework/simplix/commits/main)
