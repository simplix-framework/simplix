# Changelog

The notable changes of SimpliX. An entry that links a GitHub commit shows the change in detail there.

---

## Recent changes

### 2026-12

#### New features
- **Encryption keys that are replaced while the application runs (simplix-encryption)**
  - `simplix.encryption.provider: rotating` keeps the keys in an S3 bucket or a directory (`simplix.encryption.rotating.store`), in any profile. The start makes the first key, every instance polls the store, and all instances write with a new key from the same moment on
  - Keys belong to a purpose with a rule: `convert` moves the data to the new key and deletes the old one, `keep` leaves the data with the key it was made with. The purpose `encryption` exists by default
  - `KeyRotation` replaces a key by its age or at once, and `KeyMaintenance` converts the data and deletes unused keys. The application calls both from its own jobs and registers a `KeyUsage` for the data of each key
  - `KeyedHasher` computes an HMAC-SHA256 with the key of a purpose, for a column rows are searched by
  - `KeyRestore` brings back a deleted key or a lost version record. The application does not start when rows name a key the store lacks; `simplix.encryption.rotating.allow-missing` starts it without a key that is lost for good
  - `KeyEvent` reports an unavailable store, missing, replaced and deleted keys, and failed jobs. A start that is refused for a missing key reports it first. While no key is available, encrypting and decrypting fails with a `KeyUnavailableException`, whose error code stands for 503
  - `KeyProvider.current()` returns the current key and its version in one call. A provider of your own needs no change

- **PostgreSQL as the stream broker (simplix-stream)**
  - `simplix.stream.distributed.broker: POSTGRES` passes stream data between instances with `LISTEN`/`NOTIFY` on the application's `DataSource`, and elects the collecting instance with advisory locks; no other server is needed
  - Each instance listens on one connection of the pool and listens again every 5 seconds after that connection is lost; a `DataSource` that is not PostgreSQL refuses to start
  - An instance that listens again after it could not closes its SSE sessions, so its clients connect again and read the data they did not receive; the first start closes none
  - A message `NOTIFY` cannot carry (8000 bytes or more) is delivered on the raising instance only and logged as an error
  - `simplix.stream.distributed.postgres.channel` names the channel

- **S3 storage signed with credentials kept outside the settings (simplix-file)**
  - `simplix.file.storage.s3.credentials` chooses `static` (default: `access-key` and `secret-key`, as before) or `chain` (the AWS SDK default credentials chain, such as an ECS task role)
  - Under `chain` only the bucket is required, and a key set as well leaves the store not configured
  - A `StorageConfigurationSource` that returns no `credentials` value leaves the store not configured instead of failing

- **Storage directory decided by the MIME type (simplix-file)**
  - `FileDirectoryResolver` (bean `fileDirectoryResolver`) returns the directory of a MIME type: `image/*` goes to `images`, `video/*` to `videos`, anything else and an upload without a type to `files`
  - `simplix.file.directories` adds rules (directory name to MIME values). A rule named `images` or `videos` replaces the built-in one, and an exact type wins over a range such as `image/*`
  - The application does not start when a MIME value is listed under two directories; the message names the value and both directories
  - A request that names no directory is stored in the resolved directory. `FileProcessingRequest.builder(file)` and `FileProcessingRequest.forImage(...)` no longer name one
  - Upgrading: a video stored without a directory now goes to `videos` instead of `files`. Where the S3 credentials or the bucket policy allow listed prefixes only, allow `videos/*` for writing, reading and deleting before the upgrade

