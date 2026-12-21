# Storing files in S3

How to keep files in AWS S3 or another S3-compatible store such as MinIO, hand out links that expire, and let browsers upload straight to the bucket.

## Step 1. Configure the bucket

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

- `bucket` is required, and so are `access-key` and `secret-key` while `credentials` is `static`, the default. Without one of them the application still starts, `isConfigured()` answers false, and every operation throws `StorageException` with the code `NOT_CONFIGURED` and the names of the missing settings.
- `endpoint` names a store other than AWS. Leave it out for AWS S3.
- `path-style-access` is `true` by default, which MinIO needs; AWS S3 uses `false`.
- A bucket that does not exist is created when the store is first used, if the credentials allow it.

### Sign with credentials kept outside the settings

`credentials` chooses where the store takes the credentials it signs requests with.

| `credentials` | Signs with | Required |
|---|---|---|
| `static` (default) | `access-key` and `secret-key` of these settings | `bucket`, `access-key`, `secret-key` |
| `chain` | the AWS SDK default credentials chain | `bucket` |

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

The chain looks at these sources in order and uses the first one that holds credentials:

1. the Java system properties `aws.accessKeyId` and `aws.secretAccessKey`
2. the environment variables `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY`
3. a web identity token (IAM roles for service accounts on EKS)
4. the profile in `~/.aws/credentials` and `~/.aws/config`
5. the container credentials endpoint (the ECS task role, EKS Pod Identity)
6. the EC2 instance metadata

- `chain` is not tied to AWS. MinIO, RustFS and other S3-compatible stores accept it when source 1, 2 or 4 holds their keys. Sources 3, 5 and 6 give AWS credentials only.
- An empty `credentials` property keeps the default, `static`. A `StorageConfigurationSource` that returns no `credentials` value leaves the store not configured, naming `credentials`.
- With `chain`, `access-key` and `secret-key` are not used. Setting either one leaves the store not configured: `isConfigured()` answers false and every operation throws `NOT_CONFIGURED` naming that setting.
- The credentials are looked up at the first request, which is the bucket check when the store starts. On ECS the container endpoint answers at once. Where no source holds credentials, the lookup ends after the instance metadata times out, and the store logs the message of the SDK.
- A signed link stops working when the credentials that signed it expire. Temporary credentials, such as those of a task role, can end a link before the lifetime it was given.

## Step 2. Use the same code

Uploads, thumbnails and the calls of [Working with stored files](en/file/working-with-stored-files.md) work without a change. What differs is where the bytes go and what a URL is.

|  | Local | S3 |
|---|---|---|
| `getPublicUrl` | `public-url-prefix` and the stored path | with `s3.public-url-prefix`: the prefix and the path; without it: a signed link valid for `presigned-url-expiration` minutes, 60 by default |
| `getDownloadUrl` | the public URL | a signed link with the lifetime and the download file name you pass |
| `store` | writes a file; a `Cache-Control` is ignored | streams to the bucket; a stream longer than `multipart-part-size` goes as a multipart upload. A `Cache-Control` is stored with the object |
| `retrieve` | opens the file | reads the metadata of the object and streams its bytes as they are read; see [Working with stored files](en/file/working-with-stored-files.md) |
| thumbnails | in the cache folder, deleted with the file | in the bucket, under `thumbnail.s3-prefix`, deleted with the file |
| direct upload | not supported | supported |

## Hand out a download link

```java
String url = fileStorageService.getDownloadUrl(
    attachment.getStoredPath(),
    Duration.ofMinutes(5),
    attachment.getOriginalName()
);
```

The browser downloads from the bucket, under the original name, without the bytes passing the application. `retrieve` streams a file of any size without holding it in memory, but its bytes pass the application; prefer the link where the browser may read from the bucket. A link cannot live longer than 7 days. With `s3.public-url-prefix` set, the bucket is taken to be public or behind a CDN, and both URL methods return the prefixed path without a signature.

## Let the browser upload to the bucket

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

