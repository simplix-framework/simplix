package dev.simplecore.simplix.file.infrastructure.storage.impl;

import dev.simplecore.simplix.file.config.FileProperties;
import dev.simplecore.simplix.file.config.PropertiesStorageConfigurationSource;
import dev.simplecore.simplix.file.config.StorageProperties;
import dev.simplecore.simplix.file.infrastructure.storage.PresignedUpload;
import dev.simplecore.simplix.file.infrastructure.storage.StoredFileInfo;
import dev.simplecore.simplix.file.infrastructure.storage.StoredObjectInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.Resource;
import org.springframework.util.unit.DataSize;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.DeleteBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the S3 operations against a real S3 compatible server, once with {@code credentials=static}
 * and once with {@code credentials=chain}. It is skipped unless {@code SIMPLIX_S3_E2E_ENDPOINT} is
 * set, together with {@code SIMPLIX_S3_E2E_ACCESS_KEY} and {@code SIMPLIX_S3_E2E_SECRET_KEY}. Under
 * {@code chain} the keys reach the SDK default chain through the {@code aws.accessKeyId} and
 * {@code aws.secretAccessKey} system properties. The bucket is created by the service, named per
 * test, and removed with its objects afterwards.
 * <p>
 * Example with RustFS:
 * <pre>
 * docker run -d -p 127.0.0.1:19000:9000 -e RUSTFS_ACCESS_KEY=e2eaccesskey \
 *   -e RUSTFS_SECRET_KEY=e2esecretkey1234 -v /some/dir:/data rustfs/rustfs
 * SIMPLIX_S3_E2E_ENDPOINT=http://127.0.0.1:19000 SIMPLIX_S3_E2E_ACCESS_KEY=e2eaccesskey \
 *   SIMPLIX_S3_E2E_SECRET_KEY=e2esecretkey1234 ./gradlew :simplix-file:test --tests '*S3EndToEndTest*'
 * </pre>
 */
@EnabledIfEnvironmentVariable(named = "SIMPLIX_S3_E2E_ENDPOINT", matches = ".+")
@DisplayName("S3FileStorageService against a real S3 compatible server")
class S3EndToEndTest {

    private static final int MB = 1024 * 1024;
    private static final String ACCESS_KEY_PROPERTY = "aws.accessKeyId";
    private static final String SECRET_KEY_PROPERTY = "aws.secretAccessKey";

    @Nested
    @DisplayName("credentials=static")
    class StaticCredentials extends Cases {

        @Override
        void applyCredentials(StorageProperties.S3StorageConfig s3) {
            s3.setAccessKey(System.getenv("SIMPLIX_S3_E2E_ACCESS_KEY"));
            s3.setSecretKey(System.getenv("SIMPLIX_S3_E2E_SECRET_KEY"));
        }
    }

    @Nested
    @DisplayName("credentials=chain")
    class ChainCredentials extends Cases {

        private String previousAccessKey;
        private String previousSecretKey;

        @Override
        void applyCredentials(StorageProperties.S3StorageConfig s3) {
            s3.setCredentials(StorageProperties.S3Credentials.CHAIN);
            previousAccessKey = System.getProperty(ACCESS_KEY_PROPERTY);
            previousSecretKey = System.getProperty(SECRET_KEY_PROPERTY);
            System.setProperty(ACCESS_KEY_PROPERTY, System.getenv("SIMPLIX_S3_E2E_ACCESS_KEY"));
            System.setProperty(SECRET_KEY_PROPERTY, System.getenv("SIMPLIX_S3_E2E_SECRET_KEY"));
        }

        @AfterEach
        void restoreSystemProperties() {
            restore(ACCESS_KEY_PROPERTY, previousAccessKey);
            restore(SECRET_KEY_PROPERTY, previousSecretKey);
        }

        private static void restore(String name, String previous) {
            if (previous == null) {
                System.clearProperty(name);
            } else {
                System.setProperty(name, previous);
            }
        }
    }

    abstract static class Cases {

        private final HttpClient http = HttpClient.newHttpClient();
        private StorageProperties.S3StorageConfig s3;
        private S3FileStorageService service;

        abstract void applyCredentials(StorageProperties.S3StorageConfig s3);

