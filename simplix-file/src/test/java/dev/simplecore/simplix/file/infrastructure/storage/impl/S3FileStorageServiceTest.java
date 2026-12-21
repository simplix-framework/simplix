package dev.simplecore.simplix.file.infrastructure.storage.impl;

import dev.simplecore.simplix.file.config.FileProperties;
import dev.simplecore.simplix.file.config.StorageProperties;
import dev.simplecore.simplix.file.infrastructure.exception.StorageException;
import dev.simplecore.simplix.file.infrastructure.image.ImageProcessingService;
import dev.simplecore.simplix.file.infrastructure.image.ProcessedImage;
import dev.simplecore.simplix.file.infrastructure.storage.StorageConfigurationSource;
import dev.simplecore.simplix.file.infrastructure.storage.StoredFileInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.Resource;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("S3FileStorageService")
class S3FileStorageServiceTest {

    private StorageProperties.S3StorageConfig s3Config;

    @Mock
    private FileProperties fileProperties;

    @Mock
    private FileProperties.ThumbnailConfig thumbnailConfig;

    @Mock
    private ImageProcessingService imageProcessingService;

    @Mock
    private S3Client s3Client;

    @Mock
    private S3Presigner s3Presigner;

    private S3FileStorageService service;

    @BeforeEach
    void setUp() {
        s3Config = new StorageProperties.S3StorageConfig();
        s3Config.setBucket("test-bucket");
        s3Config.setAccessKey("test-access");
        s3Config.setSecretKey("test-secret");
        s3Config.setRegion("us-east-1");
        s3Config.setPresignedUrlExpiration(60);
        lenient().when(fileProperties.getThumbnail()).thenReturn(thumbnailConfig);
        lenient().when(thumbnailConfig.getS3Prefix()).thenReturn("thumbnails");
        // The default of the thumbnail cache, as the local storage's test sets it.
        lenient().when(thumbnailConfig.isCacheEnabled()).thenReturn(true);

        StorageConfigurationSource source = new StorageConfigurationSource() {
            @Override
            public StorageProperties.S3StorageConfig s3() {
                return s3Config;
            }

            @Override
            public long revision() {
                return 0;
            }
        };
        S3ClientFactory factory = new S3ClientFactory() {
            @Override
            public AwsCredentialsProvider createCredentials(StorageProperties.S3StorageConfig config) {
                return AnonymousCredentialsProvider.create();
            }

            @Override
            public S3Client createClient(StorageProperties.S3StorageConfig config, AwsCredentialsProvider credentials) {
                return s3Client;
            }

            @Override
            public S3Presigner createPresigner(StorageProperties.S3StorageConfig config, AwsCredentialsProvider credentials) {
                return s3Presigner;
            }
        };
        service = new S3FileStorageService(source, fileProperties, imageProcessingService, factory);
    }

    private static HeadObjectResponse headOf(long length) {
        return HeadObjectResponse.builder()
            .contentLength(length)
            .lastModified(Instant.parse("2026-01-02T03:04:05Z"))
            .build();
    }

    private static ResponseInputStream<GetObjectResponse> bodyOf(byte[] content) {
        return bodyOf(content, new AtomicBoolean());
    }

    private static ResponseInputStream<GetObjectResponse> bodyOf(byte[] content, AtomicBoolean closed) {
        InputStream body = new ByteArrayInputStream(content) {
            @Override
            public void close() {
                closed.set(true);
            }
        };
        return new ResponseInputStream<>(GetObjectResponse.builder().build(), AbortableInputStream.create(body));
    }

    @Nested
    @DisplayName("ensureBucketExists()")
    class EnsureBucketExists {

        @Test
        @DisplayName("Should create bucket when it does not exist")
        void shouldCreateBucketWhenItDoesNotExist() throws Exception {
            when(s3Client.headBucket(any(HeadBucketRequest.class)))
                .thenThrow(NoSuchBucketException.builder().message("No such bucket").build());
            when(s3Client.createBucket(any(CreateBucketRequest.class)))
                .thenReturn(CreateBucketResponse.builder().build());

            service.ensureBucketExists(s3Client, "test-bucket");

            verify(s3Client).createBucket(any(CreateBucketRequest.class));
        }

