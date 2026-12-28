package dev.simplecore.simplix.encryption.rotating;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.awscore.AwsRequest;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.SdkHttpFullResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetBucketEncryptionRequest;
import software.amazon.awssdk.services.s3.model.GetBucketEncryptionResponse;
import software.amazon.awssdk.services.s3.model.GetBucketVersioningRequest;
import software.amazon.awssdk.services.s3.model.GetBucketVersioningResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.GetObjectTaggingRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.services.s3.paginators.ListObjectVersionsIterable;
import software.amazon.awssdk.services.s3.paginators.ListObjectsV2Iterable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What {@link S3KeyStore} sends and how it takes the answers of the server that a real server does
 * not give on demand.
 */
class S3KeyStoreTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    private final S3Client client = mock(S3Client.class);
    private final S3KeyStore store = new S3KeyStore(client, "bucket", TIMEOUT);

    @Test
    void closingTheStoreClosesItsClient() {
        store.close();

        verify(client).close();
    }

    @Test
    void aRefusedConditionalWriteIsFalse() {
        for (int status : new int[]{412, 409}) {
            when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                    .thenThrow(failure(status, status == 412 ? "PreconditionFailed" : "ConditionalRequestConflict"));

            assertThat(store.createRecord("encryption", VersionRecord.first())).isFalse();
            assertThat(store.replaceRecord("encryption", VersionRecord.first(), "\"etag\"")).isFalse();
            assertThat(store.createKey("encryption", "v1", new byte[32], DataRule.CONVERT)).isFalse();
        }
    }

    @Test
    void replacingAMissingRecordIsFalse() {
        when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(failure(404, "NoSuchKey"));

        assertThat(store.replaceRecord("encryption", VersionRecord.first(), "\"etag\"")).isFalse();
    }

    @Test
    void aMissingBucketIsAnErrorOnAWrite() {
        when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(failure(404, "NoSuchBucket"));

        assertThatThrownBy(() -> store.replaceRecord("encryption", VersionRecord.first(), "\"etag\""))
                .isInstanceOf(KeyStoreException.class);
        assertThatThrownBy(() -> store.createKey("encryption", "v1", new byte[32], DataRule.CONVERT))
                .isInstanceOf(KeyStoreException.class);
    }

    @Test
    void writesAreConditionalAndAKeyIsCreatedWithItsRule() {
        when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

        store.createRecord("encryption", VersionRecord.first());
        store.replaceRecord("encryption", VersionRecord.first(), "\"etag\"");
        store.createKey("encryption", "v2", new byte[32], DataRule.KEEP);

        ArgumentCaptor<PutObjectRequest> requests = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(client, times(3)).putObject(requests.capture(), any(RequestBody.class));
        assertThat(requests.getAllValues()).extracting(PutObjectRequest::key).containsExactly(
                "keys/encryption/version", "keys/encryption/version", "keys/encryption/v2");
        assertThat(requests.getAllValues()).extracting(PutObjectRequest::ifNoneMatch)
                .containsExactly("*", null, "*");
        assertThat(requests.getAllValues()).extracting(PutObjectRequest::ifMatch)
                .containsExactly(null, "\"etag\"", null);
        assertThat(requests.getAllValues()).extracting(PutObjectRequest::tagging)
                .containsExactly(null, null, "data-rule=keep");
        requests.getAllValues().forEach(S3KeyStoreTest::assertTimeout);
    }

    @Test
    void aReadThatStallsIsRepeatedInTheTimeOfTheCall() {
        AtomicInteger requests = new AtomicInteger();
        S3KeyStore stalling = new S3KeyStore(client(request -> {
            if (requests.incrementAndGet() == 1) {
                // No answer until the client gives this attempt up
                new CountDownLatch(1).await();
            }
            return answer("{\"current\":\"v1\"}", "X1GM9g==");
        }), "bucket", TIMEOUT);

        assertThat(stalling.readRecord("encryption").orElseThrow().parsed()).isEqualTo(VersionRecord.first());

        assertThat(requests).hasValue(2);
    }

    @Test
    void everyWriteGivesTheChecksumOfItsContent() {
        store.createRecord("encryption", VersionRecord.first());
        store.replaceRecord("encryption", new VersionRecord("v1", "v2", null), "\"etag\"");
        store.createKey("encryption", "v1", new byte[32], DataRule.CONVERT);

        ArgumentCaptor<PutObjectRequest> requests = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(client, times(3)).putObject(requests.capture(), any(RequestBody.class));
        // Of {"current":"v1"}, {"previous":"v1","current":"v2"} and 32 zero bytes, computed with zlib
        assertThat(requests.getAllValues()).extracting(PutObjectRequest::checksumCRC32)
                .containsExactly("X1GM9g==", "8SJ4MQ==", "GQpVrQ==");
    }

    @Test
    void everyReadAsksForTheChecksum() {
        when(client.listObjectVersionsPaginator(any(ListObjectVersionsRequest.class)))
                .thenAnswer(call -> new ListObjectVersionsIterable(client, call.getArgument(0)));
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenReturn(
                ListObjectVersionsResponse.builder().isTruncated(false)
                        .versions(version("keys/encryption/v1", "old key", false),
                                version("keys/encryption/version", "old record", false)).build());
        when(client.getObjectAsBytes(any(GetObjectRequest.class))).thenReturn(ResponseBytes.fromByteArray(
                GetObjectResponse.builder().eTag("etag").lastModified(Instant.EPOCH).build(), new byte[32]));

        store.readRecord("encryption");
        store.readKey("encryption", "v1");
        store.retainedValues("encryption", "v1");
        store.retainedRecords("encryption");

        ArgumentCaptor<GetObjectRequest> reads = ArgumentCaptor.forClass(GetObjectRequest.class);
        verify(client, times(4)).getObjectAsBytes(reads.capture());
        assertThat(reads.getAllValues()).extracting(GetObjectRequest::versionId)
                .containsExactly(null, null, "old key", "old record");
        assertThat(reads.getAllValues()).extracting(GetObjectRequest::checksumMode)
                .containsOnly(ChecksumMode.ENABLED);
    }

    @Test
    void contentThatDoesNotMatchItsChecksumIsAnError() {
        String checksum = "X1GM9g==";
        S3KeyStore intact = new S3KeyStore(answering("{\"current\":\"v1\"}", checksum), "bucket", TIMEOUT);
        assertThat(intact.readRecord("encryption")).isPresent();
        assertThat(intact.readKey("encryption", "v1")).isPresent();
        assertThat(intact.retainedValues("encryption", "v1")).hasSize(1);

        S3KeyStore altered = new S3KeyStore(answering("{\"current\":\"v0\"}", checksum), "bucket", TIMEOUT);
        List<Runnable> reads = List.of(
                () -> altered.readRecord("encryption"),
                () -> altered.readKey("encryption", "v1"),
                () -> altered.retainedValues("encryption", "v1"));
        reads.forEach(read -> assertThatThrownBy(read::run)
                .isInstanceOf(KeyStoreException.class)
                .hasMessageContaining("different checksum"));
    }

    @Test
    void aMissingObjectIsEmpty() {
        when(client.getObjectAsBytes(any(GetObjectRequest.class)))
                .thenThrow(NoSuchKeyException.builder().statusCode(404).build());
        when(client.getObjectTagging(any(GetObjectTaggingRequest.class)))
                .thenThrow(failure(404, "NoSuchKey"));

        assertThat(store.readRecord("encryption")).isEmpty();
        assertThat(store.readKey("encryption", "v1")).isEmpty();
        assertThat(store.readRuleTag("encryption", "v1")).isEmpty();

        ArgumentCaptor<GetObjectTaggingRequest> tagging = ArgumentCaptor.forClass(GetObjectTaggingRequest.class);
        verify(client).getObjectTagging(tagging.capture());
        assertTimeoutOfARead(tagging.getValue());
    }

    @Test
    void aForbiddenRequestIsAnError() {
        assertEveryOperationFails(failure(403, "AccessDenied"));
    }

    @Test
    void aTimeoutIsAnError() {
        assertEveryOperationFails(ApiCallTimeoutException.create(TIMEOUT.toMillis()));
    }

    @Test
    void deleteKeySendsNoVersionId() {
        store.deleteKey("encryption", "v1");

        ArgumentCaptor<DeleteObjectRequest> request = ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(client).deleteObject(request.capture());
        assertThat(request.getValue().key()).isEqualTo("keys/encryption/v1");
        assertThat(request.getValue().versionId()).isNull();
        assertTimeout(request.getValue());
    }

    @Test
    void listVersionsReadsEveryPageAndTakesVersionNamesOnly() {
        when(client.listObjectsV2Paginator(any(ListObjectsV2Request.class)))
                .thenAnswer(call -> new ListObjectsV2Iterable(client, call.getArgument(0)));
        when(client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(
                ListObjectsV2Response.builder()
                        .contents(object("v10"), object("version"), object("v01"))
                        .isTruncated(true).nextContinuationToken("next").build(),
                ListObjectsV2Response.builder()
                        .contents(object("v2"), object("v2.bak"), object("old/v3"))
                        .isTruncated(false).build());

        assertThat(store.listVersions("encryption")).containsExactly("v2", "v10");

        ArgumentCaptor<ListObjectsV2Request> requests = ArgumentCaptor.forClass(ListObjectsV2Request.class);
        verify(client, times(2)).listObjectsV2(requests.capture());
        assertThat(requests.getAllValues()).extracting(ListObjectsV2Request::prefix)
                .containsOnly("keys/encryption/");
        requests.getAllValues().forEach(S3KeyStoreTest::assertTimeoutOfARead);
    }

    @Test
    void retainedValuesAreTheNoncurrentVersionsOfTheExactKeyOnEveryPage() {
        when(client.listObjectVersionsPaginator(any(ListObjectVersionsRequest.class)))
                .thenAnswer(call -> new ListObjectVersionsIterable(client, call.getArgument(0)));
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenReturn(
                ListObjectVersionsResponse.builder()
                        .versions(version("keys/encryption/v1", "current", true),
                                version("keys/encryption/v1", "old", false))
                        .isTruncated(true).nextKeyMarker("keys/encryption/v1").nextVersionIdMarker("old").build(),
                ListObjectVersionsResponse.builder()
                        .versions(version("keys/encryption/v1", "expired", false),
                                version("keys/encryption/v10", "other", false))
                        .isTruncated(false).build());
        // A version that the bucket has expired since the listing is no longer recoverable
        when(client.getObjectAsBytes(any(GetObjectRequest.class)))
                .thenReturn(ResponseBytes.fromByteArray(GetObjectResponse.builder().build(),
                        "value".getBytes(StandardCharsets.UTF_8)))
                .thenThrow(failure(404, "NoSuchVersion"));

        assertThat(store.retainedValues("encryption", "v1"))
                .containsExactly("value".getBytes(StandardCharsets.UTF_8));

        ArgumentCaptor<GetObjectRequest> reads = ArgumentCaptor.forClass(GetObjectRequest.class);
        verify(client, times(2)).getObjectAsBytes(reads.capture());
        assertThat(reads.getAllValues()).extracting(GetObjectRequest::versionId).containsExactly("old", "expired");
        reads.getAllValues().forEach(S3KeyStoreTest::assertTimeoutOfARead);
        ArgumentCaptor<ListObjectVersionsRequest> pages = ArgumentCaptor.forClass(ListObjectVersionsRequest.class);
        verify(client, times(2)).listObjectVersions(pages.capture());
        pages.getAllValues().forEach(S3KeyStoreTest::assertTimeoutOfARead);
    }

    @Test
    void verifyAcceptsAndRefusesByWhatTheBucketAnswers() {
        when(client.getBucketVersioning(any(GetBucketVersioningRequest.class))).thenReturn(
                GetBucketVersioningResponse.builder().status(BucketVersioningStatus.ENABLED).build());
        when(client.getBucketEncryption(any(GetBucketEncryptionRequest.class))).thenReturn(
                GetBucketEncryptionResponse.builder().serverSideEncryptionConfiguration(configuration ->
                        configuration.rules(rule -> rule.applyServerSideEncryptionByDefault(byDefault ->
                                byDefault.sseAlgorithm(ServerSideEncryption.AES256)))).build());

        assertThatCode(store::verify).doesNotThrowAnyException();

        ArgumentCaptor<ListObjectsV2Request> listing = ArgumentCaptor.forClass(ListObjectsV2Request.class);
        verify(client).listObjectsV2(listing.capture());
        assertTimeoutOfARead(listing.getValue());
        ArgumentCaptor<GetBucketVersioningRequest> versioning =
                ArgumentCaptor.forClass(GetBucketVersioningRequest.class);
        verify(client).getBucketVersioning(versioning.capture());
        assertTimeout(versioning.getValue());
        ArgumentCaptor<GetBucketEncryptionRequest> encryption =
                ArgumentCaptor.forClass(GetBucketEncryptionRequest.class);
        verify(client).getBucketEncryption(encryption.capture());
        assertTimeout(encryption.getValue());

        when(client.listObjectsV2(any(ListObjectsV2Request.class))).thenThrow(failure(403, "AccessDenied"));
        assertThatThrownBy(store::verify)
                .isInstanceOf(KeyStoreException.class)
                .hasMessageContaining("Cannot read")
                .hasMessageContaining("bucket");

        when(client.getBucketVersioning(any(GetBucketVersioningRequest.class))).thenReturn(
                GetBucketVersioningResponse.builder().status(BucketVersioningStatus.SUSPENDED).build());
        assertThatThrownBy(store::verify)
                .isInstanceOf(KeyStoreException.class)
                .hasMessageContaining("versioning");
    }

    private void assertEveryOperationFails(RuntimeException failure) {
        S3Client failing = mock(S3Client.class, call -> {
            throw failure;
        });
        S3KeyStore broken = new S3KeyStore(failing, "bucket", TIMEOUT);
        List<Runnable> operations = List.of(
                broken::verify,
                () -> broken.readRecord("encryption"),
                () -> broken.createRecord("encryption", VersionRecord.first()),
                () -> broken.replaceRecord("encryption", VersionRecord.first(), "\"etag\""),
                () -> broken.listVersions("encryption"),
                () -> broken.readKey("encryption", "v1"),
                () -> broken.createKey("encryption", "v1", new byte[32], DataRule.CONVERT),
                () -> broken.readRuleTag("encryption", "v1"),
                () -> broken.deleteKey("encryption", "v1"),
                () -> broken.retainedValues("encryption", "v1"),
                () -> broken.retainedRecords("encryption"));

        operations.forEach(operation -> assertThatThrownBy(operation::run)
                .isInstanceOf(KeyStoreException.class)
                .hasMessageContaining("bucket")
                .hasCause(failure));
    }

    /** A client that gets this content with this checksum for every object, and one noncurrent version of v1. */
    private static S3Client answering(String content, String checksum) {
        String versions = "<ListVersionsResult><IsTruncated>false</IsTruncated><Version>"
                + "<Key>keys/encryption/v1</Key><VersionId>old</VersionId><IsLatest>false</IsLatest>"
                + "</Version></ListVersionsResult>";
        return client(request -> request.httpRequest().rawQueryParameters().containsKey("versions")
                ? answer(versions, null) : answer(content, checksum));
    }

    /** @param checksum CRC32 the server has kept of the content; null when there is none */
    private static HttpExecuteResponse answer(String content, String checksum) {
        SdkHttpFullResponse.Builder response = SdkHttpFullResponse.builder().statusCode(200);
        if (checksum != null) {
            response.putHeader("x-amz-checksum-crc32", checksum);
        }
        return HttpExecuteResponse.builder().response(response.build()).responseBody(AbortableInputStream.create(
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)))).build();
    }

    private interface Server {

        HttpExecuteResponse answer(HttpExecuteRequest request) throws InterruptedException;
    }

    /** A real client whose requests are answered here. */
    private static S3Client client(Server server) {
        SdkHttpClient http = new SdkHttpClient() {
            @Override
            public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
                return new ExecutableHttpRequest() {
                    @Override
                    public HttpExecuteResponse call() throws IOException {
                        try {
                            return server.answer(request);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new InterruptedIOException();
                        }
                    }

                    @Override
                    public void abort() {
                    }
                };
            }

            @Override
            public void close() {
            }
        };
        return S3Client.builder().httpClient(http).region(Region.US_EAST_1)
                .credentialsProvider(AnonymousCredentialsProvider.create()).build();
    }

    /** A write that stalls is not repeated early: it may have gone through. */
    private static void assertTimeout(AwsRequest request) {
        assertThat(request.overrideConfiguration().orElseThrow().apiCallTimeout()).contains(TIMEOUT);
        assertThat(request.overrideConfiguration().orElseThrow().apiCallAttemptTimeout()).isEmpty();
    }

    private static void assertTimeoutOfARead(AwsRequest request) {
        assertThat(request.overrideConfiguration().orElseThrow().apiCallTimeout()).contains(TIMEOUT);
        assertThat(request.overrideConfiguration().orElseThrow().apiCallAttemptTimeout())
                .contains(Duration.ofSeconds(1));
    }

    private static RuntimeException failure(int status, String code) {
        return S3Exception.builder()
                .statusCode(status)
                .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).build())
                .build();
    }

    private static S3Object object(String name) {
        return S3Object.builder().key("keys/encryption/" + name).build();
    }

    private static ObjectVersion version(String key, String versionId, boolean latest) {
        return ObjectVersion.builder().key(key).versionId(versionId).isLatest(latest).build();
    }
}
