# simplix-stream 동작 방식

구독부터 메시지 전송까지 관여하는 구성 요소, 모듈이 등록하는 구성, 애플리케이션이 교체할 수 있는 부분을 설명합니다.

## 구독부터 메시지까지

1. 클라이언트가 연결합니다. `SessionManager`가 `StreamSession`을 생성해 `SessionRegistry`에 등록합니다. 전송 계층은 연결을 `MessageSender`(`SseStreamSession` 또는 `WebSocketStreamSession`)로 감싸 브로드캐스터에 등록합니다.
2. 클라이언트가 구독 목록을 전송합니다. 항목마다 `SubscriptionKey`가 포함된 `Subscription`으로 변환됩니다. 전송 계층은 수집기 레지스트리나 이벤트 소스 레지스트리에서 리소스 존재 여부를, `StreamAuthorizationService`에서 사용자의 구독 권한을 확인합니다.
3. `SubscriptionManager`가 현재 목록과 비교해 `SubscriptionDiff`를 적용합니다.
4. 수집기 리소스이면 `SchedulerManager`가 해당 키의 `SubscriptionScheduler`에 세션을 추가하거나 새로 생성합니다. 스케줄러는 모든 구독자를 위해 주기마다 수집기를 실행하고, 마지막 구독자가 빠지면 중지됩니다.
5. 이벤트 리소스이면 `EventStreamHandler`가 세션을 `EventSubscriberRegistry`에 기록하고 이벤트 수신을 대기합니다.
6. 수집한 데이터와 이벤트는 `StreamMessage`로 변환됩니다. `BroadcastService`가 구독 중인 각 세션의 `MessageSender`에 전달하고, `MessageSender`는 메시지를 큐에 넣은 뒤 쓰기 스레드에서 연결에 기록합니다. SSE 응답의 첫 이벤트(`connected` 또는 `reconnected`)는 예외입니다. 요청을 처리하는 스레드에서 전송하고 응답도 이 스레드에서 커밋하며, 그동안 큐에 넣은 메시지는 첫 이벤트 뒤에 순서대로 전달합니다.

## 모듈이 등록하는 구성

`SimpliXStreamAutoConfiguration`은 `simplix.stream`을 `StreamProperties`에 바인딩하며 `simplix.stream.enabled`가 `false`가 아니면 활성화됩니다.

| 구성 클래스 | 활성 조건 | 등록 대상 |
|---|---|---|
| `SimpliXStreamCoreConfiguration` | 항상 | `SessionManager`, `SubscriptionManager`, `SchedulerManager`, 스레드 풀. 로컬 모드에서는 `LocalSessionRegistry`와 `LocalBroadcaster`도 등록합니다 |
| `SimpliXStreamSecurityConfiguration` | 항상 | `StreamAuthorizationService`, `ConnectTicketService`, 모든 세션을 허용하는 `SessionValidator` |
| `SimpliXStreamSseConfiguration` | 서블릿 웹 애플리케이션 | 비동기 요청 타임아웃(`session.timeout`)과 `SseFirstEventInterceptor`. 이 인터셉터는 응답을 시작하는 중에 실패한 연결 · 재연결 요청의 세션을 해제합니다. `SseStreamController`는 컴포넌트 스캔으로 등록됩니다 |
| `SimpliXStreamWebSocketConfiguration` | `websocket.enabled`를 지정했고 Spring WebSocket이 클래스패스에 있음 | STOMP 엔드포인트와 `WebSocketStreamHandler` |
| `SimpliXStreamEventSourceConfiguration` | `event-source.enabled`를 지정함 | `SimpliXStreamEventSourceRegistry`, `EventSubscriberRegistry`, `EventStreamHandler` |
| `SimpliXStreamPersistenceConfiguration` | `persistence.enabled`를 지정했고 JPA를 사용함 | `DbSessionRegistry`, `StreamServerManager`, `StreamStatisticsService`, 저장소 |
| `SimpliXStreamDistributedConfiguration` | `mode: distributed` | 인스턴스 ID, 설정한 브로커의 브로드캐스터와 리더 선출 |
| `SimpliXStreamAdminConfiguration` | 항상 | `StreamAdminController`, `StreamHealthIndicator`, `StreamMetrics`. `admin.enabled`를 지정하면 명령 서비스와 프로세서도 등록합니다 |

## 애플리케이션이 교체할 수 있는 구성 요소