        @Test
        @DisplayName("Should not create bucket when it already exists")
        void shouldNotCreateBucketWhenItAlreadyExists() throws Exception {
            when(s3Client.headBucket(any(HeadBucketRequest.class)))
                .thenReturn(HeadBucketResponse.builder().build());

            service.ensureBucketExists(s3Client, "test-bucket");

            verify(s3Client, never()).createBucket(any(CreateBucketRequest.class));
        }

        @Test
        @DisplayName("Should handle S3 error when checking bucket existence")
        void shouldHandleS3ErrorWhenCheckingBucketExistence() throws Exception {
            when(s3Client.headBucket(any(HeadBucketRequest.class)))
                .thenThrow(S3Exception.builder()
                    .awsErrorDetails(software.amazon.awssdk.awscore.exception.AwsErrorDetails.builder()
                        .errorMessage("Access Denied")
                        .errorCode("AccessDenied")
                        .sdkHttpResponse(software.amazon.awssdk.http.SdkHttpResponse.builder()
                            .statusCode(403)
                            .build())
                        .build())
                    .message("Access Denied")
                    .statusCode(403)
                    .build());

            // Should not throw, just log warning
            service.ensureBucketExists(s3Client, "test-bucket");

            verify(s3Client, never()).createBucket(any(CreateBucketRequest.class));
        }
    }

    @Nested
    @DisplayName("store()")
    class Store {

        @Test
        @DisplayName("Should store file to S3 and return StoredFileInfo")
        void shouldStoreFileToS3AndReturnStoredFileInfo() {
            byte[] content = "test content".getBytes();
            InputStream input = new ByteArrayInputStream(content);

            when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

            StoredFileInfo result = service.store(input, "test.txt", "text/plain", "docs");

            assertThat(result).isNotNull();
            assertThat(result.originalName()).isEqualTo("test.txt");
            assertThat(result.storedName()).endsWith(".txt");
            assertThat(result.mimeType()).isEqualTo("text/plain");
            assertThat(result.fileSize()).isEqualTo(content.length);
            assertThat(result.extension()).isEqualTo("txt");
            assertThat(result.checksum()).isNotEmpty();
        }

        @Test
        @DisplayName("Should create correct S3 PutObjectRequest")
        void shouldCreateCorrectS3PutObjectRequest() {
            byte[] content = "test".getBytes();
            InputStream input = new ByteArrayInputStream(content);

            when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

            service.store(input, "photo.jpg", "image/jpeg", "images");

            ArgumentCaptor<PutObjectRequest> captor = ArgumentCaptor.forClass(PutObjectRequest.class);
            verify(s3Client).putObject(captor.capture(), any(RequestBody.class));

            PutObjectRequest request = captor.getValue();
            assertThat(request.bucket()).isEqualTo("test-bucket");
            assertThat(request.contentType()).isEqualTo("image/jpeg");
            assertThat(request.contentLength()).isEqualTo(content.length);
        }

        @Test
        @DisplayName("Should build date-based storage path")
        void shouldBuildDateBasedStoragePath() {
            InputStream input = new ByteArrayInputStream("data".getBytes());
            when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

            StoredFileInfo result = service.store(input, "doc.pdf", "application/pdf", "files");

            assertThat(result.storedPath()).matches("files/\\d{4}/\\d{2}/\\d{2}/[0-9a-f\\-]+\\.pdf");
        }

        @Test
        @DisplayName("Should handle null directory")
        void shouldHandleNullDirectory() {
            InputStream input = new ByteArrayInputStream("data".getBytes());
            when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

            StoredFileInfo result = service.store(input, "file.txt", "text/plain", null);

            assertThat(result.storedPath()).matches("\\d{4}/\\d{2}/\\d{2}/[0-9a-f\\-]+\\.txt");
        }

        @Test
        @DisplayName("Should throw StorageException on S3 error")
        void shouldThrowStorageExceptionOnS3Error() {
            InputStream input = new ByteArrayInputStream("data".getBytes());
            when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(S3Exception.builder()
                    .awsErrorDetails(software.amazon.awssdk.awscore.exception.AwsErrorDetails.builder()
                        .errorMessage("Access Denied")
                        .errorCode("AccessDenied")
                        .sdkHttpResponse(software.amazon.awssdk.http.SdkHttpResponse.builder()
                            .statusCode(403)
                            .build())
                        .build())
                    .message("Access Denied")
                    .statusCode(403)
                    .build());

            assertThatThrownBy(() -> service.store(input, "file.txt", "text/plain", "docs"))
                .isInstanceOf(StorageException.class)
                .satisfies(ex -> assertThat(((StorageException) ex).getErrorCode())
                    .isEqualTo(StorageException.StorageErrorCode.WRITE_FAILED));
        }

