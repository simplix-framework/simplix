# Working with stored files

What `FileStorageService` does with a stored path: read the file, serve it whole or in part, make a link, describe it and delete it, and how to open one file to a viewer through CloudFront. The same calls work on the local disk and in S3.

## The stored path

```text
uploads
├── documents
│   └── 2026/03/01/3f1c9a52-....pdf
└── images
    └── 2026/03/01/8d2e7b10-....webp
```

A file is stored under its directory, the date and a random name that keeps the extension: `documents/2026/03/01/<uuid>.pdf`. That path is the handle of the file. Keep it in your own table; every other call takes it as its argument. The name the user gave is not part of the path, so two uploads of `report.pdf` never collide and a file name cannot reach the file system. The extension is kept when it is 1 to 16 ASCII letters and digits; a name with any other extension, such as `a.mp4/../x`, is stored under the random name alone.

## Operations

| Call | Does | Result on the local store |
|---|---|---|
| `store(inputStream, originalName, directory)`, `store(..., mimeType, directory)`, `store(..., mimeType, directory, cacheControl)` | stores a stream that did not come from an upload; the last form names the `Cache-Control` the store returns when the file is read | a `StoredFileInfo`; the `Cache-Control` is ignored |
| `retrieve(storedPath)` | returns the file as a `Resource` that is read as a stream | the file; a path that does not exist throws `StorageException` with `PATH_NOT_FOUND` at once |
| `exists(storedPath)` | tells whether the file is there | `true` or `false` |
| `describe(storedPath)`, `describe(storedPath, false)` | returns a `StoredObjectInfo`: `storedPath`, `size`, `contentType`, `lastModified` and, unless the second argument is false, the `checksum` | size 15, type `application/pdf`, a SHA-256 checksum |
| `getPublicUrl(storedPath)` | the URL of the file | `/files/documents/2026/03/01/<uuid>.pdf` |
| `getDownloadUrl(storedPath, validFor, downloadFileName)` | a link for one download, under the given file name where the store can sign links | the same as the public URL |
| `getThumbnail(storedPath, width, height)`, `getThumbnailUrl(...)` | a thumbnail of an image, and its URL | see [Processing images](en/file/processing-images.md) |
| `delete(storedPath)` | removes the file and its thumbnails | `true` when nothing of the file is left, a file already gone included; `false` when the file or a thumbnail could not be removed, so the delete has to be tried again |
| `supportsDirectUpload()`, `createDirectUpload(...)` | lets a browser upload straight to the store | not supported; see [Storing files in S3](en/file/storing-files-in-s3.md) |
| `isConfigured()` | tells whether the store has the settings it needs | `true` |

## Serve a download under its original name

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

Look the file up by the id of your own record, not by a path the client sends: the record is where you decide who may read it. Set the content type, or the `Resource` is written by the JSON converter.

## Serve part of a file

The endpoint above also answers a request with a `Range` header, as a video player sends when the viewer moves the position. Spring MVC answers 206 with the bytes of the range for a `Resource` body, and neither store reads more than that range.

| Store | `Resource` of `retrieve` | A range request reads |
|---|---|---|
| Local | the file | the range, from the disk |
| S3 | an `S3ObjectResource` | the range, with one ranged request to the bucket |

`retrieve` on S3 sends one metadata request and transfers nothing else. The `Resource` then answers these calls.

| Call on `S3ObjectResource` | Answers |
|---|---|
| `contentLength()`, `lastModified()`, `getFilename()` | the length and the modification time the metadata request returned, and the last part of the stored path; no request is sent |
| `exists()` | `true` |
| `getInputStream()` | a new stream on every call; the request for the bytes is sent on the first read |
| `getDescription()` | `S3 object [<stored path>]` |

- A `skip` before the first read moves the start, and the request then asks the bucket for the bytes from that position. This is how the range request of Spring reaches the bucket.
- A stream that is closed before the last byte ends its request, so the rest of the object is not transferred. A stream that is closed without a read sends no request.
- The object is never held in memory as a whole. Memory use does not grow with the size of the file.
- Close every stream you open yourself, with try-with-resources. An open stream holds a connection to the bucket. Spring closes the stream of a `Resource` it writes as a response.
- An object that is deleted between `retrieve` and the first read throws `StorageException` with `PATH_NOT_FOUND` from that read.

## Open one file through CloudFront

