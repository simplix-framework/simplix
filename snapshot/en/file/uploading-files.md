# Uploading files

How `FileProcessingService` checks an uploaded file and stores it, how to set limits for one upload, and what the result tells you.

## Ways to store an upload

| Method | Checks | Stores under |
|---|---|---|
| `processAndStore(request)` | empty file, size, allowed type | the directory of the request, or the one its MIME type decides; an image is processed first |
| `processAndStoreImage(file, maxWidth, maxHeight)` | that the content is an image | the directory its MIME type decides, resized and converted |
| `processAndStoreGenericFile(file, directory)` | nothing | the directory, or with `null` the one its MIME type decides, as the file is |

Use `processAndStore` for what users send. The other two skip the checks: an empty file passed to `processAndStoreGenericFile` is stored as a file of 0 bytes.

## Set limits for one upload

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

| Field of `FileProcessingRequest` | Default | Meaning |
|---|---|---|
| `file` | required | the upload |
| `directory` | not set: the MIME type decides | the first part of the stored path |
| `maxFileSize` | `simplix.file.default-max-size`, 10 MB | the largest size accepted |
| `allowedMimeTypes` | `simplix.file.allowed-mime-types` | the content types accepted |
| `maxWidth`, `maxHeight` | `simplix.file.image.default-max-width` and `-height`, 2048 | the size an image is reduced to |
| `enableWebpOptimization` | follows the configuration | `false` keeps this image out of the WebP conversion |
| `cacheControl` | not set: none is stored | the `Cache-Control` the S3 store keeps with the file and returns on every read, such as `private, no-store`; the local store ignores it |

## Where a file is stored

The first part of the stored path is decided in this order.

1. The directory the request names, for every kind of file, a processed image included.
2. The directory of a rule that lists the exact MIME type.
3. The directory of a rule that lists the range of the MIME type, such as `image/*`.
4. `files`, also for an upload without a MIME type.

The MIME type is that of the content that is stored: an image converted to WebP is placed as `image/webp`. The comparison ignores case and parameters such as `; charset=utf-8`.

| Built-in rule | Directory |
|---|---|
| `image/*` | `images` |
| `video/*` | `videos` |

Add rules under `simplix.file.directories`. The key is the directory, the value a list of exact types or ranges of the form `type/*`.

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

| Upload | Stored under | Why |
|---|---|---|
| `application/pdf` | `documents` | an exact type is listed |
| `image/svg+xml` | `documents` | an exact type wins over the range `image/*` |
| `image/png` | `images` | the built-in range |
| `audio/mpeg` | `sounds` | the range that was added |
| `text/plain` | `files` | no rule lists it |

- A rule named `images` or `videos` replaces the built-in rule of that name. With `images: [image/png]`, a GIF goes to `files`.
- A directory name loses the slashes around it. An empty name and a name that contains `..` are refused.
- The application does not start when a MIME value is listed under two directories, exact types among themselves and ranges among themselves, or when a value is neither an exact type nor a range such as `image/*`. The message names the value and the directories: `simplix.file.directories: 'application/pdf' is listed under both 'a' and 'b'`. A range that a built-in rule already lists, such as `photos: [image/*]`, counts: replace the built-in rule by its own name instead.

The rules are a bean, `fileDirectoryResolver`, of the type `FileDirectoryResolver`. Its `resolve(mimeType)` returns the directory, and `FileDirectoryResolver.FALLBACK_DIRECTORY` is `files`. Call it where a file does not pass through `FileProcessingService`, so that a direct upload lands in the same directory:

```java
PresignedUpload upload = fileStorageService.createDirectUpload(
    fileDirectoryResolver.resolve(request.contentType()),
    request.fileName(), request.contentType(), request.size(), Duration.ofMinutes(10));
```

An application that declares its own `FileDirectoryResolver` bean replaces the one of the module.

## What is checked