        @Test
        @DisplayName("Should throw StorageException on IOException when reading input stream")
        void shouldThrowStorageExceptionOnIOException() {
            InputStream input = new InputStream() {
                @Override
                public int read() throws IOException {
                    throw new IOException("Stream read failure");
                }

                @Override
                public byte[] readAllBytes() throws IOException {
                    throw new IOException("Stream read failure");
                }
            };

            assertThatThrownBy(() -> service.store(input, "file.txt", "text/plain", "docs"))
                .isInstanceOf(StorageException.class)
                .satisfies(ex -> assertThat(((StorageException) ex).getErrorCode())
                    .isEqualTo(StorageException.StorageErrorCode.WRITE_FAILED));
        }

        @Test
        @DisplayName("Should use two-param store and guess MIME type")
        void shouldUseTwoParamStoreAndGuessMimeType() {
            InputStream input = new ByteArrayInputStream("data".getBytes());
            when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

            StoredFileInfo result = service.store(input, "image.png", "images");

            assertThat(result.originalName()).isEqualTo("image.png");
            assertThat(result.extension()).isEqualTo("png");
        }

        @Test
        @DisplayName("Should handle file without extension")
        void shouldHandleFileWithoutExtension() {
            InputStream input = new ByteArrayInputStream("data".getBytes());
            when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

            StoredFileInfo result = service.store(input, "noext", "application/octet-stream", "files");

            assertThat(result.extension()).isEmpty();
        }
    }

    @Nested
    @DisplayName("retrieve()")
    class Retrieve {

        @Test
        @DisplayName("Should retrieve file from S3 as Resource")
        void shouldRetrieveFileFromS3AsResource() throws IOException {
            byte[] content = "file content".getBytes();

            when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(headOf(content.length));
            when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(bodyOf(content));

            Resource resource = service.retrieve("path/to/file.txt");

            assertThat(resource).isNotNull();
            assertThat(resource.contentLength()).isEqualTo(content.length);
            verify(s3Client, never()).getObject(any(GetObjectRequest.class));
            assertThat(resource.getContentAsByteArray()).isEqualTo(content);
        }

        @Test
        @DisplayName("Should throw StorageException at once when file not found")
        void shouldThrowStorageExceptionWhenFileNotFound() {
            when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(NoSuchKeyException.builder().message("Not found").build());

            assertThatThrownBy(() -> service.retrieve("nonexistent.txt"))
                .isInstanceOf(StorageException.class)
                .satisfies(ex -> assertThat(((StorageException) ex).getErrorCode())
                    .isEqualTo(StorageException.StorageErrorCode.PATH_NOT_FOUND));
            verify(s3Client, never()).getObject(any(GetObjectRequest.class));
        }

        @Test
        @DisplayName("Should throw StorageException on S3 read error")
        void shouldThrowStorageExceptionOnS3ReadError() {
            when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(S3Exception.builder()
                    .awsErrorDetails(software.amazon.awssdk.awscore.exception.AwsErrorDetails.builder()
                        .errorMessage("Internal Error")
                        .errorCode("InternalError")
                        .sdkHttpResponse(software.amazon.awssdk.http.SdkHttpResponse.builder()
                            .statusCode(500)
                            .build())
                        .build())
                    .message("Internal Error")
                    .statusCode(500)
                    .build());

            assertThatThrownBy(() -> service.retrieve("path/file.txt"))
                .isInstanceOf(StorageException.class)
                .satisfies(ex -> assertThat(((StorageException) ex).getErrorCode())
                    .isEqualTo(StorageException.StorageErrorCode.READ_FAILED));
        }

        @Test
        @DisplayName("Should never read the object into memory with getObjectAsBytes")
        void shouldNeverReadObjectAsBytes() throws IOException {
            byte[] content = "file content".getBytes();
            when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(headOf(content.length));
            when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(bodyOf(content));

            try (InputStream in = service.retrieve("path/to/file.txt").getInputStream()) {
                in.readAllBytes();
            }

            verify(s3Client, never()).getObjectAsBytes(any(GetObjectRequest.class));
        }
    }

