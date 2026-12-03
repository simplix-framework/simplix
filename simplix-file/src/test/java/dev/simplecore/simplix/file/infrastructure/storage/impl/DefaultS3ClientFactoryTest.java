package dev.simplecore.simplix.file.infrastructure.storage.impl;

import dev.simplecore.simplix.file.config.StorageProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("DefaultS3ClientFactory credentials")
class DefaultS3ClientFactoryTest {

    private final DefaultS3ClientFactory factory = new DefaultS3ClientFactory();

    @Test
    @DisplayName("Should sign with the keys of the settings under static")
    void shouldSignWithTheKeysUnderStatic() {
        StorageProperties.S3StorageConfig config = S3TestSupport.completeConfig();
        config.setAccessKey("a");
        config.setSecretKey("s");

        AwsCredentialsProvider credentials = factory.createCredentials(config);

        assertThat(credentials).isInstanceOf(StaticCredentialsProvider.class);
        assertThat(credentials.resolveCredentials().accessKeyId()).isEqualTo("a");
        assertThat(credentials.resolveCredentials().secretAccessKey()).isEqualTo("s");
    }

    @Test
    @DisplayName("Should build a new default chain of its own per call under chain")
    @SuppressWarnings("deprecation") // create() is the shared instance the factory must not hand out
    void shouldUseANewDefaultChainUnderChain() {
        StorageProperties.S3StorageConfig config = S3TestSupport.completeConfig();
        config.setAccessKey(null);
        config.setSecretKey(null);
        config.setCredentials(StorageProperties.S3Credentials.CHAIN);

        AwsCredentialsProvider first = factory.createCredentials(config);
        AwsCredentialsProvider second = factory.createCredentials(config);

        assertThat(first).isInstanceOf(DefaultCredentialsProvider.class);
        assertThat(second).isInstanceOf(DefaultCredentialsProvider.class);
        assertThat(first).isNotSameAs(second);
        assertThat(first).isNotSameAs(DefaultCredentialsProvider.create());
        ((DefaultCredentialsProvider) first).close();
        ((DefaultCredentialsProvider) second).close();
    }
}
