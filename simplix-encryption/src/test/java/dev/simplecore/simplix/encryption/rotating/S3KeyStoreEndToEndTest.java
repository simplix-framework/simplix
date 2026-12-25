package dev.simplecore.simplix.encryption.rotating;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs the {@link KeyStore} contract against a real S3 compatible server. It is skipped unless
 * {@code SIMPLIX_S3_E2E_ENDPOINT} is set, together with {@code SIMPLIX_S3_E2E_ACCESS_KEY} and
 * {@code SIMPLIX_S3_E2E_SECRET_KEY}. Each test has its own versioned SSE-S3 bucket, removed with
 * every object version afterwards.
 * <p>
 * Example with RustFS:
 * <pre>
 * docker run -d -p 127.0.0.1:19600:9000 -e RUSTFS_ACCESS_KEY=e2eaccesskey \
 *   -e RUSTFS_SECRET_KEY=e2esecretkey1234 -e RUSTFS_SSE_S3_MASTER_KEY="$(openssl rand -base64 32)" \
 *   rustfs/rustfs
 * SIMPLIX_S3_E2E_ENDPOINT=http://127.0.0.1:19600 SIMPLIX_S3_E2E_ACCESS_KEY=e2eaccesskey \
 *   SIMPLIX_S3_E2E_SECRET_KEY=e2esecretkey1234 \
 *   ./gradlew :simplix-encryption:test --tests '*S3KeyStoreEndToEndTest'
 * </pre>
 */
@EnabledIfEnvironmentVariable(named = "SIMPLIX_S3_E2E_ENDPOINT", matches = ".+")
class S3KeyStoreEndToEndTest extends KeyStoreContract {

    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    private final List<String> buckets = new ArrayList<>();
    private S3Client client;
    private String bucket;
    private S3KeyStore store;

    @BeforeEach
    void setUp() {
        client = S3Client.builder()
                .endpointOverride(URI.create(System.getenv("SIMPLIX_S3_E2E_ENDPOINT")))
                .region(Region.US_EAST_1)
                .forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        System.getenv("SIMPLIX_S3_E2E_ACCESS_KEY"),
                        System.getenv("SIMPLIX_S3_E2E_SECRET_KEY"))))
                .build();
        bucket = createBucket();
        enableVersioning(bucket);
        enableEncryption(bucket);
        store = new S3KeyStore(client, bucket, TIMEOUT);
    }

    @AfterEach
    void removeBuckets() {
        if (client == null) {
            return;
        }
        for (String created : buckets) {
            client.listObjectVersionsPaginator(request -> request.bucket(created)).forEach(page -> {
                page.versions().forEach(version -> client.deleteObject(request -> request
                        .bucket(created).key(version.key()).versionId(version.versionId())));
                page.deleteMarkers().forEach(marker -> client.deleteObject(request -> request
                        .bucket(created).key(marker.key()).versionId(marker.versionId())));
            });
            client.deleteBucket(request -> request.bucket(created));
        }
        client.close();
    }

    @Override
    KeyStore store() {
        return store;
    }

    @Override
    void writeRawRecord(String purpose, String content) {
        client.putObject(request -> request.bucket(bucket).key("keys/" + purpose + "/version"),
                RequestBody.fromString(content));
    }

    @Test
    void verifyAcceptsAVersionedEncryptedBucket() {
        assertThatCode(store::verify).doesNotThrowAnyException();
    }

    @Test
    void verifyRefusesABucketWithoutVersioning() {
        String unversioned = createBucket();
        enableEncryption(unversioned);

        assertThatThrownBy(new S3KeyStore(client, unversioned, TIMEOUT)::verify)
                .isInstanceOf(KeyStoreException.class)
                .hasMessageContaining(unversioned)
                .hasMessageContaining("versioning");
    }

    @Test
    void verifyRefusesABucketWithoutDefaultEncryption() {
        String unencrypted = createBucket();
        enableVersioning(unencrypted);

        assertThatThrownBy(new S3KeyStore(client, unencrypted, TIMEOUT)::verify)
                .isInstanceOf(KeyStoreException.class)
                .hasMessageContaining(unencrypted)
                .hasMessageContaining("default encryption");
    }

    @Test
    void verifyRefusesAMissingBucket() {
        String missing = "e2e-missing-" + UUID.randomUUID().toString().substring(0, 8);

        assertThatThrownBy(new S3KeyStore(client, missing, TIMEOUT)::verify)
                .isInstanceOf(KeyStoreException.class)
                .hasMessageContaining(missing)
                .hasMessageContaining("does not exist");
    }

    private String createBucket() {
        String name = "e2e-" + UUID.randomUUID().toString().substring(0, 8);
        client.createBucket(request -> request.bucket(name));
        buckets.add(name);
        return name;
    }

    private void enableVersioning(String name) {
        client.putBucketVersioning(request -> request.bucket(name)
                .versioningConfiguration(configuration -> configuration.status(BucketVersioningStatus.ENABLED)));
    }

    private void enableEncryption(String name) {
        client.putBucketEncryption(request -> request.bucket(name)
                .serverSideEncryptionConfiguration(configuration -> configuration.rules(rule -> rule
                        .applyServerSideEncryptionByDefault(byDefault -> byDefault
                                .sseAlgorithm(ServerSideEncryption.AES256)))));
    }
}
