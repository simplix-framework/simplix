package dev.simplecore.simplix.file.infrastructure.storage.impl;

import dev.simplecore.simplix.file.config.StorageProperties;
import org.springframework.util.StringUtils;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;

/**
 * Builds real AWS SDK clients from the settings. Building does not contact the endpoint, and a
 * chain provider resolves its credentials only at the first request.
 */
final class DefaultS3ClientFactory implements S3ClientFactory {

    @Override
    public AwsCredentialsProvider createCredentials(StorageProperties.S3StorageConfig config) {
        return switch (config.getCredentials()) {
            case STATIC -> StaticCredentialsProvider.create(
                AwsBasicCredentials.create(config.getAccessKey(), config.getSecretKey()));
            // A provider of its own, never the shared create() instance, so closing it with a
            // replaced revision affects no one else.
            case CHAIN -> DefaultCredentialsProvider.builder().build();
        };
    }

    @Override
    public S3Client createClient(StorageProperties.S3StorageConfig config, AwsCredentialsProvider credentials) {
        var builder = S3Client.builder()
            .credentialsProvider(credentials)
            .region(Region.of(config.getRegion()))
            .serviceConfiguration(serviceConfiguration(config));
        if (StringUtils.hasText(config.getEndpoint())) {
            builder.endpointOverride(URI.create(config.getEndpoint()));
        }
        return builder.build();
    }

    @Override
    public S3Presigner createPresigner(StorageProperties.S3StorageConfig config, AwsCredentialsProvider credentials) {
        var builder = S3Presigner.builder()
            .credentialsProvider(credentials)
            .region(Region.of(config.getRegion()))
            .serviceConfiguration(serviceConfiguration(config));
        if (StringUtils.hasText(config.getEndpoint())) {
            builder.endpointOverride(URI.create(config.getEndpoint()));
        }
        return builder.build();
    }

    private static S3Configuration serviceConfiguration(StorageProperties.S3StorageConfig config) {
        return S3Configuration.builder()
            .pathStyleAccessEnabled(config.isPathStyleAccess())
            .build();
    }
}
