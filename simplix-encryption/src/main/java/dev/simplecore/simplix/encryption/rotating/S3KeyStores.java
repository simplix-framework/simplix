package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import org.springframework.util.StringUtils;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;

/**
 * Makes an {@link S3KeyStore} with a client of its own. {@link KeyStores} does not do it itself, since a
 * file store runs without the AWS SDK.
 */
final class S3KeyStores {

    private S3KeyStores() {
    }

    static KeyStore create(Rotating settings) {
        Rotating.S3 s3 = settings.getS3();
        return new S3KeyStore(client(s3), s3.getBucket(), settings.getPollTimeout());
    }

    static S3Client client(Rotating.S3 s3) {
        var builder = S3Client.builder()
                .credentialsProvider(credentials(s3))
                .region(Region.of(s3.getRegion()))
                .forcePathStyle(s3.isPathStyleAccess())
                // Older SDK versions compare the ETag of a write with the MD5 of its content. A server that
                // encrypts may answer another ETag, and the SDK then repeats a write that has succeeded.
                // A new key does not need the check, since it is read back and compared before a record
                // names it. The setting also ends the checksum of reads, and in newer versions that of writes
                .serviceConfiguration(configuration -> configuration.checksumValidationEnabled(false));
        if (StringUtils.hasText(s3.getEndpoint())) {
            builder.endpointOverride(URI.create(s3.getEndpoint()));
        }
        return builder.build();
    }

    private static AwsCredentialsProvider credentials(Rotating.S3 s3) {
        return switch (s3.getCredentials()) {
            case STATIC -> StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(s3.getAccessKey(), s3.getSecretKey()));
            // Closed with the client, so never the shared instance of create()
            case CHAIN -> DefaultCredentialsProvider.builder().build();
        };
    }
}