Where a CloudFront distribution in front of the bucket requires signed cookies for some paths, `CloudFrontCookieSigner` signs the cookies that open exactly one stored file until a time you choose. The viewer then reads the file from CloudFront, and the bytes do not pass the application.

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

The bean `cloudFrontCookieSigner` exists only when `domain`, `key-pair-id` and `private-key` all have a value, so inject it as an `ObjectProvider` in code that also runs without CloudFront.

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

| Member | Holds |
|---|---|
| `supports(storedPath)` | whether the path lies under one of `signed-prefixes`; `videos` matches `videos/2026/a.mp4` and not `videosx/a.mp4`. A path with an empty, `.` or `..` segment, such as `videos/../static/a`, is never supported |
| `sign(storedPath, expiresAt)` | a `SignedCookies` for `https://<domain>/<storedPath>` |
| `SignedCookies.url()` | the path of the file on the distribution, `/<storedPath>` |
| `SignedCookies.cookies()` | the cookie names and values in the order to send them: `CloudFront-Expires`, `CloudFront-Signature`, `CloudFront-Key-Pair-Id` |
| `SignedCookies.expiresAt()` | the instant the cookies stop working, in whole seconds |

- The cookies carry a canned policy, which names one URL. CloudFront builds the policy again from the URL of each request, so the cookies of one file do not open another.
- The signer returns names and values only. Set `Path`, `Secure`, `HttpOnly`, `SameSite` and `Domain` where you write the response. A cookie reaches CloudFront only when the page and the distribution share the domain the cookie is set for.
- The stored path is written into the URL as it is. `sign` throws `IllegalArgumentException` for a path that is empty, starts with a slash or holds a character a URL path does not carry unchanged, such as a space, `?`, `%` or a character outside ASCII, or has an empty, `.` or `..` segment. Stored paths the module generates always pass.
- The private key is read when the application starts and is never written to a log. A value that is not an RSA private key in PKCS#8 or PKCS#1 PEM stops the start with a message that names `simplix.file.cloudfront.private-key` and not the key.
- The signature is RSA with SHA-1, the default CloudFront verifies. The module needs no CloudFront library of the AWS SDK.

## Delete with the record

```java
@Transactional
public void remove(String id) {
    Attachment attachment = attachments.findById(id).orElseThrow();
    attachments.delete(attachment);
    fileStorageService.delete(attachment.getStoredPath());
}
```

The module does not know which records refer to a file and never deletes on its own. Delete the file when its record goes; a file that is left behind takes space and nothing else.

`delete` removes the thumbnails of the file first and the file last. The local store looks into every size folder of the thumbnail cache; the S3 store lists the size folders under `simplix.file.thumbnail.s3-prefix` once and deletes the file's key in each of them in one batch request, without asking first whether that size exists. When a thumbnail cannot be removed, the file stays and `delete` answers `false`: a caller that tries a failed delete again removes the thumbnails on that attempt. A file is deleted in three requests on S3 (the listing, the batch and the file), and in two when no thumbnail was ever made. On a bucket with versioning, a key that did not exist leaves a delete marker; a lifecycle rule with `ExpiredObjectDeleteMarker` removes such markers.

## Paths that leave the store

The local store resolves every path against the base folder and refuses one that points outside it. `retrieve("../../etc/passwd")`, `describe` and `getThumbnail` throw `StorageException` with the code `INVALID_PATH`, and so does `store` for a directory that leads outside. `exists` and `delete` answer `false` and touch nothing.

| Code of `StorageException` | Meaning |
|---|---|
| `PATH_NOT_FOUND` | no file at that path |
| `INVALID_PATH` | the path is not a stored path of this store |
| `WRITE_FAILED`, `READ_FAILED`, `DELETE_FAILED` | the operation failed in the store |
| `PERMISSION_DENIED`, `STORAGE_FULL` | the store refused for lack of rights or of space |
| `CHECKSUM_CALCULATION_FAILED` | the checksum could not be computed |
| `NOT_CONFIGURED` | the S3 store lacks a setting; the message names it |
| `UNSUPPORTED_OPERATION` | the store does not offer the operation, such as a direct upload on the local store |

## Related documents

- [Uploading files](en/file/uploading-files.md)
- [Storing files in S3](en/file/storing-files-in-s3.md)
- [Configuration reference](en/file/configuration-reference.md)
