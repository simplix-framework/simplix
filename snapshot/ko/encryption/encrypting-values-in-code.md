# 코드에서 값 암호화

`EncryptionService`는 JPA 변환기를 거치지 않는 값을 암호화하고 복호화합니다. 파일 이름, 다른 모듈이 저장하는 토큰, 큐로 전송하는 값에 사용합니다.

```java
EncryptionService.EncryptedData encrypted = encryptionService.encrypt("ursula@example.com");
encrypted.getData();        // v2:<iv>:<ciphertext>
encrypted.getKeyVersion();  // v2

encryptionService.decrypt(encrypted.getData());       // ursula@example.com
encryptionService.isEncrypted(encrypted.getData());   // true
encryptionService.isEncrypted("ursula@example.com");  // false
encryptionService.getKeyVersion(encrypted.getData()); // v2

// decrypts with the key the value names and encrypts with the current key
EncryptionService.EncryptedData renewed = encryptionService.reencrypt(encrypted.getData());
```

## 암호화된 값의 형식

암호화된 값은 콜론으로 구분한 문자열이며, 키 버전, IV, 암호문으로 구성됩니다. IV와 암호문은 Base64로 인코딩합니다. 알고리즘은 256비트 키, 12바이트 IV, 128비트 인증 태그를 사용하는 AES GCM 모드이므로, 변조된 값은 복호화에 실패합니다. 호출마다 새 IV를 생성하므로 같은 문자열을 두 번 암호화하면 서로 다른 값이 만들어집니다.

## 컬럼

| 변환기 | 속성 타입 | 용도 |
|---|---|---|
| `AesEncryptionConverter` | `String` | 개인정보와 일반 문자열 |
| `AesEncryptionBytesConverter` | `byte[]` | 메모리에서 지워야 하는 비밀 값. 작업이 끝나면 `AesEncryptionBytesConverter.erase(bytes)`를 호출합니다 |

`AesEncryptionConverter`와 `AesEncryptionBytesConverter`는 같은 컬럼 형식을 사용하므로, 데이터를 변경하지 않고 속성의 변환기를 바꿀 수 있습니다. 기록할 때는 속성에 있는 값을 형식과 관계없이 암호화하므로, 코드에서 암호화한 값은 변환기가 없는 컬럼에 저장하세요. 읽을 때는 암호화 형식이 아닌 값을 그대로 반환하므로, 마이그레이션하는 동안 테이블에 기존 평문 행이 남아 있어도 됩니다.

## 값을 암호화하거나 복호화할 수 없는 경우

| 예외 | 발생 조건 |
|---|---|
| `EncryptionService.EncryptionException` | 암호화에 실패했습니다 |
| `EncryptionService.DecryptionException` | 값이 변경되었거나, 값에 기록된 버전의 키가 프로바이더에 없습니다 |
| `KeyUnavailableException` | rotating 프로바이더가 지금은 키를 제공할 수 없습니다. 값에는 문제가 없으며, 키 저장소를 다시 읽을 수 있게 되면 같은 호출이 성공합니다. 오류 코드는 `EXT_SERVICE_UNAVAILABLE`, 상태 코드는 503입니다 |
| `KeyDeclaredMissingException` | 값을 암호화한 키가 유실되어 그 키 없이 애플리케이션을 시작했습니다. 변환기에서는 이 예외가 발생하지 않으며, 이런 값을 빈 문자열이나 빈 배열로 읽습니다 |

`KeyUnavailableException`이 발생한 요청에 응답하는 방법과 유실된 키에 대한 조치는 [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md)에서 설명합니다.

## 관련 문서

- [키 교체](ko/encryption/rotating-keys.md)
- [키 안전하게 운영하기](ko/encryption/keeping-keys-safe.md)
- [민감한 데이터 보호](ko/core/protecting-sensitive-data.md)