1. The client asks the application for a ticket with the name, the type and the size of the file.
2. The application answers with a `PresignedUpload`: the `storedPath` the file will have, the `url`, the HTTP `method`, the `headers` to send and `expiresAt`.
3. The client sends the file to the `url` with that method and those headers. The size and the type are part of the signature, so another file is refused by the store. `headers` also holds `if-none-match: *`, which makes the ticket create the object only once.
4. The client reports back, and the application reads the object with `describe` before it creates the record: only then is it certain that the upload happened.

One request carries at most 5 GB. A direct upload skips `FileProcessingService`, so nothing is validated, resized or converted: check the type and the size when the ticket is requested, and again from `describe`. Call `supportsDirectUpload()` first in code that also runs on the local store.

### One upload per ticket

Every ticket signs the header `If-None-Match: *` and lists it in `headers` as `if-none-match`.

- The store creates the object only while none exists at the `storedPath`. A second request to the same `url` is answered with status 412 and the stored object stays as it is, so a ticket cannot replace a file the application has already read with `describe`.
- A request without the header fails the signature and is answered with status 403.
- The store checks only whether the object exists, not whether the ticket was used. After the application deletes the object, the same ticket creates it again until `expiresAt`. Keep the lifetime of a ticket short.
- A browser sends the header only when the CORS rule of the bucket allows it. Where the rule lists the allowed request headers, add `if-none-match` beside `content-type` and `cache-control`.

### Fix the Cache-Control of the object

A sixth argument of `createDirectUpload` sets the `Cache-Control` the bucket stores with the object.

```java
PresignedUpload upload = fileStorageService.createDirectUpload(
    "videos", request.fileName(), request.contentType(), request.size(), Duration.ofMinutes(10),
    "private, no-store");
```

- The value is signed like the size and the type. `headers` of the ticket then holds `cache-control`, and the client has to send it unchanged: the store refuses an upload that leaves the header out or sends another value, with status 403.
- The bucket answers every later read of the object with that `Cache-Control`, through a signed link as well, and a CDN in front of the bucket passes it on. Use it where the header has to come from the object because the CDN cannot add one.
- `null` or a blank value signs no such header, as the call without the argument does. A value with a control character throws `IllegalArgumentException`.
- `store` takes the same value as its fifth argument, and `FileProcessingRequest.builder(file).cacheControl(...)` passes it on for an upload that goes through the application. See [Uploading files](en/file/uploading-files.md).

## Change the settings while the application runs

The store reads its settings from a `StorageConfigurationSource`. The default one returns the properties. Declare a bean of your own to keep them elsewhere, for example in a table an administrator edits.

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

`revision()` is asked on every operation. When it returns another number, the store builds new clients from `s3()` for the next call and closes the old ones once the calls that were running on them have finished, so no restart is needed. Keep `revision()` cheap: read a cached number, not the table.

## Large files

| Property | Default | Meaning |
|---|---|---|
| `simplix.file.storage.s3.multipart-part-size` | 8 MB | the size of one part and of the buffer `store` uses; kept between 5 MB and 512 MB |

An upload takes at most 10,000 parts, so the largest file `store` accepts is the part size times 10,000: about 80 GB with the default. Raise the part size for larger files.

## Permissions on the bucket

The credentials need the right to write, read and delete objects under every directory the application stores in. A file whose request names no directory is stored by its MIME type, a video under `videos/`: a policy that lists prefixes, such as `images/*` and `files/*`, also has to list `videos/*` and every directory of `simplix.file.directories`. See [Uploading files](en/file/uploading-files.md) for how the directory is decided. The same rights are needed under `thumbnail.s3-prefix`, and `s3:ListBucket` on the bucket, which the start check (`HeadBucket`) and the deletion of thumbnails use.

## Related documents

- [Working with stored files](en/file/working-with-stored-files.md)
- [Configuration reference](en/file/configuration-reference.md)
- [Troubleshooting](en/file/troubleshooting.md)
