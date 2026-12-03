package dev.simplecore.simplix.file.infrastructure.storage.impl;

import dev.simplecore.simplix.file.config.StorageProperties;
import dev.simplecore.simplix.file.infrastructure.exception.StorageException;
import dev.simplecore.simplix.file.infrastructure.storage.impl.S3TestSupport.MutableSource;
import dev.simplecore.simplix.file.infrastructure.storage.impl.S3TestSupport.RecordingFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("S3FileStorageService credentials")
class S3CredentialsTest {

    private static StorageProperties.S3StorageConfig chainConfig() {
        StorageProperties.S3StorageConfig config = S3TestSupport.completeConfig();
        config.setAccessKey(null);
        config.setSecretKey(null);
        config.setCredentials(StorageProperties.S3Credentials.CHAIN);
        return config;
    }

    /** A provider that counts how often it is closed. */
    static final class ClosableProvider implements AwsCredentialsProvider, AutoCloseable {
        final AtomicInteger closes = new AtomicInteger();

        @Override
        public AwsCredentials resolveCredentials() {
            throw SdkClientException.create("Unable to load credentials from any of the providers in the chain");
        }

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }

    @Test
    @DisplayName("Should report keys set together with the chain as not configured, without building clients")
    void shouldReportConflictingKeysUnderChain() {
        StorageProperties.S3StorageConfig config = chainConfig();
        config.setAccessKey("a");
        RecordingFactory factory = new RecordingFactory(() -> mock(S3Presigner.class));
        S3FileStorageService service = S3TestSupport.service(new MutableSource(config), factory);

        assertThat(service.isConfigured()).isFalse();
        assertThatThrownBy(() -> service.exists("a"))
            .isInstanceOf(StorageException.class)
            .hasMessageContaining("access-key")
            .hasMessageContaining("credentials=chain")
            .satisfies(e -> assertThat(((StorageException) e).getErrorCode())
                .isEqualTo(StorageException.StorageErrorCode.NOT_CONFIGURED));
        assertThat(factory.builds.get()).isZero();
        assertThat(factory.credentials).isEmpty();
    }

    @Test
    @DisplayName("Should build under chain without keys and share one provider between client and presigner")
    void shouldBuildUnderChainWithoutKeys() {
        RecordingFactory factory = new RecordingFactory(() -> mock(S3Presigner.class));
        S3FileStorageService service = S3TestSupport.service(new MutableSource(chainConfig()), factory);

        assertThat(service.isConfigured()).isTrue();
        assertThat(factory.credentials).hasSize(1);
        assertThat(factory.clientCredentials).containsExactly(factory.credentials.get(0));
        assertThat(factory.presignerCredentials).containsExactly(factory.credentials.get(0));
        assertThat(factory.configs.get(0).getCredentials()).isEqualTo(StorageProperties.S3Credentials.CHAIN);
    }

    @Test
    @DisplayName("Should close the provider together with the clients of a replaced revision")
    void shouldCloseTheProviderWithTheClients() {
        RecordingFactory factory = new RecordingFactory(() -> mock(S3Presigner.class), ClosableProvider::new);
        MutableSource source = new MutableSource(chainConfig());
        S3FileStorageService service = S3TestSupport.service(source, factory);
        service.exists("a");
        FakeS3Client first = factory.latest();

        source.replace(chainConfig());
        service.exists("a");

        ClosableProvider old = (ClosableProvider) factory.credentials.get(0);
        ClosableProvider current = (ClosableProvider) factory.credentials.get(1);
        assertThat(first.isClosed()).isTrue();
        assertThat(old.closes.get()).isEqualTo(1);
        assertThat(current.closes.get()).isZero();
        assertThat(factory.latest().isClosed()).isFalse();
    }

