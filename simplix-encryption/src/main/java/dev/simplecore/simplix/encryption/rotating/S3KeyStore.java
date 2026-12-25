package dev.simplecore.simplix.encryption.rotating;

import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetBucketEncryptionRequest;
import software.amazon.awssdk.services.s3.model.GetBucketVersioningRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.GetObjectTaggingRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.Tag;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.zip.CRC32;

/**
 * Key store in a bucket of AWS S3 or of a server compatible with it.
 *
 * <pre>
 * keys/&lt;purpose&gt;/version   version record
 * keys/&lt;purpose&gt;/v&lt;n&gt;      key, its rule in the tag data-rule
 * </pre>
 *
 * The bucket must have versioning and a default encryption. Writes are conditional, so of several
 * servers writing at once one wins. A deletion leaves a delete marker: the values deleted and the
 * records replaced stay recoverable as noncurrent versions until the lifecycle of the bucket removes
 * them, and the store needs no permission to delete a version.
 */
public class S3KeyStore implements KeyStore, AutoCloseable {

    private static final String RECORD = "version";
    private static final String RULE_TAG = "data-rule";

    private final S3Client client;
    private final String bucket;
    private final AwsRequestOverrideConfiguration requestConfiguration;
    private final AwsRequestOverrideConfiguration readConfiguration;

    /**
     * @param client  Client of the server holding the bucket, closed with the store
     * @param bucket  Bucket of the store
     * @param timeout Longest a single request may take, its retries included; a read without an answer is
     *                repeated after a third of it
     */
    public S3KeyStore(S3Client client, String bucket, Duration timeout) {
        this.client = client;
        this.bucket = bucket;
        this.requestConfiguration = AwsRequestOverrideConfiguration.builder().apiCallTimeout(timeout).build();
        // Leaves time to repeat a read that gets no answer. A write is not cut off early: when it has gone
        // through all the same, its repetition is answered as if another server had written
        this.readConfiguration = requestConfiguration.toBuilder()
                .apiCallAttemptTimeout(timeout.dividedBy(3)).build();
    }

    @Override
    public void close() {
        client.close();
    }

    @Override
    public void verify() {
        BucketVersioningStatus versioning = call("read the versioning", () -> client.getBucketVersioning(
                GetBucketVersioningRequest.builder()
                        .bucket(bucket).overrideConfiguration(requestConfiguration).build())).status();
        if (versioning != BucketVersioningStatus.ENABLED) {
            throw new KeyStoreException("The key store bucket '" + bucket + "' does not have versioning enabled");
        }
        verifyDefaultEncryption();
        call("read the objects", () -> client.listObjectsV2(ListObjectsV2Request.builder()
                .bucket(bucket).prefix("keys/").maxKeys(1).overrideConfiguration(readConfiguration).build()));
    }

    private void verifyDefaultEncryption() {
        String missing = "The key store bucket '" + bucket + "' has no default encryption";
        boolean encrypted;
        try {
            encrypted = client.getBucketEncryption(GetBucketEncryptionRequest.builder()
                            .bucket(bucket).overrideConfiguration(requestConfiguration).build())
                    .serverSideEncryptionConfiguration().rules().stream()
                    .anyMatch(rule -> rule.applyServerSideEncryptionByDefault() != null);
        } catch (S3Exception e) {
            if (hasCode(e, "ServerSideEncryptionConfigurationNotFoundError")) {
                throw new KeyStoreException(missing, e);
            }
            throw failure("read the encryption", e);
        } catch (SdkException e) {
            throw failure("read the encryption", e);
        }
        if (!encrypted) {
            throw new KeyStoreException(missing);
        }
    }

    @Override
    public Optional<StoredRecord> readRecord(String purpose) {
        return read(key(purpose, RECORD), null, "read the version record of purpose '" + purpose + "'")
                .map(object -> new StoredRecord(
                        object.asUtf8String(), object.response().eTag(), object.response().lastModified()));
    }

    @Override
    public boolean createRecord(String purpose, VersionRecord record) {
        return write(PutObjectRequest.builder().key(key(purpose, RECORD)).ifNoneMatch("*"),
                record.toJson().getBytes(StandardCharsets.UTF_8),
                "create the version record of purpose '" + purpose + "'");
    }

    @Override
    public boolean replaceRecord(String purpose, VersionRecord record, String etag) {
        return write(PutObjectRequest.builder().key(key(purpose, RECORD)).ifMatch(etag),
                record.toJson().getBytes(StandardCharsets.UTF_8),
                "replace the version record of purpose '" + purpose + "'");
    }

    @Override
    public List<String> listVersions(String purpose) {
        String prefix = key(purpose, "");
        return call("list the keys of purpose '" + purpose + "'", () -> client.listObjectsV2Paginator(
                        ListObjectsV2Request.builder()
                                .bucket(bucket).prefix(prefix).overrideConfiguration(readConfiguration).build())
                .contents().stream()
                .map(S3Object::key)
                .map(key -> key.substring(prefix.length()))
                .filter(name -> VersionRecord.VERSION.matcher(name).matches())
                .sorted(VersionRecord.BY_NUMBER)
                .toList());
    }

    @Override
    public Optional<StoredKey> readKey(String purpose, String version) {
        return read(key(purpose, version), null, "read the key " + version + " of purpose '" + purpose + "'")
                .map(object -> new StoredKey(object.asByteArray(), object.response().lastModified()));
    }