- **CloudFront signed cookies for one stored file (simplix-file)**
  - `CloudFrontCookieSigner.sign(storedPath, expiresAt)` returns the `CloudFront-Expires`, `CloudFront-Signature` and `CloudFront-Key-Pair-Id` cookies of a canned policy for `https://<domain>/<storedPath>`, with the URL path and the expiry, as a `SignedCookies`; `supports(storedPath)` tells whether the path lies under a signed prefix
  - Settings under `simplix.file.cloudfront`: `domain`, `key-pair-id`, `private-key` (PKCS#8 or PKCS#1 PEM) and `signed-prefixes`. The bean is registered only when the first three have a value, and a private key that cannot be read stops the start without the key appearing in the message
  - Signed with the JDK; no CloudFront library of the AWS SDK is added

- **Cache-Control of a directly uploaded object (simplix-file)**
  - `FileStorageService.createDirectUpload(directory, originalName, mimeType, contentLength, validFor, cacheControl)` signs the `Cache-Control` into the ticket; the client sends it as `cache-control` from `PresignedUpload.headers()`, and the bucket stores it with the object and returns it on every read
  - An upload without the header, or with another value, is refused by the store. `null` or a blank value signs no such header, and the call without the argument behaves as before
  - The default of the six-argument method issues the ticket of the five-argument method for a `null` or blank value, so a `FileStorageService` of your own that overrides the five-argument method answers both; any other value throws `UNSUPPORTED_OPERATION`

- **Cache-Control of a file stored through the application (simplix-file)**
  - `FileProcessingRequest.builder(file).cacheControl("private, no-store")` names the `Cache-Control` of an upload, and `FileStorageService.store(inputStream, originalName, mimeType, directory, cacheControl)` takes it for a stream
  - The S3 store keeps the value with the object, for a single request and a multipart upload alike, and the bucket returns it on every read. A value with a control character throws `IllegalArgumentException`; `null` or a blank value stores none
  - The local store ignores the value. The record `FileProcessingRequest` has an eighth component, and its seven-argument constructor still builds a request without a `Cache-Control`

#### Fixes
- **A token request is answered with 503 while a key is unavailable (simplix-auth)**
  - The token filter, `/auth/token/issue` and `/auth/token/refresh` answered 401 when the key of an encrypted column or of a login key could not be read, so clients signed their users out during an outage. They now answer 503 with `EXT_SERVICE_UNAVAILABLE` and the default message; the reason is in the log only
  - The refresh token is revoked only after the new tokens were made, so it stays usable after a 503. A session that exists keeps its user until tokens were issued, and the failure handler of a login attempt is not called
  - `UnavailableCause.of(exception)` finds such a cause in an exception, for a handler of the application
  - Upgrading: a client keeps its tokens after a 503 and repeats the request later, instead of signing the user out

- **A login key stays until its last token has expired (simplix-auth)**
  - `JweKeyRotationService` set the expiry of a key when it was created, so a cleanup could delete a replaced key whose tokens were still valid. The active key now has no expiry, and a replaced one expires the refresh token lifetime plus `retention.buffer-seconds` after its replacement
  - `DatabaseJweKeyProvider.refresh()` uses the newest active key for new tokens and keeps the keys it holds when one cannot be decrypted at the moment. `cleanupExpiredKeys()` never deletes the active key, a failed cleanup no longer fails the rotation, and a rotation that was cut off is completed by the next one
  - Upgrading: the column `expires_at` has to accept `null`, and the column `initialization_marker` has to hold 33 characters. A `JweKeyStore` whose `save` only inserts overrides the new method `expireAt(version, expiresAt)`. Call `refresh()` on every instance more often than `buffer-seconds`
  - A key that was replaced before the upgrade keeps the expiry it has
  - `rotateKey()` took every refusal of the new row for the rotation of another instance and returned `null`, also when `expires_at` did not accept `null`. It now returns `null` only when the store shows the key of the other instance, and throws a `JweKeyException` for any other refusal

- **The encryption converters encrypt every value (simplix-encryption)**
  - `AesEncryptionConverter` and `AesEncryptionBytesConverter` judged by the look of a value whether it was encrypted already, and stored it unencrypted when they took it for ciphertext. They now encrypt every value that is not empty. Reading is unchanged
  - Upgrading: this changes the behaviour for code that hands a converter a value it has encrypted with `EncryptionService`. Such a value is now stored encrypted twice, and the entity holds the ciphertext after a read. Give the converter the plain value, or remove the converter from the column

- **The application does not start when the encryption service cannot be created (simplix-encryption)**
  - Hibernate creates `AesEncryptionConverter` and `AesEncryptionBytesConverter` while the entity manager factory is built, and the encryption service was created with them. When that failed, for example because the key store could not be read for a moment, Hibernate went on with a converter that had no service. The application started, and every value of that converter failed with `Encryption service not initialized` until a restart
  - A converter now asks the application context for the service with the first value it converts, so a service that cannot be created stops the start. A `KeyProvider` of the application that needs the entity manager factory led to the same state and now works
  - Spring no longer calls `setEncryptionService`. The method stays for a converter created by hand, and the service it is given takes precedence

- **The log shows nothing of a value that cannot be decrypted (simplix-encryption)**
  - `EncryptionService.decrypt` logged the first 20 characters of such a value, which is personal data when the column holds plain text. The log line now names the key version, or `unknown` when the value has none, and the class of the exception

- **The log of a failed login key rotation holds no stored key (simplix-auth)**
  - `JweKeyRotationService` logged the message of an exception of the store. A database can quote the refused row in it, as PostgreSQL does, and this row holds the encrypted login keys. The log lines of a failed rotation, cleanup or initialization now name the classes of the exception and its causes with their stack frames, without a message
  - The exception `rotateKey()` throws is unchanged and still has the exception of the store as its cause, so an application that logs it logs the message too

- **A generated controller answers a missing record with 404 (`@simplix-boot/cli`)**
  - The read, the edit form, the update and the delete of a record that does not exist were answered with status 200 and `type` `FAILURE`, without a code, so a client could not tell a record that is gone from a request it may repeat. They now throw `SimpliXGeneralException` with `GEN_NOT_FOUND`, which is answered with status 404 and `type` `ERROR`. The edit page of a generated web controller answers the same instead of an internal server error
  - A refusal of a generated tree service, such as the delete of a node that has children, reaches the exception handler with its own code and status. The controller turned it into a failure with status 200
  - `notFoundMessageKey` of the entity yml is thrown as `{key}`, which the exception handler reads in the language of the request, so it no longer needs `supportClasses.messages`; no built-in template reads that key now, and a configuration that still sets it generates as before
  - Upgrading: run `generate --force` and `promote` for each entity. A client that read `type` `FAILURE` of these requests reads the status 404 or `errorCode` instead

- **Deleting a file deletes its thumbnails in S3 too (simplix-file)**
  - `S3FileStorageService.delete` removed the object alone, so every thumbnail `getThumbnail` had stored under `simplix.file.thumbnail.s3-prefix` stayed in the bucket after its image was deleted
  - `delete` lists the size folders under the thumbnail prefix once, deletes the file's key in every folder in one `DeleteObjects` request without asking whether it exists, and deletes the file last. The key layout `<s3-prefix>/<width>x<height>/<stored path>` is unchanged, so thumbnails stored before the upgrade are found
  - When the listing or a thumbnail fails, the file is kept and `delete` answers `false`, so a caller that retries a failed delete removes the thumbnails on its next attempt. The local store removes the thumbnails first and answers `false` in the same case; it removed them after the file and only logged a failure
  - `delete` answers `true` when nothing of the file is left, the original and its thumbnails, in both stores: the local store answered `false` for a file already gone, so a caller that read that as "still there" asked `exists` as well, and one whose thumbnails were left over could not tell. A caller can rely on the answer alone
  - While `simplix.file.thumbnail.cache-enabled` is false, S3 looks for no thumbnail on a delete, as the local store does
  - Upgrading: deleting needs `s3:ListBucket` on the bucket, which the start check `HeadBucket` already needs, and the right to delete under the thumbnail prefix. On a bucket with versioning, a size the file never had leaves a delete marker

- **Each application context encrypts with its own key (simplix-encryption)**
  - `AesEncryptionConverter` kept the encryption service in a static field, so the context created last replaced the service of every other context in the same JVM. A context reused after it, such as a cached test context, wrote values with the other context's key and could not read them back once a third context was created (`AEADBadTagException: Tag mismatch`)
  - The service is held per converter instance, which Hibernate takes from the context it belongs to. `AesEncryptionBytesConverter` takes the service the same way through `setEncryptionService`. An application with one context behaves as before

- **The first event of an SSE response is written by the request thread (simplix-stream)**
  - `connected` and `reconnected` were written by a writer thread, which committed the response while the thread that handled the request was still leaving the filter chain. Both threads then ran what a commit triggers: Spring Security's response headers were written twice or only in part, a connect could fail with a `NullPointerException` in Tomcat's `MimeHeaders`, and with Spring Session the new HTTP session was saved twice, which ended the stream right after `connected`
  - The request thread now writes the first event and commits the response; what is sent to the session meanwhile follows it in order. Event names, identifiers and payloads are unchanged
  - A connect that fails while its response is started no longer keeps its session until the timeout: the session is terminated, and a session that was being reconnected returns to its grace period

- **A file name cannot change the stored path (simplix-file)**
  - The stored name took everything after the last dot of the original name as its extension, so a name such as `a.mp4/../../../../x` put `/` and `..` into the stored path: the local store wrote outside the dated folder, and the S3 key held `..` segments
  - The extension is kept only when it is 1 to 16 ASCII letters and digits. A name with any other extension is stored under the random identifier alone, and `StoredFileInfo.extension()` is empty for it. `StoredFileInfo.extractExtension` returns what it did
  - The local store refuses every path that leads outside its base folder with `INVALID_PATH`, now also in `store` and for a thumbnail path, and no longer deletes a thumbnail outside the cache folder

- **CloudFront cookies are not signed for a path with dot segments (simplix-file)**
  - `CloudFrontCookieSigner.supports` compared only the start of the path, and `sign` accepted `.` and `..`, so `videos/../static/a` counted as a signed path and received cookies
  - `supports` returns `false` and `sign` throws `IllegalArgumentException` for a path with an empty, `.` or `..` segment

- **A direct upload ticket creates its object only once (simplix-file)**
  - A presigned PUT could be sent again until it expired and replaced the object the application had already checked. `createDirectUpload` now signs `If-None-Match: *` and returns it in `PresignedUpload.headers()` as `if-none-match`; the store answers a second PUT with status 412, and a PUT without the header with status 403
  - After the object is deleted, the same ticket creates it again until it expires
  - Upgrading: a client that sends the headers of the ticket as they are needs no change. Where the CORS rule of the bucket lists the allowed request headers, add `if-none-match`

- **An image is stored in the directory the request names (simplix-file)**
  - `DefaultFileProcessingService` stored every processed image under `images`, whatever directory the request named. The directory of the request is now used for images as for other files, for the converted, the resized and the unchanged image alike
  - Upgrading: an image uploaded with `FileProcessingRequest.of(file, "documents")` is now stored under `documents`, not `images`. Stored paths of earlier uploads stay valid. Leave the directory out to keep images under `images`

- **An S3 file is streamed, not read into memory (simplix-file)**
  - `S3FileStorageService.retrieve` read the whole object into a byte array. It now sends one metadata request and returns an `S3ObjectResource`, whose stream requests the bytes on the first read
  - A `skip` before the first read becomes a range request to the bucket, so an HTTP `Range` request answered from the `Resource` reads only that range. A stream closed before the end ends its request
  - A missing object still fails in `retrieve` with `PATH_NOT_FOUND`
  - Upgrading: code that takes a stream from the `Resource` of `retrieve` has to close it; an open stream holds a connection to the bucket

- **Hashing converter: no value in the log, and only a real hash passed through (simplix-core)**
  - `HashingAttributeConverter` no longer writes the value it hashes, or the hash, to its `TRACE` log; it logs their lengths only
  - `HashingUtils.isValidSha256Hash`, and with it the converter's check for a value that is already hashed, accepts only the shape `HashingUtils.hash` returns: 43 Base64 characters and one `=`. A plain value of 44 characters without that shape, such as a 33-byte token in Base64 or a 44-character key, is now hashed instead of being stored as it is
  - A value that has exactly that shape is still stored as given, and a query given a stored hash still finds its row: hash a secret received from outside before the lookup (see Protecting sensitive data)

- **The application decides whether its `@Scheduled` methods run (simplix-stream, simplix-cache, simplix-auth)**
  - simplix-stream, its distributed admin commands and the cache metrics no longer put `@EnableScheduling` on the application context. That annotation turns on `@Scheduled` processing for every bean, so an application could keep its own jobs off only by turning these features off
  - The jobs of the modules run on threads of their own, started and stopped with the application context, at the intervals of the same properties: the end of inactive stream sessions, the heartbeat of a stream instance and the search for dead instances, the polling and deletion of admin commands, the cache metrics, and the purge of the in-memory token blacklist, which until now ran only in an application that enabled scheduling. `simplix-scheduler` no longer records these jobs
  - Upgrading: an application whose `@Scheduled` methods ran only because one of these modules enabled scheduling adds `@EnableScheduling` itself. This includes the re-verification and heartbeat jobs of simplix-license, whose documents already ask for it

- **Entity events reach the context of their entity (simplix-hibernate)**
  - `EntityEventPublishingListener` kept one publisher for the whole JVM, the one of the application context started last, so with several contexts in one JVM (a test suite's cached contexts) an entity saved in an earlier context published into the last one
  - Each context's listener bean now records its publisher under its `EntityManagerFactory`, and an event goes to the context whose transactional session holds the entity. A factory built with a `HibernateJpaVendorAdapter` that is not a bean, whose listener Hibernate creates itself, keeps publishing

- **The same entity list settings on every Meta run (spring-boot-starter-simplix)**
  - The `defaultSort`, `statusCounts` and `aggregates` of an entity served by more than one controller came from whichever controller the handler map met last, an order that changes between starts. They now come from the controller whose `@Tag` is named after the entity, and the entity has none when that controller declares none
  - Without such a controller, the entity takes the declaration the declaring controllers share; controllers that declare different ones are refused (status 409) and named, instead of one being picked
  - The search operations still carry their own controller's settings

- **An application that requires HTTPS starts (simplix-auth)**
  - `simplix.auth.security.require-https: true` no longer stops the start with `NoClassDefFoundError`: the web chain redirects with `redirectToHttps` in place of `requiresChannel`, whose classes Spring Security 7 removed
  - The redirect is unchanged: a request of the web chain that did not arrive over HTTPS is sent to the HTTPS address

- **Stream data that crosses instances (simplix-stream)**
  - `simplix.stream.distributed.broker: REDIS` and `NATS` start: the broker configuration is ordered after the Redis and messaging auto-configuration, the dependency cycle of the broadcaster is gone, and the SSE and WebSocket transports register a session with the broadcaster in use
  - The broker applies in both modes, so sessions kept in memory (`mode: local`) receive the data of the other instances
  - An event is published when the instance it was raised on has no subscriber
  - A broker without its `StringRedisTemplate` or NATS `Connection` bean refuses to start and names the bean
  - `mode: distributed` with `persistence.enabled` starts in an application whose JPA is auto-configured
  - A message received from another instance is delivered: the Redis listener reads the channel itself, and a message crosses instances as the JSON the raising instance serialized, which no longer has to be read back with the application's object mapper
  - An instance starts while Redis cannot be reached and subscribes once it answers; publishing to Redis no longer runs on the thread that raised the message

- **Identifiers kept by the sensitive-data mask (simplix-core)**
  - `LogMasker`, and with it a field marked `@MaskSensitive(type = JSON)`, leaves a UUID as it is. A UUID whose groups are digits only was read as a phone number and changed, so a stored JSON no longer named its record

- **A photo taken upright is stored and shown upright (simplix-file)**
  - A JPEG that is resized, converted to WebP or made into a thumbnail is turned by its EXIF tag `Orientation`. The tag was dropped with the rest of the EXIF, so a phone photo over the size limit was stored lying on its side, and the thumbnail of a smaller one lay on its side too
  - `ImageProcessingService` and `ProcessedFileResult` state the size a photo is shown at, and the size limits apply to it
  - Upgrading: an image stored before stays as it is, and so does a thumbnail that was kept. Delete a kept thumbnail to have it made again; upload a photo that was resized or converted again

### 2026-11

#### New features
- **Code generation CLI (`@simplix-boot/cli`)**
  - `simplix-boot`, a command line tool that generates services, REST controllers, DTOs and tests from JPA entities
  - Templates ship with the CLI, and a file of the same relative path under the project's `.simplix/templates` is used first
  - Application classes that generated code calls are named with the `supportClasses` setting
  - A template that fails to render ends the command with exit code 1

- **A phone number that exists (`@PhoneNumber`)**
  - Refuses a value that is not a valid number of its country written as E.164, such as `+8212` or `010-1234-5678`
  - The message key is `validation.phoneNumber`

#### Improvements
- **JSON columns that hold value objects**
  - simplix-hibernate hands the JSON column type of hypersistence-utils a mapper that keeps the stored form and a copy that works for values that are not `Serializable`
  - `simplix.hibernate.json-column.enabled` switches it off
  - A `@DataJpaTest` slice applies the mapper and the copy as the application does

- **Every refused declaration in one answer**
  - `GET /dev/meta/dto` answers a refused document with status 409 and every refused declaration, in `message` and one by one in `errorDetail`

- **Imports kept across a template change**
  - `promote` keeps an import a template dropped while code written into the file still names the class

- **A name for a second controller over an entity**
  - SimpliX Meta publishes the display name of an operation tag that is not named after an entity (`tags`), read from `entities.<Tag>`, `entities.<Tag>._plural` and `entities.<Tag>._description`

- **Labels of computed properties**
  - `@FieldLabel` can sit on a getter, for a property no field holds, and SimpliX Meta reads the label from there

- **Piped output of the code generation CLI**
  - When the reader of the output ends first (`simplix-boot generate Book | head`), the command finishes its work and keeps its exit code

- **An npm tag per release line for the code generation CLI**
  - The CLI of the Spring Boot 3 line is published under the `spring-boot-3x` tag, and `latest` names the Spring Boot 4 line
  - The `version` command and the version check look up published versions of the running CLI's own line only

- **Configuration file of the code generation CLI**
  - The project configuration is `.simplix/simplix-boot.json`
  - A `generator-simplix.json` is read while that file is absent, and `version --write` renames it

#### Fixes
- **Request parameters with a default value in SimpliX Meta**
  - A request parameter that declares a default value is reported as optional, as Spring fills it from the default when a request leaves it out. It was reported as required, so a client generated from the document had to send it

- **Validation of collection bodies**
  - A request whose collection element fails validation is answered with status 400 and `VAL_VALIDATION_FAILED`, one entry per failing field with the position of its element, instead of an internal server error
  - A generated controller validates every element of the bodies of `PATCH <path>` and `PATCH <path>/order`, which were accepted unchecked

- **Redis cache mode and distributed sync mode**
  - `simplix.cache.mode=redis` and `simplix.sync.mode=DISTRIBUTED` take effect; their conditions are evaluated after the Redis and messaging auto-configurations

- **Stream persistence**
  - The update queries of sessions and subscriptions assign an `Instant`, which Hibernate refused

- **ShedLock with simplix-scheduler**
  - ShedLock is on the classpath of an application that depends on simplix-scheduler

- **Generated service tests**
  - A generated service test sets audit timestamps only when the entity has them
  - Audit timestamps a parent class declares are set when the entity yml does not list them

#### Build and dependencies
- libphonenumber 9.0.44 in simplix-core, for `@PhoneNumber`
- searchable-jpa 2.1.2 on the Spring Boot 4 line and 1.2.2 on the Spring Boot 3 line, which add keyword search, server scope, scrolling, projections and aggregates, and leave ordered inserts off by default

### 2026-08

#### New features
- **Localised labels for Excel and CSV**
  - `@ExcelColumn(name)` written as `{key}` is read as a message key
  - An enum is resolved through the key `enums.{simple class name}.{constant}`, then `SimpliXLabeledEnum.getLabel()`, then `name()`
  - An `ExcelLabelResolver` bean for applications whose bundles are merged by a classpath wildcard
  - A missing translation does not fail the file: the key is written as it is

- **Rotation of license verification keys and a ceiling for compromised keys**
  - Several verification keys in the one resource `classpath:license-verification-keys.json`, so earlier licenses stay valid when the signing key changes
  - A key name and its public key sit in one entry, so the two cannot drift apart
  - A token signed with a key marked as compromised cannot grant more than the installation already holds: a higher feature set, quota, expiry or release ceiling is refused with `SIGNING_KEY_COMPROMISED`
  - An installation with nothing registered has the ceiling fixed at "holds nothing"
  - The `VerificationKeyIdentity` bean is no longer needed

#### Improvements
- **CSV cell escaping**
  - A value that contains a separator, a quote or a line break is quoted, and quotes inside it are doubled
  - Values that are not strings, such as numbers with a thousands separator, follow the same rule
  - A value that starts with `=` `+` `-` `@` gets a leading apostrophe so that a spreadsheet does not run it as a formula (`sanitizeFormulas`, on by default)
  - `@ExcelColumn(format)` is applied to CSV export too

- **One notation for boolean values**
  - Excel writes the same notation as CSV (`format.booleanTrueValue` / `booleanFalseValue`) instead of true and false cells
  - The same list downloaded in both formats reads the same

#### Build and dependencies
- searchable-jpa 1.1.2
- license-sdk 1.0.8

### 2026-07

#### New features
- **The simplix-license module**
  - Verifies license tokens signed with the public key built into the application
  - Online activation, and offline activation for closed networks
  - Heartbeat renewal and periodic re-verification
  - Feature gating with `@RequiresFeature`, linked to administrator activation
  - Quota limits with `QuotaCounter` (only new registrations are blocked)
  - A request filter that enforces the license state, and a first-install gate
  - JPA or file storage chosen automatically, an Actuator health indicator and Micrometer metrics
  - Not part of the starter: added as its own dependency

- **Stream connection tickets**
  - `POST /api/stream/tickets` issues a short-lived single-use ticket
  - An `EventSource`, which cannot send headers, authenticates without putting a session value in the query string
  - `simplix.stream.security.connect-ticket-validity` sets the validity (30 seconds by default)

#### Improvements
- **Anonymous stream sessions**
  - The session ownership comparison of an unauthenticated connection is null-safe
  - A client that subscribes without a login, such as a public status page, no longer fails on its first request

- **Validation of OpenAPI component keys**
  - A name with characters the OpenAPI specification does not allow, such as an array type, is left out of schema registration
  - Code generators that validate component keys can read the whole document again

### 2025-12

#### New features
- **The simplix-scheduler module**
  - Records every run of a Spring `@Scheduled` method
  - Tracks duration and status through AOP
  - Stores records in a database or in memory
  - Works across instances through ShedLock
  - `@SchedulerName` gives a method a name of its own
  - Spring `${...}` placeholders are stored with their resolved values

- **Nested mode of @I18nTrans** [`799936f`](https://github.com/simplix-framework/simplix/commit/799936f)
  - The `target` attribute translates a field of a nested object
  - Dot notation paths (for example `tagGroup.nameI18n`)
  - Works with a field-level `@JsonIncludeProperties`
  - The original object is restored after serialisation, so there is no side effect

- **Sortable tree service** [`22c4864`](https://github.com/simplix-framework/simplix/commit/22c4864)
  - The `SortableTreeEntity` interface for entities whose order can change
  - `SimpliXSortableTreeBaseService` with a default `reorderChildren()`
  - Tree utilities: `normalizeParentId()`, `validateNoCircularReference()`, `validateNoChildren()`
  - Tree conversion: `buildTreeFromFlatList()`, `mapToTreeDto()`

- **Custom logout handlers** [`9b2e2e1`](https://github.com/simplix-framework/simplix/commit/9b2e2e1)
  - A `LogoutHandler` bean is called on logout (audit logging, token blacklist)
  - A `LogoutSuccessHandler` bean replaces the default redirect
  - The logout endpoint of the token controller calls the `LogoutHandler`

- **Hibernate6Module** [`ef23597`](https://github.com/simplix-framework/simplix/commit/ef23597)
  - Registered with the Jackson ObjectMapper automatically
  - Lazily loaded entities serialise correctly

- **Soft delete in unique validation** [`dd56b31`](https://github.com/simplix-framework/simplix/commit/dd56b31)
  - `@UniqueField` and `@UniqueFields` take soft delete into account
  - Deleted records are left out of the check

- **I18n translation settings** [`d093d92`](https://github.com/simplix-framework/simplix/commit/d093d92)
  - Central settings through `SimpliXI18nConfigHolder`
  - The default locale and the supported locales can be set

- **Unique validation annotations** [`9f4033d`](https://github.com/simplix-framework/simplix/commit/9f4033d)
  - `@UniqueField`: a unique check on one field
  - `@UniqueFields`: a unique check across fields
  - The check queries through the JPA repository

#### Build and dependencies
- **searchable-jpa** [`f22c4fe`](https://github.com/simplix-framework/simplix/commit/f22c4fe)
  - searchableJpaVersion moved to 1.0.5

---

## Related links

- [Releases and their notes](https://github.com/simplix-framework/simplix/releases)
- [GitHub repository](https://github.com/simplix-framework/simplix)
- [Issue tracker](https://github.com/simplix-framework/simplix/issues)
- [Full commit history](https://github.com/simplix-framework/simplix/commits/main)
