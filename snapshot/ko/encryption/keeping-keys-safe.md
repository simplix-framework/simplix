# 키 안전하게 운영하기

키 생성 방법, 환경별 보관 위치, 운영 중 확인할 항목, 키 노출이 의심될 때의 조치를 설명합니다.

## 키 생성

```bash
openssl rand -base64 32
```

키는 Base64로 인코딩한 무작위 32바이트입니다. 위와 같이 암호학적 난수 생성기로 만드세요. 단어나 문장, 웹 페이지에서 생성한 값은 키로 사용하지 않으며, 키 하나는 한 환경에서만 사용합니다.

## 키 보관 위치

| 환경 | 프로바이더 | 키 보관 |
|---|---|---|
| 개발, 테스트 | `simple` | 내장 개발용 문자열 또는 로컬 설정의 `static-key` |
| 스테이징, 설정으로 시크릿을 관리하는 운영 환경 | `configurable` | 키 버전마다 환경 변수 또는 시크릿 하나. 저장소에는 넣지 않습니다 |
| 시크릿 관리자가 없는 서버 | `managed` | `key-store-path` 아래의 파일. 프로바이더가 애플리케이션 사용자만 읽을 수 있게 생성합니다(디렉터리 `rwx------`, 파일 `rw-------`). `master-key`와 `salt`는 환경 변수로 전달합니다 |
| Vault를 사용하는 운영 환경 | `vault` | Vault. 애플리케이션 전용 토큰 또는 역할로 TLS를 사용해 접근합니다 |
| 전용 키 저장소를 사용하는 다중 인스턴스 환경 | `rotating` | 키만 보관하고 애플리케이션의 역할만 읽을 수 있는 S3 버킷. 개발 환경에서는 디렉터리 |

`simple` 프로바이더는 시작할 때 `SimpleKeyProvider initialized - DO NOT USE IN PRODUCTION`을 로그에 기록합니다. 운영 로그에 이 줄이 있으면 배포 실패로 처리하세요.

## 운영 중 확인 항목

```java
Map<String, Object> statistics = keyProvider.getKeyStatistics();
```

```text
{activeKeys=1, autoRotation=false, cachedKeys=2, currentVersion=v2, deprecatedKeys=1,
 deprecatedVersions=[v1], lastRotation=never, nextRotation=unknown,
 provider=ConfigurableKeyProvider, rotationDays=90, rotationEnabled=false, totalConfiguredKeys=2}
```

- `KeyProvider.getKeyStatistics()`는 프로바이더, 현재 버전, 교체 상태를 반환하며 프로바이더마다 항목이 추가됩니다. 관리자 화면이나 예약 점검에서 조회하고, `currentVersion`이 배포한 버전과 다르면 알림을 보내세요.
- 키 교체는 `Key rotated: <old> -> <new> (reason: <reason>, provider: <name>)` 형식으로 로그에 기록됩니다.
- 복호화할 수 없는 값은 해당 키 버전을 더 이상 사용할 수 없다는 뜻입니다. 행에서 사용 중인 버전은 모두 유지하고, 키를 제거하기 전에 사용 중인 버전을 집계하세요([키 교체](ko/encryption/rotating-keys.md)).

### rotating 프로바이더의 이벤트

rotating 프로바이더는 조치가 필요한 상황을 `KeyEvent`로 보고합니다. 이벤트는 경고 로그로 기록되고 애플리케이션에도 발행되므로, `@EventListener` 메서드에서 받을 수 있습니다. `type()`은 `KeyEvent.Type`의 상수 중 하나입니다. 이벤트에는 키 값이 들어 있지 않습니다.

