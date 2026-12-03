package dev.simplecore.simplix.file.infrastructure.storage.impl;

import dev.simplecore.simplix.file.config.StorageProperties;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * Creates the credentials provider, S3 client and presigner for one set of settings. Replaceable so
 * that tests can supply fakes and count rebuilds.
 * <p>
 * The service asks for one provider per configuration revision and hands it to both the client and
 * the presigner; it closes the provider together with them when the revision is replaced.
 */
interface S3ClientFactory {

    AwsCredentialsProvider createCredentials(StorageProperties.S3StorageConfig config);

    S3Client createClient(StorageProperties.S3StorageConfig config, AwsCredentialsProvider credentials);

    S3Presigner createPresigner(StorageProperties.S3StorageConfig config, AwsCredentialsProvider credentials);
}