| 선언할 빈 | 용도 |
|---|---|
| `SessionValidator` | 하트비트 전송 전마다 세션 유지 여부를 판정 |
| `ResourceAuthorizer`(리소스마다 하나) | 구독 권한 결정 |
| `SessionRegistry` | 세션을 다른 위치에 보관 |
| `BroadcastService` | 메시지를 다른 방식으로 전달 |
| `ConnectTicketService` | 여러 인스턴스가 공유하는 저장소에서 티켓 발급. 기본 구현은 단일 인스턴스의 메모리에 보관합니다 |
| `AdminCommandService` | 관리 명령을 다른 방식으로 저장 |

> ℹ 티켓은 발급한 인스턴스에서만 사용할 수 있습니다. 로드 밸런서 뒤에서는 티켓 요청과 연결 요청이 같은 인스턴스에 도달해야 하며, 스티키 세션으로 보장합니다.

아래 빈은 애플리케이션에 같은 이름의 빈이 없을 때만 모듈이 등록합니다. 같은 이름으로 빈을 선언하면 모듈의 빈 대신 사용됩니다.

| 빈 이름 | 타입 | 모듈이 등록하는 빈 |
|---|---|---|
| `streamScheduledExecutor` | `ScheduledExecutorService` | `scheduler.thread-pool-size`개의 `stream-scheduler` 스레드로 구성된 풀 |
| `streamSendExecutor` | `ExecutorService` | `send.writer-threads`개의 스레드로 구성된 쓰기 풀 |
| `sessionValidationExecutor` | `ExecutorService` | `session-validator` 스레드를 필요에 따라 생성하는 캐시형 풀 |
| `streamInstanceId` | `String` | `simplix.stream.instance-id` 값 또는 생성한 UUID. 분산 모드에서 등록합니다 |
| `persistenceInstanceId` | `String` | `simplix.stream.server.instance-id` 값 또는 생성한 UUID의 앞 8자. 영속화를 활성화하면 등록합니다 |
| `streamHealthIndicator` | `HealthIndicator` | `/actuator/health/stream`의 값을 제공하는 `StreamHealthIndicator` |

## 스레드

| 풀 | 크기 | 실행 대상 |
|---|---|---|
| 스케줄러 | `scheduler.thread-pool-size`(10) | 수집기, 하트비트, 유예 시간 타이머 |
| 쓰기(`sse-writer-N`) | `send.writer-threads`. 0이면 프로세서 수(최소 4) | 큐에서 대기 중인 메시지를 연결에 기록합니다. 느린 클라이언트 하나가 다른 클라이언트를 지연시키지 않습니다 |
| 세션 검증 | 필요에 따라 증가 | `SessionValidator`. `session.validation-timeout`으로 제한합니다 |
| 정리 작업(`simplix-stream-session-N`, `simplix-stream-server-N`, `simplix-stream-admin-N`) | 각 1 | `session.cleanup-interval`마다 비활성 세션을 종료합니다. 영속화를 활성화하면 `server.heartbeat-interval`마다 인스턴스의 하트비트를 기록하고 `server.cleanup-interval`마다 중단된 인스턴스를 찾습니다. `admin.enabled`를 지정하면 `admin.polling-interval`마다 관리 명령을 조회하고 `admin.cleanup-cron`에 따라 오래된 명령을 삭제합니다 |

정리 작업은 모듈의 스레드에서 실행되며, 애플리케이션 컨텍스트와 함께 시작하고 종료합니다. 모듈은 `@Scheduled` 처리를 활성화하지 않으므로, 애플리케이션의 `@Scheduled` 메서드는 애플리케이션이 직접 스케줄링을 활성화한 경우에만 실행됩니다.

## 엔드포인트의 오류

모듈의 예외는 `SimpliXGeneralException`의 하위 클래스인 `StreamException`을 상속하므로, 스타터가 표준 오류 형식으로 응답합니다.

| 예외 | 오류 코드 |
|---|---|
| `SessionNotFoundException`, `ResourceNotFoundException` | `GEN_NOT_FOUND` |
| `SessionExpiredException` | `AUTH_SESSION_EXPIRED` |
| `AuthorizationDeniedException`(`DenialDetail` 포함) | `AUTHZ_ACCESS_DENIED` |
| `SubscriptionLimitExceededException`(`SubscriptionLimitExceededException.LimitDetail` 포함) | `BIZ_QUOTA_EXCEEDED` |
| `SchedulerException`, `BroadcastException` | `GEN_INTERNAL_SERVER_ERROR` |

## 그 밖의 공개 메서드

가이드에서는 작업에 필요한 메서드를 설명합니다. 가이드에 나온 타입은 아래 공개 메서드도 제공합니다.

