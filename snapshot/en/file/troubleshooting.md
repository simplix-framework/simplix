# Troubleshooting simplix-file

Symptoms an application meets when it stores and serves files, the cause of each and what to change.

| Symptom | Cause | What to do |
|---|---|---|
| A refused upload is answered with status 500 and `GEN_INTERNAL_SERVER_ERROR` | the exception handler of the starter does not know `FileUploadException` | add the advice of [Getting started](en/file/getting-started.md) |
| An upload over a few megabytes is answered with status 500 before the controller runs | Spring's multipart limit refused it | raise `spring.servlet.multipart.max-file-size` and `max-request-size`, and handle `MaxUploadSizeExceededException` in the advice |
| A download returns JSON instead of the file | the response has no content type, so the JSON converter wrote the `Resource` | set the content type from `describe` or from your record |
| The URL of a file answers 404, or redirects to the login page | the module builds URLs and serves nothing; a path outside `/api` goes to the form login | write the download endpoint, and choose `public-url-prefix` to match it |
| A file is stored under another directory than expected | a request that names no directory is stored by its MIME type: an image under `images`, a video under `videos`, anything else under `files` | name the directory in the request, or add a rule under `simplix.file.directories`; read the path from the result |
| The application does not start, with `simplix.file.directories: '...' is listed under both '...' and '...'` | a MIME value is listed under two directories, or under a new name beside the built-in rule of `images` or `videos` | list the value once; to move `image/*` or `video/*`, replace the built-in rule by its own name |
| A PNG comes back as WebP or JPEG | an image over the size limit is resized, and a large enough one is converted | store the type of the result; set `enableWebpOptimization(false)` or raise the limits to keep the original |
| An empty file was stored | `processAndStoreGenericFile` and `processAndStoreImage` skip the checks | use `processAndStore` for files users send |
| A file with a wrong extension was accepted | a mismatch between the extension and the content type is only logged | check the extension in your own code when it matters |
| `No image reader found for the input` | the content is not an image, or its format has no reader, such as HEIC | accept JPEG, PNG, GIF or WebP, and answer the exception with status 400 |
| Every S3 call throws `NOT_CONFIGURED` | the bucket, the access key or the secret key is missing; the message names which | set the missing property, or supply it through your `StorageConfigurationSource` |
| Every S3 call throws `NOT_CONFIGURED` naming `access-key (not used with credentials=chain)` | `credentials` is `chain` and a key is set as well | remove the key, or set `credentials` to `static` |
| S3 calls fail with `Unable to load credentials from any of the providers in the chain` | `credentials` is `chain` and no source of the chain holds credentials | give the task a role, or put the keys in one of the sources the chain reads |
| Links to S3 files stop working after an hour | without `s3.public-url-prefix`, `getPublicUrl` returns a signed link that expires | create the link when it is needed and do not store it; keep the stored path |
| S3 calls wait for a connection after many files were read | streams taken from the `Resource` of `retrieve` were left open, and each holds a connection | close every stream you open, with try-with-resources |
| Storing a video in S3 fails with `Access Denied` | the bucket policy lists prefixes and not `videos/*`, where a video without a named directory goes | allow the directory, as [Storing files in S3](en/file/storing-files-in-s3.md) says |
| No `CloudFrontCookieSigner` bean exists | `simplix.file.cloudfront.domain`, `key-pair-id` or `private-key` is missing or empty | set all of them, or inject the signer as an `ObjectProvider` where it is optional |
| The application does not start, with `simplix.file.cloudfront.private-key cannot be read` | the value is not an RSA private key in PKCS#8 or PKCS#1 PEM, or lost its line structure on the way into the setting | pass the PEM with its `BEGIN` and `END` lines unchanged |

## Related documents

- [How simplix-file works](en/file/how-it-works.md)
- [Configuration reference](en/file/configuration-reference.md)