| `type()` | 발생 조건 | `purpose` 외의 내용 | 조치 |
|---|---|---|---|
| `STORE_UNAVAILABLE` | 용도에서 사용할 키가 없는 상태가 `unavailable-notice-after`(기본값 60초) 동안 계속되었습니다. 장애마다 한 번만 발생합니다. `allow-missing`에 지정한 키만 없는 상태는 장애로 처리하지 않으며, 이후 다른 오류가 발생하면 그때부터 시간을 새로 계산합니다 | `reason` | 키 저장소를 복구하세요. 복구할 때까지 키가 필요한 요청은 실패합니다 |
| `KEY_MISSING` | 행에 기록된 버전의 키가 키 저장소에 없습니다. 시작할 때와 유지 관리 작업을 실행할 때마다 확인합니다. 기록에 사용할 키가 없으면 행의 사용 여부와 관계없이 유지 관리 작업을 실행할 때와 그 키 때문에 시작이 거부될 때 발생합니다 | `version`. 행에 기록된 값이 버전이 아니면 `invalid`입니다. 유지 관리 작업에서 현재 키가 없으면 `reason`이 `current`입니다. `forced`는 `allow-missing`에 지정한 버전으로 시작할 때만 `true`입니다 | 키를 복원하세요. `reason`이 `current`이면 복원하기 전에 인스턴스를 재시작하거나 새로 배포하지 말고, 키도 교체하지 마세요. 절차는 [사용할 수 있는 키가 없을 때](#사용할-수-있는-키가-없을-때)에서 설명합니다 |
| `JOB_FAILED` | 변환이나 삭제가 오류로 끝났거나 처리하지 못한 행이 있습니다 | `job`은 `conversion` 또는 `deletion`입니다. `reason`은 실패한 행의 코드, 예외의 클래스 이름, 저장된 규칙이 설정과 다른 키를 나타내는 `data-rule` 중 하나입니다. 키 하나에 대한 이벤트이면 `version`이 있습니다 | 해당 실행의 로그를 확인하고 행이나 설정을 바로잡으세요 |
| `KEY_REPLACED` | 유실된 키 없이 시작하면서 새 키를 생성했습니다 | `version`은 새 키의 버전이고, `forced`는 `true`입니다 | 감사 기록으로 남기세요 |
| `KEY_DELETED` | 사용하는 행이 없는 키를 삭제했습니다 | `version` | 감사 기록으로 남기세요 |

```java
@Component
@RequiredArgsConstructor
public class KeyEventListener {

    private final KeyNotices keyNotices;

    @EventListener
    public void on(KeyEvent event) {
        switch (event.type()) {
            case STORE_UNAVAILABLE, KEY_MISSING, JOB_FAILED -> keyNotices.send(event);
            case KEY_REPLACED, KEY_DELETED -> keyNotices.record(event);
        }
    }
}
```

`KeyNotices`는 이벤트를 전송하거나 저장하는 애플리케이션 빈이라고 가정합니다. `@Async` 등을 사용해 별도 스레드에서 처리하세요. 리스너는 키 저장소를 조회하는 스레드나 시작 또는 작업을 실행하는 스레드에서 호출됩니다. 리스너 때문에 조회가 지연되면 보유한 키의 유효 시간이 지나 사용할 수 없게 됩니다. 시작하는 동안 리스너에서 예외가 발생하면 시작이 중단되고, 그 밖의 시점에는 로그에만 기록됩니다. 키가 없어 시작이 거부될 때는 리스너의 예외를 로그에만 기록하고 나머지 이벤트도 발행합니다. 시작이 중단된 원인으로는 거부 메시지가 표시됩니다. 행에 기록된 버전 중 키가 없는 버전을 모두 `allow-missing`에 지정했다면 이벤트를 발행한 뒤 시작을 계속하므로, 이 이벤트나 `KEY_REPLACED` 이벤트를 처리하는 리스너에서 예외가 발생하면 나중에 거부될 시작이라도 그 예외로 중단됩니다.

키가 없어 시작이 거부될 때는 먼저 `KEY_MISSING` 이벤트를 발행합니다. 모든 용도를 대상으로, 키가 없다고 확인한 버전마다 한 번씩 발행합니다. 먼저 행에 기록된 버전을 확인하고, 그 버전 때문에 시작이 거부되지 않으면 기록에 사용할 키를 확인합니다. `allow-missing`에 지정한 직전 버전을 사용하는 행이 없으면, 예외 메시지에 그 버전이 표시되더라도 이벤트는 발행하지 않습니다. 어떤 키가 없는지 알 수 없으면 이벤트를 전혀 발행하지 않습니다. 키는 모두 있고 버전 기록만 유실되었을 때, 키 저장소를 읽을 수 없을 때, 설정이 잘못되었을 때가 해당합니다. 생성되는 동안 암호화를 실행하는 빈에서 시작이 중단될 때도 발행하지 않습니다. 그 시점에는 `@EventListener` 메서드에서 아직 이벤트를 받을 수 없습니다. 이벤트를 발행하지 않는 경우의 원인은 모두 예외 메시지에 표시됩니다.

키를 교체할 때는 이벤트가 발생하지 않습니다. 교체 메서드는 결과를 반환하거나 예외를 발생시키므로, 호출하는 작업에서 로그를 기록하세요.

## 사용할 수 있는 키가 없을 때

rotating 프로바이더를 사용하는 인스턴스는 용도별 버전 기록을 30초마다 조회합니다. 마지막 조회에 실패했거나, 마지막으로 성공한 조회에서 `reference-time`(기본값 35초)이 지났거나, 기록에 사용할 키가 인스턴스의 메모리와 저장소에 모두 없으면 그 용도의 키를 제공하지 않습니다. 조회에 실패하면 다른 인스턴스가 더 새로운 키로 전환했는지 확인할 수 없고, 잘못된 키로 기록한 값은 나중에 읽지 못할 수 있기 때문입니다.

이 상태에서 암호화한 컬럼을 읽거나 기록하면 `KeyUnavailableException`이 발생합니다. 암호화한 컬럼을 사용하지 않는 요청은 계속 처리합니다. 인스턴스는 `retry-interval`(기본값 10초)마다 다시 조회하고, 조회에 성공하면 키를 다시 제공합니다. 재시작할 필요는 없습니다.

```text
⚠ The keys of purpose 'encryption' are unavailable: the last poll of the key store failed
✔ The keys of purpose 'encryption' are available again
```

현재 키를 이미 읽은 인스턴스는 저장소에서 그 키가 유실된 뒤에도 계속 사용하므로 요청이 실패하지 않습니다. 이때 키는 실행 중인 인스턴스의 메모리에만 있으며, 재시작한 인스턴스는 키를 다시 읽을 수 없습니다. 다음 유지 관리 작업은 사유가 `current`인 `KEY_MISSING` 이벤트로 유실을 보고하고, 데이터와 키를 변경하지 않습니다.

1. 인스턴스를 재시작하거나 새로 배포하지 말고, 키도 교체하지 마세요. 유실된 키가 실행 중인 인스턴스의 메모리에만 남아 있을 수 있습니다.
2. 키를 복원하세요. 호출할 메서드와, 실행 중인 인스턴스와 별도로 실행하는 명령은 [키 복원](#키-복원)에서 설명합니다. 저장소에 키의 값이 남아 있지 않으면, 더 최근의 키와 버전 기록을 덮어쓰지 않도록 버킷이나 디렉터리의 백업에서 유실된 키만 복사하세요(`v1`이면 버킷에서는 태그 `data-rule`을 포함한 객체 `keys/encryption/v1`, 디렉터리에서는 `keys/encryption`의 파일 `v1`과 `v1.data-rule`). 인스턴스는 다음 조회부터 복원한 키를 사용하며, 추가 조치는 필요하지 않습니다.
3. 두 방법으로 모두 키를 복원할 수 없을 때만 용도의 키를 한 번 교체하세요([키 교체](ko/encryption/rotating-keys.md#즉시-교체)). 그 뒤에는 유지 관리 작업에서 데이터를 모두 변환할 때까지 인스턴스를 재시작하거나 키를 다시 교체하지 마세요. `next("encryption", "v1")`처럼 유실된 버전을 두 번째 인자로 지정하면, 키를 다시 교체하려고 할 때 `next`가 거부합니다.

키를 교체한 뒤에는 새 값을 저장소에 있는 키로 기록합니다. 인스턴스는 현재 키와 직전 키만 보관하므로, 키를 다시 교체하면 유실된 키가 메모리에서도 삭제됩니다. 보고서의 `state`가 `ENDED`이고 `error`가 없으며 `remaining`이 비어 있으면 데이터를 모두 변환한 것입니다. 전환 시각 전에 실행한 작업도 `remaining`이 비어 있지만 `state`가 `NOT_STARTED`이므로, 변환이 끝난 것으로 판단하면 안 됩니다. 규칙이 `keep`인 용도의 행은 변환하지 않으므로, 유실된 키로 만든 데이터는 인스턴스를 재시작하거나 키를 다시 교체하면 더 이상 사용할 수 없습니다.

키가 없어 실패한 요청에는 클라이언트가 나중에 다시 요청할 수 있도록 503으로 응답하세요. 예외의 오류 코드는 503에 해당하지만, 변환기에서 발생한 예외는 Hibernate와 Spring Data가 다른 예외로 감싸므로 스타터의 예외 핸들러는 500으로 응답합니다. 다음 핸들러는 감싼 예외 안에서 원인을 찾습니다.

```java
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
public class UnavailableKeyHandler {

    private final SimpliXExceptionHandler<SimpliXApiResponse<Object>> exceptionHandler;

    // Spring looks for the exception in the cause chain too, where Hibernate and Spring Data leave it
    @ExceptionHandler(KeyUnavailableException.class)
    public SimpliXApiResponse<Object> handle(KeyUnavailableException e, HttpServletRequest request) {
        // Without a message the default one is sent: that of the exception names the key purpose
        return exceptionHandler.handleSimpliXGeneralException(
            new SimpliXGeneralException(ErrorCode.EXT_SERVICE_UNAVAILABLE, null, e, null), request);
    }
}
```

```json
{
  "type" : "ERROR",
  "message" : "External service unavailable",
  "timestamp" : "<time with zone>",
  "errorCode" : "EXT_SERVICE_UNAVAILABLE"
}
```

응답에는 키의 용도와 버전을 넣지 마세요. 두 정보는 예외 메시지에 있으며 로그에만 기록해야 합니다.

[simplix-auth](ko/auth/issuing-and-refreshing-tokens.md)를 사용하는 애플리케이션에서는 코드에서 처리하는 예외의 원인을 `UnavailableCause.of(exception)`으로 확인할 수 있습니다. 이 메서드는 원인 중에서 오류 코드가 `EXT_SERVICE_UNAVAILABLE`인 첫 번째 예외를 반환합니다.

## 키 노출이 의심될 때

1. 새 키 버전을 추가해 현재 버전으로 지정합니다. 이후 새 값은 이 버전으로 기록됩니다([키 교체](ko/encryption/rotating-keys.md) 1단계). `managed`와 `vault` 프로바이더에서는 `keyProvider.rotateKey()`가 이 작업을 수행합니다. `configurable` 프로바이더는 키를 설정에서 읽으므로 현재 버전을 그대로 반환합니다.
2. 노출된 버전으로 암호화된 행을 다시 암호화합니다(2단계).
3. 노출된 버전을 사용하는 행이 없어지면 설정, 키 저장소 또는 Vault에서 해당 버전을 제거합니다(3단계).
4. 키가 노출된 경로를 확인합니다. 백업처럼 재암호화 전에 복사된 데이터는 노출된 버전의 키를 확보한 사람이 계속 읽을 수 있습니다.

rotating 프로바이더에서는 예약 작업이 대부분을 처리합니다.

1. [키 교체](ko/encryption/rotating-keys.md)의 방법으로 키를 즉시 교체합니다. `switch-delay`(기본값 60초)가 지나면 모든 인스턴스가 새 키로 기록합니다. 교체에 실패하면 `next`를 다시 호출하세요. 현재 버전이 여전히 노출된 버전이면 그 키를 계속 사용하고 있는 것입니다. 사유가 `CHANGED_BY_ANOTHER`일 때도 확인해야 합니다.
2. 다음 유지 관리 작업에서 데이터를 변환합니다. `state`가 `ENDED`이고 `error`가 없으며 `remaining`이 비어 있는 보고서가 나올 때까지 확인하세요.
3. 노출된 키는 전환한 뒤 `deletion-delay`(기본값 24시간)가 지나고 처음 실행하는 작업에서 삭제합니다. 삭제한 키의 값은 `recovery` 기간 동안, S3에서는 버킷이 최신이 아닌 객체 버전을 보관하는 동안 복원할 수 있습니다.
4. 노출된 키로 계속 읽을 수 있는 데이터를 확인합니다. 규칙이 `keep`인 용도의 데이터는 변환하지 않으므로 이전 키를 계속 사용합니다. 변환하기 전에 만든 데이터베이스 백업도 마찬가지입니다.
5. 버킷의 자격 증명이 노출되었다면 자격 증명을 교체하고, 모든 용도의 키를 교체하세요. 그 자격 증명으로 모든 키를 읽을 수 있었기 때문입니다.

> ⚠ 용도 `encryption`의 키가 노출되었고 simplix-auth의 키 교체 모드를 사용한다면, 프로바이더와 관계없이 로그인 키도 교체해야 합니다. 노출된 키와 `jwe_keys`의 사본을 확보한 사람은 로그인 키를 복호화해 토큰을 읽고 유효한 토큰을 만들 수 있습니다. 변환 작업은 같은 로그인 키를 새로 암호화할 뿐입니다. simplix-auth의 [키 교체](ko/auth/rotating-keys.md#암호화-키가-노출된-뒤의-조치)에서 설명하는 방법으로 로그인 키를 교체하세요. 모든 사용자는 다시 로그인해야 합니다.

## 키 복원

삭제한 키는 저장소에 값이 남아 있는 동안 복원할 수 있습니다. 디렉터리에서는 `recovery` 기간(기본값 30일)까지, S3에서는 수명 주기 규칙으로 최신이 아닌 객체 버전이 제거되기 전까지입니다. 키를 삭제하기 전에 만든 데이터베이스 백업을 복원할 때 이 키가 필요합니다.

| `KeyRestore` 호출 | 동작 | 가능한 조건 |
|---|---|---|
| `restore(purpose, version)` | 삭제한 키를 같은 버전으로 다시 저장합니다 | 키가 저장소에 없고, 저장소에 그 값이 남아 있습니다 |
| `restoreRecord(purpose)` | 버전 기록을 다시 저장합니다. 읽을 수 있는 이전 기록 중 가장 최근 기록을 사용하고, 이전 기록이 없으면 가장 높은 버전의 키를 현재 키로 지정합니다 | 버전 기록이 없거나 읽을 수 없고, 저장소에 이전 기록이나 키가 있습니다 |

```java
keyRestore.restore("encryption", "v2");
```

- 실행 중인 인스턴스는 다음 조회부터 복원한 키를 사용합니다. 재시작할 필요는 없습니다.
- 복원하는 중에 중단되었다면 같은 호출을 다시 실행하세요. 끝나지 않은 부분을 마저 처리합니다.
- 복원한 키의 경과 시간은 복원한 시각부터 계산합니다. 현재 키를 복원했다면 기간에 따른 다음 교체는 `rotation-age`가 모두 지난 뒤에 실행됩니다. 그보다 빨리 교체해야 하면 즉시 교체하세요.
- 사용하는 행이 없는 키는 다음 유지 관리 작업에서 다시 삭제합니다. 다음 작업이 실행되기 전에 행도 복원하세요.

복원할 수 없으면 아무것도 변경하지 않고 `KeyRestoreException`을 발생시킵니다. 사유는 `reason()`으로 확인합니다.

| 사유 | 의미 |
|---|---|
| `KEY_EXISTS` | 같은 버전의 키가 이미 있으며, 삭제한 키와 다른 키입니다 |
| `RECORD_EXISTS` | 버전 기록이 있고 정상적으로 읽을 수 있습니다 |
| `NOTHING_RETAINED` | 저장소에 키의 값이 남아 있지 않거나, 이전 버전 기록과 키가 모두 없습니다 |
| `VALUES_DIFFER` | 이 버전으로 삭제한 키가 여러 개이고 값이 서로 다릅니다 |
| `CHANGED_BY_ANOTHER` | 다른 프로세스가 같은 시각에 버전 기록을 저장했습니다 |

애플리케이션이 시작되지 않으면 이 메서드를 호출할 수 없습니다. 다음 클래스는 애플리케이션을 시작하지 않고 같은 설정을 읽습니다. 애플리케이션에 접속할 수 없을 때 키를 즉시 교체하는 데도 사용합니다. 장애가 발생하기 전에 배포한 jar에 들어 있어야 하므로 미리 추가하세요.

```java
/** Reads the configuration of the application without starting it: no database, no web server, no other bean. */
public class KeyCommand {

    // rotate <purpose> <current version>, restore <purpose> <version>, or restore <purpose> for the version record
    public static void main(String[] args) throws Exception {
        SpringApplication command = new SpringApplication(KeyCommand.class);
        command.setWebApplicationType(WebApplicationType.NONE);
        try (ConfigurableApplicationContext context = command.run()) {
            Rotating settings = KeyStores.settings(context.getEnvironment());
            KeyStore store = KeyStores.create(settings);
            try {
                if (args[0].equals("rotate")) {
                    KeyRotation rotation = KeyRotation.create(settings, store);
                    System.out.println(rotation.rotate(rotation.next(args[1], args[2])));
                } else if (args.length == 2) {
                    KeyRestore.create(settings, store).restoreRecord(args[1]);
                } else {
                    KeyRestore.create(settings, store).restore(args[1], args[2]);
                }
            } finally {
                if (store instanceof AutoCloseable closeable) {
                    closeable.close();
                }
            }
        }
    }
}
```

```bash
# Restore the key v2 of the purpose encryption
java -Dloader.main=com.example.library.KeyCommand -cp library.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher restore encryption v2

# Restore the version record of the purpose encryption
java -Dloader.main=com.example.library.KeyCommand -cp library.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher restore encryption

# Rotate the key of the purpose encryption, whose current version is v2
java -Dloader.main=com.example.library.KeyCommand -cp library.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher rotate encryption v2
```

이 명령에는 애플리케이션의 설정과 키 저장소에 접근할 권한이 필요합니다. 키 저장소가 디렉터리, S3 버킷, S3 호환 서버 중 어느 것이어도 됩니다. 디렉터리를 사용하면 그 디렉터리가 있는 서버에서 실행하고, 버킷을 사용하면 버킷의 자격 증명을 지정해 실행하세요. 키를 교체하면 전환 시각이 포함된 버전 기록을 출력합니다. 실행 중인 인스턴스가 이 기록에 따라 새 키로 전환하고, 유지 관리 작업에서 데이터를 변환합니다. 같은 명령을 두 번 실행하면 두 번째는 `UNEXPECTED_VERSION`으로 거부되므로 키는 한 번만 교체됩니다.

## 유실된 키 없이 시작

행에 기록된 버전의 키가 저장소에 없거나 기록에 사용할 키가 없으면 애플리케이션이 시작되지 않습니다. 메시지에는 버전, 행의 수, 그 키 없이 시작하는 설정이 표시됩니다.

```text
Rows name key versions that the key store does not hold. Restore a key that was deleted within the recovery time (KeyRestore.restore). Otherwise bring the bucket or directory of the key store back that holds it. When neither is possible, start without the key: the data made with it stays unreadable. For that, set what is named with it, several separated by commas:
  purpose 'encryption' version v1 (1 rows, setting simplix.encryption.rotating.allow-missing=encryption:v1)
```

키를 삭제한 지 복원할 수 있는 기간이 지나지 않았으면 키를 복원하세요. 복원할 수 없으면 그 키가 있는 버킷이나 디렉터리를 복구하세요. 두 방법이 모두 불가능할 때만 메시지에 표시된 설정으로 애플리케이션을 시작하세요.

```bash
java -jar library.jar --simplix.encryption.rotating.allow-missing=encryption:v1
```

- 유실된 키로 만든 데이터는 계속 읽을 수 없습니다. 변환기는 이 데이터를 빈 값으로 읽고, `EncryptionService.decrypt`는 `KeyDeclaredMissingException`을 발생시키며, 유지 관리 작업은 해당 행을 실패한 행이나 남은 행으로 보고합니다.
- 유실된 키가 현재 키이면 시작할 때 새 키를 생성하고 `KEY_REPLACED` 이벤트를 발행합니다. 다른 인스턴스가 메모리에 있는 유실된 키로 계속 기록하고 있을 수 있으므로, 전환 시각까지(기본값 60초) 기다린 뒤 시작을 마칩니다. 기다리는 동안 애플리케이션을 종료하면 전환 시각이 되어야 종료됩니다.
- 시작하는 인스턴스에서는 전환 시각을 기다리는 동안 유실된 키 때문에 `STORE_UNAVAILABLE` 이벤트가 발생하지 않습니다. 이 설정 없이 실행 중이고 유실된 키를 보유하지 않은 다른 인스턴스에서는 전환 시각 전에 발생할 수 있습니다.
- 저장소 전체가 유실되었다면 행에 기록된 모든 버전을 `encryption:v1,encryption:v2`처럼 쉼표로 구분해 지정하세요. 메시지에는 용도 하나의 설정만 표시되고, 그 설정으로 시작하면 다음 용도에서 다시 거부됩니다. `encryption:v1,encryption:v2,email-hash:v1`처럼 모든 용도의 값을 설정 하나에 모으세요. 행에서 사용한 키가 없는 용도에는 새 환경과 같이 첫 키를 생성합니다.
- `@DynamicUpdate`가 없는 엔티티를 다시 저장하면 암호문을 빈 값으로 덮어씁니다. 이후에 키를 찾아도 값을 되돌릴 수 없습니다. [컬럼 암호화](ko/encryption/encrypting-columns.md)를 참고하세요. simplix-license의 `LicenseRegistration` 엔티티는 모든 컬럼을 기록합니다.
- simplix-auth의 로그인 키는 용도 `encryption`의 키로 암호화해 저장합니다. 이 키 없이 시작하면 로그인 키를 읽을 수 없어 토큰을 발급하지 못합니다. `JweKeyRotationService.rotateKey()`를 한 번 호출해 로그인 키를 새로 생성하세요. 모든 사용자는 다시 로그인해야 합니다.
- 키를 복원했거나 그 키를 사용하는 행이 없어지면 설정을 제거하세요.

`invalid`로 보고된 행에는 버전 위치에 다른 값이 있습니다. 이런 행이 있을 때 시작하는 설정은 없습니다. 행을 바로잡거나 `KeyUsage`의 집계 조건을 수정하세요.

## 배포 전 점검

- 운영 프로파일에서 `simple` 프로바이더를 사용하지 않습니다.
- 키, 마스터 키, salt가 저장소나 이미지에 포함되어 있지 않습니다.
- 저장된 행에서 사용 중인 키 버전이 모두 설정되어 있습니다.
- rotating 프로바이더를 사용한다면 버킷에 버전 관리, 기본 암호화, 수명 주기 규칙이 설정되어 있고, SimpliX 모듈의 테이블을 포함해 암호화하거나 해싱한 모든 컬럼에 `KeyUsage`가 있으며, 두 작업이 예약되어 있고, 이벤트를 받을 담당자가 지정되어 있고, jar에 `KeyCommand` 같은 운영 명령이 들어 있습니다.
- Vault 연결에 TLS를 사용합니다.
- 키 교체 담당자가 지정되어 있고, 운영 환경 밖에서 절차를 미리 수행해 보았습니다.

## 관련 문서

- [키 프로바이더 선택](ko/encryption/choosing-a-key-provider.md)
- [키 교체](ko/encryption/rotating-keys.md)
- [문제 해결](ko/encryption/troubleshooting.md)
