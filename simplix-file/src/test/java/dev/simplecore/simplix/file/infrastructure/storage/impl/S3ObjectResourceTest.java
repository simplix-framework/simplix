package dev.simplecore.simplix.file.infrastructure.storage.impl;

import dev.simplecore.simplix.file.infrastructure.exception.StorageException;
import dev.simplecore.simplix.file.infrastructure.storage.impl.S3TestSupport.MutableSource;
import dev.simplecore.simplix.file.infrastructure.storage.impl.S3TestSupport.RecordingFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourceRegion;
import org.springframework.http.HttpRange;
import org.springframework.util.StreamUtils;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

@DisplayName("S3ObjectResource")
class S3ObjectResourceTest {

    private static final String KEY = "videos/2026/clip.mp4";
    private static final int LENGTH = 1000;

    private MutableSource source;
    private RecordingFactory factory;
    private S3FileStorageService service;
    private FakeS3Client client;
    private byte[] content;

    @BeforeEach
    void setUp() {
        source = new MutableSource(S3TestSupport.completeConfig());
        factory = new RecordingFactory(() -> mock(S3Presigner.class));
        service = S3TestSupport.service(source, factory);
        service.init();
        client = factory.latest();

        content = new byte[LENGTH];
        for (int i = 0; i < LENGTH; i++) {
            content[i] = (byte) (i % 251);
        }
        client.objects.put(KEY, new FakeS3Client.StoredObject(content, "video/mp4"));
        client.calls.clear();
    }

    private long getCount() {
        return client.calls.stream().filter("getObject"::equals).count();
    }

    @Nested
    @DisplayName("metadata")
    class Metadata {

        @Test
        @DisplayName("Should report what the HEAD request returned without transferring the object")
        void shouldReportHeadMetadata() throws IOException {
            Resource resource = service.retrieve(KEY);

            assertThat(resource).isInstanceOf(S3ObjectResource.class);
            assertThat(resource.contentLength()).isEqualTo(LENGTH);
            assertThat(resource.lastModified()).isEqualTo(Instant.parse("2026-01-02T03:04:05Z").toEpochMilli());
            assertThat(resource.getFilename()).isEqualTo("clip.mp4");
            assertThat(resource.exists()).isTrue();
            assertThat(resource.isReadable()).isTrue();
            assertThat(resource.isOpen()).isFalse();
            assertThat(resource.getDescription()).contains(KEY);
            assertThat(client.calls).containsExactly("headObject");
        }

        @Test
        @DisplayName("Should send no request when a stream is opened and closed unread")
        void shouldSendNothingForUnreadStream() throws IOException {
            Resource resource = service.retrieve(KEY);

            resource.getInputStream().close();

            assertThat(getCount()).isZero();
        }
    }

    @Nested
    @DisplayName("reading")
    class Reading {

        @Test
        @DisplayName("Should read the whole object in one request without a range and close it normally")
        void shouldReadWholeObject() throws IOException {
            byte[] read;
            try (InputStream in = service.retrieve(KEY).getInputStream()) {
                read = in.readAllBytes();
            }

            assertThat(read).isEqualTo(content);
            assertThat(client.ranges).containsExactly((String) null);
            assertThat(client.bodyAborts.get()).isZero();
            assertThat(client.bodyCloses.get()).isEqualTo(1);
        }

        @Test
        @DisplayName("Should read the object once per stream")
        void shouldReadOncePerStream() throws IOException {
            Resource resource = service.retrieve(KEY);

            byte[] first;
            byte[] second;
            try (InputStream in = resource.getInputStream()) {
                first = in.readAllBytes();
            }
            try (InputStream in = resource.getInputStream()) {
                second = in.readAllBytes();
            }

            assertThat(first).isEqualTo(content);
            assertThat(second).isEqualTo(content);
            assertThat(getCount()).isEqualTo(2);
        }

        @Test
        @DisplayName("Should read single bytes")
        void shouldReadSingleBytes() throws IOException {
            try (InputStream in = service.retrieve(KEY).getInputStream()) {
                assertThat(in.read()).isEqualTo(content[0] & 0xff);
                assertThat(in.read()).isEqualTo(content[1] & 0xff);
            }
        }

