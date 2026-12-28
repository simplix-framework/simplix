package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.identity.spi.IdentityProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ServiceClientConfiguration;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

/** What the client is built with. Building it contacts nothing. */
class S3KeyStoresTest {

    private final Rotating.S3 s3 = new Rotating.S3();

    @Test
    void staticCredentialsAreThoseOfTheSettings() {
        s3.setEndpoint("http://127.0.0.1:9000");
        s3.setRegion("ap-northeast-2");
        s3.setAccessKey("access");
        s3.setSecretKey("secret");

        try (S3Client client = S3KeyStores.client(s3)) {
            S3ServiceClientConfiguration built = client.serviceClientConfiguration();
            assertThat(built.endpointOverride()).contains(URI.create("http://127.0.0.1:9000"));
            assertThat(built.region()).isEqualTo(Region.of("ap-northeast-2"));
            assertThat(built.credentialsProvider()).isInstanceOf(StaticCredentialsProvider.class);
            assertThat(((AwsCredentialsProvider) built.credentialsProvider()).resolveCredentials())
                    .satisfies(credentials -> {
                        assertThat(credentials.accessKeyId()).isEqualTo("access");
                        assertThat(credentials.secretAccessKey()).isEqualTo("secret");
                    });
        }
    }

    @Test
    void aBlankEndpointIsAws() {
        s3.setEndpoint(" ");
        s3.setCredentials(Rotating.Credentials.CHAIN);

        try (S3Client client = S3KeyStores.client(s3)) {
            assertThat(client.serviceClientConfiguration().endpointOverride()).isEmpty();
        }
    }

    @Test
    void eachChainIsAProviderOfItsOwn() {
        s3.setCredentials(Rotating.Credentials.CHAIN);

        try (S3Client first = S3KeyStores.client(s3); S3Client second = S3KeyStores.client(s3)) {
            IdentityProvider<?> provider = first.serviceClientConfiguration().credentialsProvider();
            assertThat(provider).isInstanceOf(DefaultCredentialsProvider.class)
                    .isNotSameAs(second.serviceClientConfiguration().credentialsProvider());
        }
    }
}