    @Nested
    @DisplayName("delete()")
    class Delete {

        private S3Exception refusal(String message) {
            return (S3Exception) S3Exception.builder()
                .awsErrorDetails(software.amazon.awssdk.awscore.exception.AwsErrorDetails.builder()
                    .errorMessage(message)
                    .errorCode("InternalError")
                    .sdkHttpResponse(software.amazon.awssdk.http.SdkHttpResponse.builder()
                        .statusCode(500)
                        .build())
                    .build())
                .message(message)
                .statusCode(500)
                .build();
        }

        private ListObjectsV2Response folders(String... prefixes) {
            return ListObjectsV2Response.builder()
                .commonPrefixes(java.util.Arrays.stream(prefixes)
                    .map(prefix -> CommonPrefix.builder().prefix(prefix).build())
                    .toList())
                .isTruncated(false)
                .build();
        }

        @Test
        @DisplayName("Should delete file from S3 and return true")
        void shouldDeleteFileFromS3AndReturnTrue() {
            when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(folders());
            when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
                .thenReturn(DeleteObjectResponse.builder().build());

            boolean result = service.delete("path/to/file.txt");

            assertThat(result).isTrue();
            verify(s3Client).deleteObject(any(DeleteObjectRequest.class));
        }

        @Test
        @DisplayName("Should return false on S3 delete error")
        void shouldReturnFalseOnS3DeleteError() {
            when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(folders());
            when(s3Client.deleteObject(any(DeleteObjectRequest.class))).thenThrow(refusal("Delete failed"));

            boolean result = service.delete("path/file.txt");

            assertThat(result).isFalse();
        }

        @Test
        @DisplayName("Should list the size folders once and delete the file's thumbnail in each in one request before the original")
        void shouldDeleteThumbnailOfEverySizeFolderBeforeTheOriginal() {
            when(s3Client.listObjectsV2(any(ListObjectsV2Request.class)))
                .thenReturn(folders("thumbnails/64x64/", "thumbnails/128x128/", "thumbnails/notes/", "thumbnails/32x512/"));
            when(s3Client.deleteObjects(any(DeleteObjectsRequest.class)))
                .thenReturn(DeleteObjectsResponse.builder().build());
            when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
                .thenReturn(DeleteObjectResponse.builder().build());

            boolean result = service.delete("images/2026/12/photo.png");

            assertThat(result).isTrue();
            ArgumentCaptor<ListObjectsV2Request> listed = ArgumentCaptor.forClass(ListObjectsV2Request.class);
            ArgumentCaptor<DeleteObjectsRequest> batch = ArgumentCaptor.forClass(DeleteObjectsRequest.class);
            ArgumentCaptor<DeleteObjectRequest> original = ArgumentCaptor.forClass(DeleteObjectRequest.class);
            var order = inOrder(s3Client);
            order.verify(s3Client).listObjectsV2(listed.capture());
            order.verify(s3Client).deleteObjects(batch.capture());
            order.verify(s3Client).deleteObject(original.capture());
            assertThat(listed.getValue().bucket()).isEqualTo("test-bucket");
            assertThat(listed.getValue().prefix()).isEqualTo("thumbnails/");
            assertThat(listed.getValue().delimiter()).isEqualTo("/");
            assertThat(batch.getValue().bucket()).isEqualTo("test-bucket");
            assertThat(batch.getValue().delete().objects()).extracting(ObjectIdentifier::key).containsExactly(
                "thumbnails/64x64/images/2026/12/photo.png",
                "thumbnails/128x128/images/2026/12/photo.png",
                "thumbnails/32x512/images/2026/12/photo.png");
            assertThat(original.getValue().key()).isEqualTo("images/2026/12/photo.png");
            verify(s3Client, never()).headObject(any(HeadObjectRequest.class));
        }