        @BeforeEach
        void setUp() {
            StorageProperties properties = new StorageProperties();
            s3 = properties.getS3();
            s3.setEndpoint(System.getenv("SIMPLIX_S3_E2E_ENDPOINT"));
            s3.setBucket("e2e-" + UUID.randomUUID().toString().substring(0, 8));
            s3.setMultipartPartSize(DataSize.ofMegabytes(5));
            applyCredentials(s3);
            service = new S3FileStorageService(
                new PropertiesStorageConfigurationSource(properties), new FileProperties(), null, new DefaultS3ClientFactory());
            service.init();
            assertThat(service.isConfigured()).isTrue();
        }

        @AfterEach
        void removeBucket() {
            if (service == null) {
                return;
            }
            service.cleanup();
            StorageProperties.S3StorageConfig admin = s3.copy();
            admin.setCredentials(StorageProperties.S3Credentials.STATIC);
            admin.setAccessKey(System.getenv("SIMPLIX_S3_E2E_ACCESS_KEY"));
            admin.setSecretKey(System.getenv("SIMPLIX_S3_E2E_SECRET_KEY"));
            DefaultS3ClientFactory factory = new DefaultS3ClientFactory();
            try (S3Client client = factory.createClient(admin, factory.createCredentials(admin))) {
                String bucket = admin.getBucket();
                client.listMultipartUploads(ListMultipartUploadsRequest.builder().bucket(bucket).build())
                    .uploads().forEach(upload -> client.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                        .bucket(bucket).key(upload.key()).uploadId(upload.uploadId()).build()));
                client.listObjectsV2Paginator(ListObjectsV2Request.builder().bucket(bucket).build())
                    .contents().forEach(object -> client.deleteObject(DeleteObjectRequest.builder()
                        .bucket(bucket).key(object.key()).build()));
                client.deleteBucket(DeleteBucketRequest.builder().bucket(bucket).build());
            } catch (NoSuchBucketException ignored) {
                // The service never created it.
            }
        }

        @Test
        @DisplayName("Should store a multipart file and describe it with the same SHA-256")
        void shouldStoreMultipartAndDescribe() {
            long size = 12L * MB + 7;

            StoredFileInfo stored = service.store(new GeneratedBytes(size), "big.bin", "application/octet-stream", "e2e");
            StoredObjectInfo info = service.describe(stored.storedPath());

            assertThat(stored.checksum()).isEqualTo(GeneratedBytes.sha256Hex(size));
            assertThat(info.size()).isEqualTo(size);
            assertThat(info.checksum()).isEqualTo(stored.checksum());
            assertThat(service.describe(stored.storedPath(), false).size()).isEqualTo(size);
            assertThat(service.delete(stored.storedPath())).isTrue();
            assertThat(service.exists(stored.storedPath())).isFalse();
        }

        @Test
        @DisplayName("Should accept a presigned PUT of the signed length and refuse any other body")
        void shouldHonourPresignedPut() throws Exception {
            byte[] body = new byte[3 * MB + 5];
            for (int i = 0; i < body.length; i++) {
                body[i] = GeneratedBytes.byteAt(i);
            }
            PresignedUpload ticket = service.createDirectUpload(
                "e2e", "model.bin", "application/octet-stream", body.length, Duration.ofMinutes(5));

            HttpResponse<String> ok = put(ticket, body);

            assertThat(ok.statusCode()).as("PUT with the signed body: %s", ok.body()).isEqualTo(200);
            StoredObjectInfo info = service.describe(ticket.storedPath());
            assertThat(info.size()).isEqualTo(body.length);
            assertThat(info.checksum()).isEqualTo(GeneratedBytes.sha256Hex(body.length));

            PresignedUpload second = service.createDirectUpload(
                "e2e", "model.bin", "application/octet-stream", body.length, Duration.ofMinutes(5));
            HttpResponse<String> shorter = put(second, new byte[body.length - 1]);
            assertThat(shorter.statusCode()).as("a body of another length").isGreaterThanOrEqualTo(400);
            assertThat(service.exists(second.storedPath())).isFalse();

            PresignedUpload third = service.createDirectUpload(
                "e2e", "model.bin", "application/octet-stream", body.length, Duration.ofMinutes(5));
            HttpResponse<String> otherType = putWithHeader(third, body, "content-type", "text/plain");
            assertThat(otherType.statusCode()).as("a body of another content type").isGreaterThanOrEqualTo(400);
            assertThat(service.exists(third.storedPath())).isFalse();
        }