1. The file is not empty; otherwise `EMPTY_FILE`.
2. Its size is within the limit; otherwise `FILE_SIZE_EXCEEDED`, with a message such as `File size 15 bytes exceeds maximum 5 bytes`.
3. Its content type is in the allowed list; otherwise `INVALID_FILE_TYPE`, as for `application/x-msdownload`.
4. Its extension is compared with the content type. A mismatch, such as `photo.png` sent as `application/pdf`, is written to the log as a warning and the file is stored.

The content type is the one the client sent. The check does not open the file, so it keeps out what a browser labels honestly, not a file that was labelled falsely on purpose. Allowed by default are JPEG, PNG, GIF, WebP and SVG images, PDF, the Word, Excel and PowerPoint formats, plain text and CSV.

## Read the result

```java
ProcessedFileResult result = fileProcessingService.processAndStore(FileProcessingRequest.of(file, "documents"));

attachment.setStoredPath(result.getStoredPath());     // documents/2026/03/01/<uuid>.pdf
attachment.setOriginalName(result.getOriginalName()); // Reading list.pdf
attachment.setMimeType(result.mimeType());            // application/pdf
attachment.setSize(result.getFileSize());             // 15
attachment.setChecksum(result.getChecksum());         // 64 hexadecimal characters
```

| Member of `ProcessedFileResult` | Holds |
|---|---|
| `storedInfo()` | a `StoredFileInfo`: `originalName`, `storedName`, `storedPath`, `mimeType`, `fileSize`, `extension`, `checksum` |
| `getStoredPath()`, `getOriginalName()`, `getFileSize()`, `getExtension()`, `getChecksum()` | shortcuts to the same values |
| `category()` | a `FileCategory`: `IMAGE`, `VIDEO`, `AUDIO`, `DOCUMENT`, `ARCHIVE` or `OTHER`; `isImage()`, `isVideo()`, `isAudio()` and `isDocument()` test it |
| `mimeType()`, `originalMimeType()` | the type of what was stored and of what was sent; `wasMimeTypeChanged()` is true after a conversion |
| `width()`, `height()` | the size of a stored image |
| `wasOptimized()` | whether an image was converted to WebP |

Keep the stored path, the original name, the type and the size in a table of your own. The stored name is a random identifier with the extension, or the identifier alone when the extension is not 1 to 16 ASCII letters and digits, so the original name is the only place the name the user chose survives. The checksum is the SHA-256 of the stored bytes.

## Errors

A refused upload throws `FileUploadException` with a `FileErrorCode`. The exception handler of the starter does not map it, so answer it in an advice of your own, as [Getting started](en/file/getting-started.md) shows.

| Code | Thrown when |
|---|---|
| `EMPTY_FILE` | the file has no content |
| `FILE_SIZE_EXCEEDED` | the file is larger than the limit |
| `INVALID_FILE_TYPE` | the content type is not allowed |
| `INVALID_IMAGE`, `IMAGE_PROCESSING_FAILED` | an image could not be read or processed |
| `STORAGE_WRITE_FAILED` | the store refused the write |
| `INVALID_EXTENSION`, `VIRUS_DETECTED`, `STORAGE_QUOTA_EXCEEDED`, `CHECKSUM_MISMATCH`, `MAX_FILES_EXCEEDED` | not thrown by the module; they are there for checks an application adds |

## Other methods of `FileProcessingService`

| Method | Returns |
|---|---|
| `determineCategory(file)` | the `FileCategory` the service would give the upload, without storing it |
| `shouldOptimizeToWebp(file)` | whether the image settings would convert this upload to WebP |
| `changeExtensionToWebp(filename)`, `extractExtension(filename)` | the file name with the WebP extension, and the extension of a file name; `StoredFileInfo.extractExtension(filename)` is the static form |

## Related documents

- [Processing images](en/file/processing-images.md)
- [Working with stored files](en/file/working-with-stored-files.md)
- [Configuration reference](en/file/configuration-reference.md)