        @Test
        @DisplayName("Should read every page of size folders and send at most 1000 keys per batch")
        void shouldReadEveryPageAndBatchByAThousand() {
            String[] firstPage = java.util.stream.IntStream.range(0, 1000)
                .mapToObj(n -> "thumbnails/" + (n + 1) + "x" + (n + 1) + "/")
                .toArray(String[]::new);
            when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(invocation -> {
                ListObjectsV2Request request = invocation.getArgument(0);
                if (request.continuationToken() == null) {
                    return folders(firstPage).toBuilder().isTruncated(true).nextContinuationToken("next").build();
                }
                assertThat(request.continuationToken()).isEqualTo("next");
                return folders("thumbnails/2048x2048/");
            });
            when(s3Client.deleteObjects(any(DeleteObjectsRequest.class)))
                .thenReturn(DeleteObjectsResponse.builder().build());
            when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
                .thenReturn(DeleteObjectResponse.builder().build());

            assertThat(service.delete("images/a.png")).isTrue();

            ArgumentCaptor<DeleteObjectsRequest> batches = ArgumentCaptor.forClass(DeleteObjectsRequest.class);
            verify(s3Client, times(2)).listObjectsV2(any(ListObjectsV2Request.class));
            verify(s3Client, times(2)).deleteObjects(batches.capture());
            assertThat(batches.getAllValues()).extracting(request -> request.delete().objects().size())
                .containsExactly(1000, 1);
            assertThat(batches.getAllValues().get(1).delete().objects().get(0).key())
                .isEqualTo("thumbnails/2048x2048/images/a.png");
        }

        @Test
        @DisplayName("Should neither list nor delete thumbnails while the thumbnail cache is disabled, as the local storage does")
        void shouldSkipThumbnailsWhenCacheIsDisabled() {
            when(thumbnailConfig.isCacheEnabled()).thenReturn(false);
            when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
                .thenReturn(DeleteObjectResponse.builder().build());

            assertThat(service.delete("images/a.png")).isTrue();

            verify(s3Client, never()).listObjectsV2(any(ListObjectsV2Request.class));
            verify(s3Client, never()).deleteObjects(any(DeleteObjectsRequest.class));
            verify(s3Client).deleteObject(any(DeleteObjectRequest.class));
        }

        @Test
        @DisplayName("Should send no batch when the thumbnail path holds no size folder")
        void shouldSendNoBatchWithoutSizeFolders() {
            when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(folders());
            when(s3Client.deleteObject(any(DeleteObjectRequest.class)))
                .thenReturn(DeleteObjectResponse.builder().build());

            assertThat(service.delete("files/report.pdf")).isTrue();

            verify(s3Client, never()).deleteObjects(any(DeleteObjectsRequest.class));
        }

        @Test
        @DisplayName("Should keep the original and return false when a thumbnail in the batch is not deleted")
        void shouldKeepOriginalWhenBatchReportsAnError() {
            when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(folders("thumbnails/64x64/"));
            when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenReturn(DeleteObjectsResponse.builder()
                .errors(S3Error.builder().key("thumbnails/64x64/images/a.png").code("AccessDenied").build())
                .build());

            assertThat(service.delete("images/a.png")).isFalse();

            verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
        }

        @Test
        @DisplayName("Should keep the original and return false when the batch is refused")
        void shouldKeepOriginalWhenBatchIsRefused() {
            when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(folders("thumbnails/64x64/"));
            when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenThrow(refusal("Batch refused"));

            assertThat(service.delete("images/a.png")).isFalse();

            verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
        }

        @Test
        @DisplayName("Should keep the original and return false when the size folders cannot be listed")
        void shouldKeepOriginalWhenListingIsRefused() {
            when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenThrow(refusal("List refused"));

            assertThat(service.delete("images/a.png")).isFalse();

            verify(s3Client, never()).deleteObjects(any(DeleteObjectsRequest.class));
            verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
        }
    }

    @Nested
    @DisplayName("exists()")
    class Exists {

        @Test
        @DisplayName("Should return true when file exists in S3")
        void shouldReturnTrueWhenFileExistsInS3() {
            when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().build());

            assertThat(service.exists("path/file.txt")).isTrue();
        }

        @Test
        @DisplayName("Should return false when file does not exist")
        void shouldReturnFalseWhenFileDoesNotExist() {
            when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(NoSuchKeyException.builder().message("Not found").build());

            assertThat(service.exists("nonexistent.txt")).isFalse();
        }