        @Test
        @DisplayName("Should answer a download URL with the chosen file name")
        void shouldDownloadUnderChosenName() throws Exception {
            StoredFileInfo stored = service.store(
                new ByteArrayInputStream("hello".getBytes()), "a.txt", "text/plain", "e2e");

            String url = service.getDownloadUrl(stored.storedPath(), Duration.ofMinutes(2),
                "\uC2A4\uD14C\uC774\uC9C0 \"v1\".txt");
            HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("hello");
            assertThat(response.headers().firstValue("content-disposition")).hasValueSatisfying(value ->
                assertThat(value).startsWith("attachment;")
                    .contains("filename*=UTF-8''%EC%8A%A4%ED%85%8C%EC%9D%B4%EC%A7%80%20%22v1%22.txt"));
        }

        @Test
        @DisplayName("Should retrieve an object as a stream and read a range from where a skip ended")
        void shouldRetrieveAsStreamAndReadRange() throws Exception {
            long size = 6L * MB + 11;
            StoredFileInfo stored = service.store(new GeneratedBytes(size), "clip.mp4", "video/mp4", "e2e");

            Resource resource = service.retrieve(stored.storedPath());

            assertThat(resource.contentLength()).isEqualTo(size);
            assertThat(resource.lastModified()).isPositive();
            try (InputStream whole = resource.getInputStream()) {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = whole.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
                assertThat(HexFormat.of().formatHex(digest.digest())).isEqualTo(stored.checksum());
            }

            long start = 5L * MB + 3;
            try (InputStream ranged = resource.getInputStream()) {
                assertThat(ranged.skip(start)).isEqualTo(start);
                byte[] head = ranged.readNBytes(1024);
                for (int i = 0; i < head.length; i++) {
                    assertThat(head[i]).as("byte %d", start + i).isEqualTo(GeneratedBytes.byteAt(start + i));
                }
            }
            try (InputStream tail = resource.getInputStream()) {
                tail.skip(size - 5);
                byte[] last = tail.readAllBytes();
                assertThat(last).hasSize(5);
                assertThat(last[4]).isEqualTo(GeneratedBytes.byteAt(size - 1));
            }

            // The service still works after a response was aborted before its end.
            assertThat(service.exists(stored.storedPath())).isTrue();
        }

        @Test
        @DisplayName("Should store the Cache-Control of the ticket on the object and refuse a PUT without that header")
        void shouldFixCacheControlOfDirectUpload() throws Exception {
            byte[] body = new byte[64 * 1024];
            for (int i = 0; i < body.length; i++) {
                body[i] = GeneratedBytes.byteAt(i);
            }
            PresignedUpload ticket = service.createDirectUpload(
                "e2e", "clip.mp4", "video/mp4", body.length, Duration.ofMinutes(5), "private, no-store");

            HttpResponse<String> ok = put(ticket, body);

            assertThat(ok.statusCode()).as("PUT with the signed headers: %s", ok.body()).isEqualTo(200);
            String url = service.getDownloadUrl(ticket.storedPath(), Duration.ofMinutes(2), null);
            HttpResponse<Void> get = http.send(
                HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.discarding());
            assertThat(get.statusCode()).isEqualTo(200);
            assertThat(get.headers().firstValue("cache-control")).hasValue("private, no-store");
            assertThat(headCacheControl(ticket.storedPath())).isEqualTo("private, no-store");

            PresignedUpload second = service.createDirectUpload(
                "e2e", "clip.mp4", "video/mp4", body.length, Duration.ofMinutes(5), "private, no-store");
            HttpResponse<String> omitted = putWithHeader(second, body, "cache-control", null);
            assertThat(omitted.statusCode()).as("a PUT without the signed cache-control").isGreaterThanOrEqualTo(400);
            assertThat(service.exists(second.storedPath())).isFalse();

            PresignedUpload third = service.createDirectUpload(
                "e2e", "clip.mp4", "video/mp4", body.length, Duration.ofMinutes(5), "private, no-store");
            HttpResponse<String> other = putWithHeader(third, body, "cache-control", "public, max-age=31536000");
            assertThat(other.statusCode()).as("a PUT with another cache-control").isGreaterThanOrEqualTo(400);
            assertThat(service.exists(third.storedPath())).isFalse();

            PresignedUpload plain = service.createDirectUpload(
                "e2e", "clip.mp4", "video/mp4", body.length, Duration.ofMinutes(5));
            assertThat(put(plain, body).statusCode()).isEqualTo(200);
            assertThat(headCacheControl(plain.storedPath())).isNull();
        }