| 타입 | 메서드 | 동작 |
|---|---|---|
| `SessionRegistry` | `register(session)`, `unregister(sessionId)` | 새 세션을 저장하고 세션을 제거합니다. 직접 작성하는 레지스트리는 이 인터페이스의 모든 메서드를 구현합니다 |
| `SessionRegistry` | `findById(sessionId)`, `findByUserId(userId)`, `findAll()`, `countByUserId(userId)` | 세션 하나, 사용자의 세션 목록, 전체 세션을 조회하고 사용자의 세션 수를 반환합니다 |
| `SessionRegistry`, `BroadcastService` | `isAvailable()`, `initialize()`, `shutdown()` | 해당 구성 요소를 사용할 수 있는지 반환하고, 필요한 자원을 준비하고 해제합니다 |
| `BroadcastService` | `sendToSession(sessionId, message)` | 세션 하나에 메시지를 전송하고 전달 여부를 반환합니다 |
| `ConnectTicketService` | `redeem(ticket)` | 티켓을 발급 대상 사용자로 교환합니다. 티켓은 한 번만 사용할 수 있으며, 알 수 없는 티켓, 이미 사용한 티켓, 만료된 티켓에는 빈 `Optional`을 반환합니다 |
| `AdminCommandService` | `queueCommand(command)`, `queueTerminateSession(sessionId)`, `queueStopScheduler(subscriptionKey)`, `queueTriggerScheduler(subscriptionKey)` | 대상을 보유한 인스턴스가 처리하도록 명령을 저장합니다 |
| `AdminCommandService` | `getCommand(commandId)`, `getCommandsForTarget(targetId)`, `getPendingCommands()`, `isEnabled()` | 명령 하나, 대상의 최근 명령, 아직 처리하지 않은 명령을 조회하고 명령 저장 기능의 사용 여부를 반환합니다 |
| `MessageSender` | `isActive()` | 전송기의 연결이 유지되고 있는지 반환합니다 |
| `SubscriptionKey` | `fromString(keyString)`, `toKeyString()` | 리소스 이름, `:`, 매개변수 해시로 구성된 문자열에서 키를 만들고, 키를 같은 형식의 문자열로 반환합니다 |
| `Subscription` | `getIntervalMs()` | 구독의 주기를 밀리초 단위로 반환합니다 |
| `SessionManager` | `getSession(sessionId)`, `findSession(sessionId)`, `getSessionForUser(sessionId, userId)` | 세션 ID로 세션을 반환합니다. `findSession`은 `Optional`로 반환하고, `getSessionForUser`는 세션이 해당 사용자의 세션인지도 검사합니다 |
| `SessionManager` | `getSessionsByUser(userId)`, `getAllSessions()`, `getSessionCount()` | 사용자의 세션 목록, 전체 세션, 세션 수를 반환합니다 |
| `SessionManager` | `terminateSession(sessionId)` | 세션을 즉시 종료하고 세션이 보유했던 구독 키를 반환합니다 |
| `SessionManager` | `createSession(userId, transportType)`, `markDisconnected(sessionId)`, `restoreSession(sessionId, userId)`, `isRestorationSupported()`, `touch(sessionId)`, `setOnSessionTerminated(callback)` | 전송 계층이 호출하는 메서드입니다. 세션을 열고, 연결이 끊긴 세션의 유예 시간을 시작하고, 다른 인스턴스가 보유했던 세션을 복원하고, 세션 종료 콜백을 등록합니다 |
| `StreamSession` | `touch()`, `markDisconnected()`, `markReconnected()`, `markTerminated()`, `addSubscription(key)`, `removeSubscription(key)`, `clearSubscriptions()` | 세션의 상태와 구독을 변경합니다. 연결 상태가 바뀔 때 모듈이 호출합니다 |
| `StreamSession` | `addMetadata(key, value)`, `getMetadata(key)`, `addTransientMetadata(key, value)`, `getTransientMetadata(key)` | 세션에 값을 보관합니다. 메타데이터는 영속화할 때 세션과 함께 저장하고, 임시 메타데이터는 인스턴스의 메모리에만 보관합니다 |
| `StreamMessage` | `subscriptionRemoved(key, reason)`, `sessionTerminated(reason)`, `serialize(objectMapper)` | 구독 해제 메시지와 세션 종료 메시지를 만들고, 메시지를 JSON으로 반환합니다 |
| `SimpliXStreamDataCollectorRegistry`, `SimpliXStreamEventSourceRegistry` | `register(collector)`, `register(source)` | 빈이 아닌 수집기나 이벤트 소스를 추가합니다. 해당 타입의 빈은 시작할 때 등록됩니다 |
| `StreamAuthorizationService` | `registerAuthorizer(authorizer)` | 빈이 아닌 `ResourceAuthorizer`를 추가합니다 |
| `SubscriptionKey`, `Subscription`, `StreamSession` | `getParamsHash()`, `getRequestedAt()`, `getDisconnectedAt()` | 키의 매개변수 해시, 구독을 요청한 시각, 세션의 연결이 끊긴 시각을 반환합니다 |
| `CommandResponse` | `getErrorMessage()` | 관리 명령이 실패한 사유를 반환합니다 |
| `SimpliXStreamDataCollectorRegistry` | `getCollector(resource)`, `findCollector(resource)`, `hasCollector(resource)` | 리소스 이름의 수집기, `Optional`로 감싼 수집기, 등록 여부를 반환합니다 |
| `SimpliXStreamDataCollectorRegistry` | `getRegisteredResources()`, `getCollectors()`, `unregister(resource)` | 등록된 리소스 이름 목록과 수집기 목록을 반환합니다. `unregister`는 리소스의 수집기를 제거하고 제거한 수집기 또는 `null`을 반환합니다 |
| `SimpliXStreamEventSourceRegistry` | `findByResource(resource)`, `findByEventType(eventType)`, `hasEventSource(resource)`, `hasEventSourceForEventType(eventType)` | 리소스 이름이나 이벤트 타입의 이벤트 소스를 조회하고 등록 여부를 반환합니다 |
| `SimpliXStreamEventSourceRegistry` | `getRegisteredResources()`, `getRegisteredEventTypes()`, `getEventSources()`, `unregister(resource)` | 등록된 리소스 이름, 이벤트 타입, 이벤트 소스 목록을 반환합니다. `unregister`는 리소스의 이벤트 소스를 제거하고 제거한 이벤트 소스 또는 `null`을 반환합니다 |
| `SubscriptionManager` | `updateSubscriptions(sessionId, subscriptions)`, `clearSubscriptions(sessionId)` | 세션의 구독 목록을 교체하고 `SubscriptionUpdateResult`를 반환합니다. `clearSubscriptions`는 세션의 구독을 모두 해제합니다. 구독 엔드포인트가 `updateSubscriptions`를 호출합니다 |
| `SubscriptionManager` | `setOnSubscriptionAdded(callback)`, `setOnSubscriptionRemoved(callback)`, `getActualInterval(key, requested)` | 구독 추가와 구독 해제에 모듈이 사용하는 콜백을 등록하고, 구독이 실제로 실행되는 주기를 반환합니다 |
| `StreamStatisticsService` | `getStats`, `getSessionStatsByState`, `getTopResources`, `getServerStats`, `getSessions`, `getSessionDetails`, `getSubscriptionsByResource` | 관리 API의 전역 엔드포인트가 반환하는 수치와 목록을 반환합니다. 코드에서 같은 값을 읽으려면 이 서비스를 주입하세요 |
| `SchedulerManager` | `getScheduler`, `getAllSchedulers`, `getSchedulerCount`, `getLocalSubscribers`, `getLocalSubscriberCount`, `isLeader`, `isDistributedMode` | 실행 중인 수집 작업, 현재 인스턴스의 구독자, 실행 모드를 조회합니다 |
| `SchedulerManager` | `triggerNow`, `stopScheduler`, `forceStopScheduler` | 수집 작업을 즉시 실행하거나 중지합니다. 관리 API가 호출합니다 |
| `SchedulerManager` | `addSubscriber`, `removeSubscriber`, `asSubscriberLookup` | 구독이 바뀔 때 모듈이 호출하는 메서드입니다 |
| `SubscriptionScheduler` | `getSubscribers`, `getSubscriberCount`, `hasSubscribers`, `getIntervalMs`, `isActive`, `getExecutionCount`, `getSuccessCount`, `getErrorCount`, `getConsecutiveErrors`, `getLastSuccessAt`, `getLastError` | 해당 수집 작업의 구독자, 주기, 상태, 카운터, 마지막 성공 시각, 마지막 오류를 반환합니다. 관리 API가 보고하는 값입니다 |
| `SubscriptionScheduler` | `addSubscriber`, `removeSubscriber`, `recordSuccess`, `recordError`, `setScheduledFuture` | 수집 작업을 실행하는 동안 모듈이 호출하는 메서드입니다 |
| `StreamServerManager` | `getActiveServers`, `getServer`, `getActiveServerCount`, `isRunning` | 데이터베이스에 등록된 인스턴스와 매니저의 실행 여부를 조회합니다 |
| `StreamServerManager` | `registerInstance`, `unregisterInstance`, `updateStats`, `handleDeadServer`, `setOnDeadServerDetected` | 시작, 종료, 하트비트 기록, 중단된 인스턴스 감지 시점에 모듈이 호출하는 메서드입니다 |

## 관련 문서

- [다중 인스턴스 실행](ko/stream/running-several-instances.md)
- [설정 레퍼런스](ko/stream/configuration-reference.md)
- [문제 해결](ko/stream/troubleshooting.md)