    @Override
    public boolean createKey(String purpose, String version, byte[] value, DataRule rule) {
        // The tag travels with the object, so no key is ever stored without its rule
        return write(PutObjectRequest.builder().key(key(purpose, version)).ifNoneMatch("*")
                        .tagging(RULE_TAG + "=" + rule.tag()),
                value, "create the key " + version + " of purpose '" + purpose + "'");
    }

    @Override
    public Optional<String> readRuleTag(String purpose, String version) {
        String action = "read the rule tag of the key " + version + " of purpose '" + purpose + "'";
        try {
            return client.getObjectTagging(GetObjectTaggingRequest.builder()
                            .bucket(bucket).key(key(purpose, version))
                            .overrideConfiguration(readConfiguration).build())
                    .tagSet().stream()
                    .filter(tag -> tag.key().equals(RULE_TAG))
                    .map(Tag::value)
                    .findFirst();
        } catch (S3Exception e) {
            if (hasCode(e, "NoSuchKey")) {
                return Optional.empty();
            }
            throw failure(action, e);
        } catch (SdkException e) {
            throw failure(action, e);
        }
    }

    @Override
    public void deleteKey(String purpose, String version) {
        // Without a version ID the object only gets a delete marker and its content stays
        DeleteObjectRequest request = DeleteObjectRequest.builder()
                .bucket(bucket).key(key(purpose, version))
                .overrideConfiguration(requestConfiguration).build();
        call("delete the key " + version + " of purpose '" + purpose + "'", () -> client.deleteObject(request));
    }

    @Override
    public List<byte[]> retainedValues(String purpose, String version) {
        return retained(key(purpose, version),
                "read the deleted keys " + version + " of purpose '" + purpose + "'").stream()
                .map(ResponseBytes::asByteArray)
                .toList();
    }

    @Override
    public List<String> retainedRecords(String purpose) {
        return retained(key(purpose, RECORD),
                "read the replaced version records of purpose '" + purpose + "'").stream()
                .map(ResponseBytes::asUtf8String)
                .toList();
    }

    /** The noncurrent versions of one object, newest first, as the server lists them. */
    private List<ResponseBytes<GetObjectResponse>> retained(String key, String action) {
        List<ObjectVersion> versions = call(action, () -> client.listObjectVersionsPaginator(
                        ListObjectVersionsRequest.builder()
                                .bucket(bucket).prefix(key).overrideConfiguration(readConfiguration).build())
                // Delete markers are listed apart from the versions that hold content
                .versions().stream()
                // The prefix also finds longer names, such as v10 for v1
                .filter(version -> version.key().equals(key) && !version.isLatest())
                .toList());
        return versions.stream()
                .map(version -> read(key, version.versionId(), action))
                .flatMap(Optional::stream)
                .toList();
    }

    /**
     * @param versionId Version to read; null for the current one
     * @return empty when there is no such object, also for a version that has expired since it was
     *         listed
     */
    private Optional<ResponseBytes<GetObjectResponse>> read(String key, String versionId, String action) {
        try {
            // Has the SDK compare the content with the checksum kept from the write, since data written with
            // a key altered on the way cannot be read again
            return Optional.of(client.getObjectAsBytes(GetObjectRequest.builder()
                    .bucket(bucket).key(key).versionId(versionId).checksumMode(ChecksumMode.ENABLED)
                    .overrideConfiguration(readConfiguration).build()));
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (hasCode(e, "NoSuchVersion")) {
                return Optional.empty();
            }
            throw failure(action, e);
        } catch (SdkException e) {
            throw failure(action, e);
        }
    }

    /** @return false when the condition of the request does not hold */
    private boolean write(PutObjectRequest.Builder builder, byte[] content, String action) {
        // A storage may keep a checksum given as a value and not one that the SDK sends as a trailer, and only
        // a kept one lets a read find an altered key. Without a checksum in the request, older SDK versions
        // also compare the ETag with the MD5 of the content, which a storage that encrypts need not answer,
        // and repeat a write that has succeeded
        PutObjectRequest request = builder.bucket(bucket).checksumCRC32(crc32(content))
                .overrideConfiguration(requestConfiguration).build();
        try {
            client.putObject(request, RequestBody.fromBytes(content));
            return true;
        } catch (S3Exception e) {
            // 409: another conditional write of the object is under way. A replacement of an object
            // that does not exist is answered with NoSuchKey
            if (e.statusCode() == 412 || e.statusCode() == 409
                    || request.ifMatch() != null && hasCode(e, "NoSuchKey")) {
                return false;
            }
            throw failure(action, e);
        } catch (SdkException e) {
            throw failure(action, e);
        }
    }

    /** The CRC32 as S3 takes it: its four bytes, highest first, in Base64. */
    private static String crc32(byte[] content) {
        CRC32 checksum = new CRC32();
        checksum.update(content);
        return Base64.getEncoder().encodeToString(
                ByteBuffer.allocate(Integer.BYTES).putInt((int) checksum.getValue()).array());
    }

    private <T> T call(String action, Supplier<T> request) {
        try {
            return request.get();
        } catch (SdkException e) {
            throw failure(action, e);
        }
    }

    private static boolean hasCode(S3Exception e, String code) {
        return code.equals(e.awsErrorDetails().errorCode());
    }

    private static String key(String purpose, String name) {
        return "keys/" + purpose + "/" + name;
    }

    private KeyStoreException failure(String action, SdkException cause) {
        if (cause instanceof S3Exception e && hasCode(e, "NoSuchBucket")) {
            return new KeyStoreException("The key store bucket '" + bucket + "' does not exist", cause);
        }
        return new KeyStoreException("Cannot " + action + " in the key store bucket '" + bucket + "': "
                + cause.getMessage(), cause);
    }
}