        @Test
        @DisplayName("Should accept one PUT per ticket: refuse a second PUT to the same URL and a PUT without if-none-match")
        void shouldAcceptOnePutPerTicket() throws Exception {
            byte[] body = new byte[64 * 1024];
            for (int i = 0; i < body.length; i++) {
                body[i] = GeneratedBytes.byteAt(i);
            }
            byte[] replacement = new byte[body.length];

            PresignedUpload ticket = service.createDirectUpload(
                "e2e-test", "clip.mp4", "video/mp4", body.length, Duration.ofMinutes(5), "private, no-store");
            assertThat(ticket.headers()).containsEntry("if-none-match", "*");

            HttpResponse<String> first = put(ticket, body);
            assertThat(first.statusCode()).as("first PUT with the signed headers: %s", first.body()).isEqualTo(200);

            HttpResponse<String> second = put(ticket, replacement);
            assertThat(second.statusCode()).as("second PUT to the same URL: %s", second.body()).isEqualTo(412);
            assertThat(service.describe(ticket.storedPath()).checksum())
                .as("the object of the first PUT is still the stored one")
                .isEqualTo(GeneratedBytes.sha256Hex(body.length));

            // The condition is on the object, not on the ticket: once the object is deleted, the
            // ticket creates it again until it expires.
            assertThat(service.delete(ticket.storedPath())).isTrue();
            assertThat(put(ticket, replacement).statusCode()).as("PUT after the object was deleted").isEqualTo(200);

            PresignedUpload unsent = service.createDirectUpload(
                "e2e-test", "clip.mp4", "video/mp4", body.length, Duration.ofMinutes(5), "private, no-store");
            HttpResponse<String> omitted = putWithHeader(unsent, body, "if-none-match", null);
            assertThat(omitted.statusCode()).as("a PUT without the signed if-none-match: %s", omitted.body())
                .isEqualTo(403);
            assertThat(service.exists(unsent.storedPath())).isFalse();

            PresignedUpload plain = service.createDirectUpload(
                "e2e-test", "clip.mp4", "video/mp4", body.length, Duration.ofMinutes(5));
            assertThat(plain.headers()).containsEntry("if-none-match", "*");
            assertThat(put(plain, body).statusCode()).isEqualTo(200);
            assertThat(put(plain, replacement).statusCode()).as("second PUT of a ticket without a Cache-Control")
                .isEqualTo(412);
            assertThat(putWithHeader(service.createDirectUpload(
                "e2e-test", "clip.mp4", "video/mp4", body.length, Duration.ofMinutes(5)), body, "if-none-match", null)
                .statusCode()).as("a PUT without if-none-match of a ticket without a Cache-Control").isEqualTo(403);
        }

        private String headCacheControl(String storedPath) {
            StorageProperties.S3StorageConfig admin = s3.copy();
            admin.setCredentials(StorageProperties.S3Credentials.STATIC);
            admin.setAccessKey(System.getenv("SIMPLIX_S3_E2E_ACCESS_KEY"));
            admin.setSecretKey(System.getenv("SIMPLIX_S3_E2E_SECRET_KEY"));
            DefaultS3ClientFactory factory = new DefaultS3ClientFactory();
            try (S3Client client = factory.createClient(admin, factory.createCredentials(admin))) {
                return client.headObject(HeadObjectRequest.builder()
                    .bucket(admin.getBucket()).key(storedPath).build()).cacheControl();
            }
        }

        private HttpResponse<String> put(PresignedUpload ticket, byte[] body) throws Exception {
            return putWithHeader(ticket, body, null, null);
        }

        private HttpResponse<String> putWithHeader(PresignedUpload ticket, byte[] body, String overrideName,
                                                   String overrideValue) throws Exception {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(ticket.url()))
                .method(ticket.method(), HttpRequest.BodyPublishers.ofByteArray(body));
            ticket.headers().forEach((name, value) -> {
                // The HTTP client sets content-length from the body itself.
                if (!"content-length".equals(name) && !name.equals(overrideName)) {
                    request.header(name, value);
                }
            });
            // A null value leaves the header out.
            if (overrideName != null && overrideValue != null) {
                request.header(overrideName, overrideValue);
            }
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