        @Test
        @DisplayName("Should return false on S3 error")
        void shouldReturnFalseOnS3Error() {
            when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(S3Exception.builder()
                    .awsErrorDetails(software.amazon.awssdk.awscore.exception.AwsErrorDetails.builder()
                        .errorMessage("Error")
                        .errorCode("InternalError")
                        .sdkHttpResponse(software.amazon.awssdk.http.SdkHttpResponse.builder()
                            .statusCode(500)
                            .build())
                        .build())
                    .message("Error")
                    .statusCode(500)
                    .build());

            assertThat(service.exists("path/file.txt")).isFalse();
        }
    }

    @Nested
    @DisplayName("getPublicUrl()")
    class GetPublicUrl {

        @Test
        @DisplayName("Should use public URL prefix when set")
        void shouldUsePublicUrlPrefixWhenSet() {
            s3Config.setPublicUrlPrefix("https://cdn.example.com");

            String url = service.getPublicUrl("images/photo.jpg");

            assertThat(url).isEqualTo("https://cdn.example.com/images/photo.jpg");
        }

        @Test
        @DisplayName("Should add trailing slash to prefix if missing")
        void shouldAddTrailingSlashToPrefixIfMissing() {
            s3Config.setPublicUrlPrefix("https://cdn.example.com");

            String url = service.getPublicUrl("path/file.txt");

            assertThat(url).isEqualTo("https://cdn.example.com/path/file.txt");
        }

        @Test
        @DisplayName("Should handle prefix ending with slash")
        void shouldHandlePrefixEndingWithSlash() {
            s3Config.setPublicUrlPrefix("https://cdn.example.com/");

            String url = service.getPublicUrl("path/file.txt");

            assertThat(url).isEqualTo("https://cdn.example.com/path/file.txt");
        }

        @Test
        @DisplayName("Should generate presigned URL when public URL prefix is null")
        void shouldGeneratePresignedUrlWhenPublicUrlPrefixIsNull() throws Exception {
            s3Config.setPublicUrlPrefix(null);

            PresignedGetObjectRequest presignedRequest = mock(PresignedGetObjectRequest.class);
            when(presignedRequest.url()).thenReturn(new URL("https://s3.amazonaws.com/test-bucket/path/file.txt?X-Amz-Signature=abc"));
            when(s3Presigner.presignGetObject(any(GetObjectPresignRequest.class)))
                .thenReturn(presignedRequest);

            String url = service.getPublicUrl("path/file.txt");

            assertThat(url).contains("test-bucket");
            assertThat(url).contains("path/file.txt");
        }

        @Test
        @DisplayName("Should generate presigned URL when public URL prefix is empty")
        void shouldGeneratePresignedUrlWhenPublicUrlPrefixIsEmpty() throws Exception {
            s3Config.setPublicUrlPrefix("");

            PresignedGetObjectRequest presignedRequest = mock(PresignedGetObjectRequest.class);
            when(presignedRequest.url()).thenReturn(new URL("https://s3.amazonaws.com/test-bucket/path/file.txt?signed=true"));
            when(s3Presigner.presignGetObject(any(GetObjectPresignRequest.class)))
                .thenReturn(presignedRequest);

            String url = service.getPublicUrl("path/file.txt");

            assertThat(url).isNotEmpty();
        }
    }

    @Nested
    @DisplayName("getThumbnail()")
    class GetThumbnail {

        @Test
        @DisplayName("Should return cached thumbnail if it exists in S3")
        void shouldReturnCachedThumbnailIfItExistsInS3() throws IOException {
            String storedPath = "images/photo.jpg";
            byte[] thumbnailData = "thumbnail bytes".getBytes();

            // Thumbnail exists
            when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(headOf(thumbnailData.length));

            // Return thumbnail data
            when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(bodyOf(thumbnailData));

            Resource result = service.getThumbnail(storedPath, 64, 64);

            assertThat(result).isNotNull();
            assertThat(result.contentLength()).isEqualTo(thumbnailData.length);
            assertThat(result.getContentAsByteArray()).isEqualTo(thumbnailData);
        }

        @Test
        @DisplayName("Should generate and store thumbnail if not cached")
        void shouldGenerateAndStoreThumbnailIfNotCached() throws IOException {
            String storedPath = "images/photo.jpg";
            byte[] imageData = "image bytes".getBytes();
            byte[] thumbnailData = "thumbnail bytes".getBytes();

            // Thumbnail does not exist, the original does
            when(s3Client.headObject(any(HeadObjectRequest.class))).thenAnswer(invocation -> {
                HeadObjectRequest head = invocation.getArgument(0);
                if (head.key().startsWith("thumbnails/")) {
                    throw NoSuchKeyException.builder().message("Not found").build();
                }
                return headOf(imageData.length);
            });

            // Return original image
            AtomicBoolean originalClosed = new AtomicBoolean();
            when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(bodyOf(imageData, originalClosed));

            // Mock thumbnail generation
            ProcessedImage thumbnail = new ProcessedImage(thumbnailData, "image/jpeg", 64, 64);
            when(imageProcessingService.generateThumbnail(any(InputStream.class), anyInt(), anyInt()))
                .thenAnswer(invocation -> {
                    InputStream original = invocation.getArgument(0);
                    assertThat(original.readAllBytes()).isEqualTo(imageData);
                    return thumbnail;
                });

            // Mock storing thumbnail
            when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

            Resource result = service.getThumbnail(storedPath, 64, 64);

            assertThat(result).isNotNull();
            verify(s3Client).putObject(any(PutObjectRequest.class), any(RequestBody.class));
            assertThat(originalClosed)
                .as("the stream of the original is closed once the thumbnail is made")
                .isTrue();
        }

        @Test
        @DisplayName("Should verify correct thumbnail PutObjectRequest is created")
        void shouldVerifyCorrectThumbnailPutObjectRequest() throws IOException {
            String storedPath = "images/photo.jpg";
            byte[] imageData = "image bytes".getBytes();
            byte[] thumbnailData = "thumbnail bytes".getBytes();

            // Thumbnail does not exist, the original does
            when(s3Client.headObject(any(HeadObjectRequest.class))).thenAnswer(invocation -> {
                HeadObjectRequest head = invocation.getArgument(0);
                if (head.key().startsWith("thumbnails/")) {
                    throw NoSuchKeyException.builder().message("Not found").build();
                }
                return headOf(imageData.length);
            });

            // Return original image
            AtomicBoolean originalClosed = new AtomicBoolean();
            when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(bodyOf(imageData, originalClosed));

            // Mock thumbnail generation
            ProcessedImage thumbnail = new ProcessedImage(thumbnailData, "image/jpeg", 128, 128);
            when(imageProcessingService.generateThumbnail(any(InputStream.class), anyInt(), anyInt()))
                .thenAnswer(invocation -> {
                    InputStream original = invocation.getArgument(0);
                    assertThat(original.readAllBytes()).isEqualTo(imageData);
                    return thumbnail;
                });

            // Mock storing thumbnail
            when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

            service.getThumbnail(storedPath, 128, 128);

            // Verify the thumbnail was stored with the correct key
            ArgumentCaptor<PutObjectRequest> captor = ArgumentCaptor.forClass(PutObjectRequest.class);
            verify(s3Client).putObject(captor.capture(), any(RequestBody.class));
            PutObjectRequest putRequest = captor.getValue();
            assertThat(putRequest.key()).isEqualTo("thumbnails/128x128/images/photo.jpg");
            assertThat(putRequest.contentType()).isEqualTo("image/jpeg");
            assertThat(putRequest.contentLength()).isEqualTo(thumbnailData.length);
        }
    }

    @Nested
    @DisplayName("getThumbnailUrl()")
    class GetThumbnailUrl {

        @Test
        @DisplayName("Should build thumbnail URL using public URL prefix")
        void shouldBuildThumbnailUrlUsingPublicUrlPrefix() {
            s3Config.setPublicUrlPrefix("https://cdn.example.com");

            String url = service.getThumbnailUrl("images/photo.jpg", 128, 128);

            assertThat(url).isEqualTo("https://cdn.example.com/thumbnails/128x128/images/photo.jpg");
        }
    }

    @Nested
    @DisplayName("cleanup()")
    class Cleanup {

        @Test
        @DisplayName("Should close S3 client and presigner on cleanup")
        void shouldCloseS3ClientAndPresignerOnCleanup() {
            service.init();

            service.cleanup();

            verify(s3Client).close();
            verify(s3Presigner).close();
        }

        @Test
        @DisplayName("Should do nothing on cleanup when no client was ever built")
        void shouldDoNothingOnCleanupWhenNoClientWasBuilt() {
            service.cleanup();

            verify(s3Client, never()).close();
            verify(s3Presigner, never()).close();
        }
    }
}
