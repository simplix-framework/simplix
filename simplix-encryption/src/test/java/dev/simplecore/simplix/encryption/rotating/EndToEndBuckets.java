package dev.simplecore.simplix.encryption.rotating;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Buckets of one test on the server that the variables of {@link S3KeyStoreEndToEndTest} name, removed
 * with every object version when closed.
 */
class EndToEndBuckets implements AutoCloseable {

    static final String ENDPOINT = System.getenv("SIMPLIX_S3_E2E_ENDPOINT");
    static final String ACCESS_KEY = System.getenv("SIMPLIX_S3_E2E_ACCESS_KEY");
    static final String SECRET_KEY = System.getenv("SIMPLIX_S3_E2E_SECRET_KEY");

    private final List<String> buckets = new ArrayList<>();
    private final S3Client client = S3Client.builder()
            .endpointOverride(URI.create(ENDPOINT))
            .region(Region.US_EAST_1)
            .forcePathStyle(true)
            .credentialsProvider(StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
            .build();

    S3Client client() {
        return client;
    }

    /** @return the name of a new bucket as a {@link S3KeyStore} needs it */
    String createForKeys() {
        String name = create();
        enableVersioning(name);
        enableEncryption(name);
        return name;
    }

    String create() {
        String name = "e2e-" + UUID.randomUUID().toString().substring(0, 8);
        client.createBucket(request -> request.bucket(name));
        buckets.add(name);
        return name;
    }

    void enableVersioning(String name) {
        client.putBucketVersioning(request -> request.bucket(name)
                .versioningConfiguration(configuration -> configuration.status(BucketVersioningStatus.ENABLED)));
    }

    void enableEncryption(String name) {
        client.putBucketEncryption(request -> request.bucket(name)
                .serverSideEncryptionConfiguration(configuration -> configuration.rules(rule -> rule
                        .applyServerSideEncryptionByDefault(byDefault -> byDefault
                                .sseAlgorithm(ServerSideEncryption.AES256)))));
    }

    @Override
    public void close() {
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
}
