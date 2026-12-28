package dev.simplecore.simplix.encryption.rotating;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;

import java.time.Duration;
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

    private EndToEndBuckets buckets;
    private String bucket;
    private S3KeyStore store;

    @BeforeEach
    void setUp() {
        buckets = new EndToEndBuckets();
        bucket = buckets.createForKeys();
        store = new S3KeyStore(buckets.client(), bucket, TIMEOUT);
    }

    @AfterEach
    void removeBuckets() {
        if (buckets != null) {
            buckets.close();
        }
    }

    @Override
    KeyStore store() {
        return store;
    }

    @Override
    void writeRawRecord(String purpose, String content) {
        buckets.client().putObject(request -> request.bucket(bucket).key("keys/" + purpose + "/version")
                        .checksumAlgorithm(ChecksumAlgorithm.CRC32),
                RequestBody.fromString(content));
    }

    @Test
    void verifyAcceptsAVersionedEncryptedBucket() {
        assertThatCode(store::verify).doesNotThrowAnyException();
    }

    @Test
    void verifyRefusesABucketWithoutVersioning() {
        String unversioned = buckets.create();
        buckets.enableEncryption(unversioned);

        assertThatThrownBy(new S3KeyStore(buckets.client(), unversioned, TIMEOUT)::verify)
                .isInstanceOf(KeyStoreException.class)
                .hasMessageContaining(unversioned)
                .hasMessageContaining("versioning");
    }

    @Test
    void verifyRefusesABucketWithoutDefaultEncryption() {
        String unencrypted = buckets.create();
        buckets.enableVersioning(unencrypted);

        assertThatThrownBy(new S3KeyStore(buckets.client(), unencrypted, TIMEOUT)::verify)
                .isInstanceOf(KeyStoreException.class)
                .hasMessageContaining(unencrypted)
                .hasMessageContaining("default encryption");
    }

    @Test
    void verifyRefusesAMissingBucket() {
        String missing = "e2e-missing-" + UUID.randomUUID().toString().substring(0, 8);

        assertThatThrownBy(new S3KeyStore(buckets.client(), missing, TIMEOUT)::verify)
                .isInstanceOf(KeyStoreException.class)
                .hasMessageContaining(missing)
                .hasMessageContaining("does not exist");
    }
}