    @Test
    @DisplayName("Should close the provider and the client when the presigner cannot be built")
    void shouldCloseWhatWasBuiltWhenBuildingFails() {
        ClosableProvider provider = new ClosableProvider();
        FakeS3Client client = new FakeS3Client();
        S3ClientFactory factory = new S3ClientFactory() {
            @Override
            public AwsCredentialsProvider createCredentials(StorageProperties.S3StorageConfig config) {
                return provider;
            }

            @Override
            public S3Client createClient(StorageProperties.S3StorageConfig config, AwsCredentialsProvider credentials) {
                return client;
            }

            @Override
            public S3Presigner createPresigner(StorageProperties.S3StorageConfig config, AwsCredentialsProvider credentials) {
                throw new IllegalArgumentException("bad endpoint");
            }
        };
        S3FileStorageService service = S3TestSupport.service(new MutableSource(chainConfig()), factory);

        assertThat(service.isConfigured()).isFalse();
        assertThat(client.isClosed()).isTrue();
        assertThat(provider.closes.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should report a missing credentials value as not configured instead of failing")
    void shouldReportMissingCredentials() {
        StorageProperties.S3StorageConfig config = S3TestSupport.completeConfig();
        config.setCredentials(null);
        RecordingFactory factory = new RecordingFactory(() -> mock(S3Presigner.class));
        S3FileStorageService service = S3TestSupport.service(new MutableSource(config), factory);

        assertThatCode(service::init).doesNotThrowAnyException();
        assertThat(service.isConfigured()).isFalse();
        assertThatThrownBy(() -> service.exists("a"))
            .isInstanceOf(StorageException.class)
            .hasMessageContaining("credentials");
        assertThat(factory.credentials).isEmpty();
    }

    @Test
    @DisplayName("Should keep the provider open while a lease on the retired holder is held")
    void shouldKeepTheProviderOpenWhileLeased() {
        ClosableProvider provider = new ClosableProvider();
        S3ClientHolder holder = S3ClientHolder.configured(
            1, chainConfig(), provider, new FakeS3Client(), mock(S3Presigner.class));

        assertThat(holder.tryAcquire()).isTrue();
        holder.retire();
        assertThat(provider.closes.get()).isZero();

        holder.release();
        assertThat(provider.closes.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should switch from static to chain on a new revision")
    void shouldSwitchStaticToChainAtRuntime() {
        RecordingFactory factory = new RecordingFactory(() -> mock(S3Presigner.class));
        MutableSource source = new MutableSource(S3TestSupport.completeConfig());
        S3FileStorageService service = S3TestSupport.service(source, factory);
        service.exists("a");

        source.replace(chainConfig());
        service.exists("a");

        assertThat(factory.builds.get()).isEqualTo(2);
        assertThat(factory.configs).extracting(StorageProperties.S3StorageConfig::getCredentials)
            .containsExactly(StorageProperties.S3Credentials.STATIC, StorageProperties.S3Credentials.CHAIN);
        assertThat(factory.clients.get(0).isClosed()).isTrue();
    }

    @Test
    @DisplayName("Should stay configured when the chain finds no credentials at the bucket check")
    void shouldStayConfiguredWhenTheChainFindsNothing() {
        S3Client client = mock(S3Client.class);
        when(client.headBucket(any(HeadBucketRequest.class)))
            .thenThrow(SdkClientException.create("Unable to load credentials from any of the providers in the chain"));
        S3ClientFactory factory = new S3ClientFactory() {
            @Override
            public AwsCredentialsProvider createCredentials(StorageProperties.S3StorageConfig config) {
                return new ClosableProvider();
            }

            @Override
            public S3Client createClient(StorageProperties.S3StorageConfig config, AwsCredentialsProvider credentials) {
                return client;
            }

            @Override
            public S3Presigner createPresigner(StorageProperties.S3StorageConfig config, AwsCredentialsProvider credentials) {
                return mock(S3Presigner.class);
            }
        };
        S3FileStorageService service = S3TestSupport.service(new MutableSource(chainConfig()), factory);

        assertThatCode(service::init).doesNotThrowAnyException();
        assertThat(service.isConfigured()).isTrue();
    }
}