        @Test
        @DisplayName("Should send no request for an empty object")
        void shouldSendNothingForEmptyObject() throws IOException {
            client.objects.put("files/empty.bin", new FakeS3Client.StoredObject(new byte[0], "application/zip"));

            try (InputStream in = service.retrieve("files/empty.bin").getInputStream()) {
                assertThat(in.read()).isEqualTo(-1);
                assertThat(in.read(new byte[8])).isEqualTo(-1);
            }

            assertThat(getCount()).isZero();
        }

        @Test
        @DisplayName("Should refuse to read a closed stream")
        void shouldRefuseClosedStream() throws IOException {
            InputStream in = service.retrieve(KEY).getInputStream();
            in.close();

            assertThatThrownBy(in::read).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> in.skip(1)).isInstanceOf(IOException.class);
            assertThat(getCount()).isZero();
        }
    }

    @Nested
    @DisplayName("skip before reading")
    class SkipBeforeReading {

        @Test
        @DisplayName("Should ask S3 for the range that starts where the skip ended")
        void shouldAskForRange() throws IOException {
            byte[] read;
            try (InputStream in = service.retrieve(KEY).getInputStream()) {
                assertThat(in.skip(100)).isEqualTo(100);
                read = in.readAllBytes();
            }

            assertThat(read).isEqualTo(Arrays.copyOfRange(content, 100, LENGTH));
            assertThat(client.ranges).containsExactly("bytes=100-");
        }

        @Test
        @DisplayName("Should add up several skips into one range")
        void shouldAddUpSkips() throws IOException {
            try (InputStream in = service.retrieve(KEY).getInputStream()) {
                in.skip(100);
                in.skip(50);
                assertThat(in.read()).isEqualTo(content[150] & 0xff);
            }

            assertThat(client.ranges).containsExactly("bytes=150-");
        }

        @Test
        @DisplayName("Should send no request when the stream is closed after a skip")
        void shouldSendNothingWhenClosedAfterSkip() throws IOException {
            try (InputStream in = service.retrieve(KEY).getInputStream()) {
                assertThat(in.skip(100)).isEqualTo(100);
            }

            assertThat(getCount()).isZero();
            assertThat(client.bodyAborts.get()).isZero();
        }

        @Test
        @DisplayName("Should skip no further than the length and then report the end without a request")
        void shouldStopSkipAtLength() throws IOException {
            try (InputStream in = service.retrieve(KEY).getInputStream()) {
                assertThat(in.skip(LENGTH + 500L)).isEqualTo(LENGTH);
                assertThat(in.skip(10)).isZero();
                assertThat(in.read()).isEqualTo(-1);
                assertThat(in.read(new byte[16])).isEqualTo(-1);
            }

            assertThat(getCount()).isZero();
        }

        @Test
        @DisplayName("Should skip nothing for a negative count")
        void shouldSkipNothingForNegativeCount() throws IOException {
            try (InputStream in = service.retrieve(KEY).getInputStream()) {
                assertThat(in.skip(-5)).isZero();
                assertThat(in.read()).isEqualTo(content[0] & 0xff);
            }

            assertThat(client.ranges).containsExactly((String) null);
        }

        @Test
        @DisplayName("Should keep skipping inside the response once reading has started")
        void shouldSkipInsideResponse() throws IOException {
            try (InputStream in = service.retrieve(KEY).getInputStream()) {
                in.skip(100);
                assertThat(in.read()).isEqualTo(content[100] & 0xff);
                assertThat(in.skip(49)).isEqualTo(49);
                assertThat(in.read()).isEqualTo(content[150] & 0xff);
            }

            assertThat(client.ranges).containsExactly("bytes=100-");
        }
    }

    @Nested
    @DisplayName("closing")
    class Closing {

        @Test
        @DisplayName("Should abort the response when the stream is closed before the end")
        void shouldAbortWhenClosedEarly() throws IOException {
            try (InputStream in = service.retrieve(KEY).getInputStream()) {
                assertThat(in.read(new byte[10])).isEqualTo(10);
            }

            assertThat(client.bodyAborts.get()).isEqualTo(1);
        }

        @Test
        @DisplayName("Should close the response without aborting when exactly the last byte was read")
        void shouldCloseNormallyAtLastByte() throws IOException {
            try (InputStream in = service.retrieve(KEY).getInputStream()) {
                in.skip(LENGTH - 10L);
                assertThat(in.readNBytes(10)).hasSize(10);
            }

            assertThat(client.bodyAborts.get()).isZero();
            assertThat(client.bodyCloses.get()).isEqualTo(1);
        }

        @Test
        @DisplayName("Should end the request once when the stream is closed twice")
        void shouldEndRequestOnce() throws IOException {
            InputStream in = service.retrieve(KEY).getInputStream();
            in.read();
            in.close();
            in.close();

            assertThat(client.bodyAborts.get()).isEqualTo(1);
        }

        @Test
        @DisplayName("Should keep the clients of a replaced configuration open until the stream is closed")
        void shouldKeepClientsUntilStreamIsClosed() throws IOException {
            InputStream in = service.retrieve(KEY).getInputStream();
            in.read();

            source.replace(S3TestSupport.completeConfig());
            service.exists("a/b.txt");

            assertThat(factory.latest()).isNotSameAs(client);
            assertThat(client.isClosed()).isFalse();
            assertThat(in.read()).isEqualTo(content[1] & 0xff);

            in.close();

            assertThat(client.isClosed()).isTrue();
            assertThat(client.useAfterClose.get()).isZero();
        }

        @Test
        @DisplayName("Should not hold the clients for a stream that was never read")
        void shouldNotHoldClientsForUnreadStream() throws IOException {
            InputStream in = service.retrieve(KEY).getInputStream();
            in.skip(10);

            source.replace(S3TestSupport.completeConfig());
            service.exists("a/b.txt");

            assertThat(client.isClosed()).isTrue();
            in.close();
        }
    }

    @Nested
    @DisplayName("object removed after retrieve")
    class RemovedObject {

        @Test
        @DisplayName("Should throw PATH_NOT_FOUND from the first read and hold no client")
        void shouldThrowFromFirstRead() throws IOException {
            Resource resource = service.retrieve(KEY);
            client.objects.remove(KEY);

            try (InputStream in = resource.getInputStream()) {
                assertThatThrownBy(in::read)
                    .isInstanceOf(StorageException.class)
                    .satisfies(ex -> assertThat(((StorageException) ex).getErrorCode())
                        .isEqualTo(StorageException.StorageErrorCode.PATH_NOT_FOUND));
            }

            source.replace(S3TestSupport.completeConfig());
            service.exists("a/b.txt");
            assertThat(client.isClosed()).isTrue();
        }
    }

    @Nested
    @DisplayName("Spring range handling")
    class SpringRangeHandling {

        @Test
        @DisplayName("Should serve a region Spring copies with one ranged request")
        void shouldServeRegion() throws IOException {
            Resource resource = service.retrieve(KEY);
            ResourceRegion region = HttpRange.parseRanges("bytes=100-199").get(0).toResourceRegion(resource);
            ByteArrayOutputStream out = new ByteArrayOutputStream();

            try (InputStream in = region.getResource().getInputStream()) {
                long start = region.getPosition();
                StreamUtils.copyRange(in, out, start, start + region.getCount() - 1);
            }

            assertThat(out.toByteArray()).isEqualTo(Arrays.copyOfRange(content, 100, 200));
            assertThat(client.ranges).containsExactly("bytes=100-");
            assertThat(client.bodyAborts.get()).isEqualTo(1);
        }

        @Test
        @DisplayName("Should let Spring refuse a range that starts past the end without a request")
        void shouldRefuseRangePastEnd() {
            Resource resource = service.retrieve(KEY);
            List<HttpRange> ranges = HttpRange.parseRanges("bytes=5000-");

            assertThatThrownBy(() -> ranges.get(0).toResourceRegion(resource))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(getCount()).isZero();
        }
    }
}
