package dev.simplecore.simplix.file.infrastructure.storage.impl;

import org.springframework.core.io.AbstractResource;
import software.amazon.awssdk.http.AbortableInputStream;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.function.LongFunction;

/**
 * One S3 object as a Spring {@code Resource} whose bytes are transferred while they are read.
 * <p>
 * The length and the modification time come from the HEAD request that
 * {@link S3FileStorageService#retrieve(String)} sent, so asking for them transfers nothing.
 * Every call of {@link #getInputStream()} returns a new stream that sends its GET request on
 * the first read. A {@code skip} before that first read only moves the start position, and the
 * request then asks S3 for the range from that position. Spring serves an HTTP {@code Range}
 * request on a {@code Resource} by skipping to the start and copying the length it needs, so a
 * ranged download reads only that range from S3.
 * <p>
 * Closing a stream ends its request: before the last byte the response is aborted, so the rest
 * of the object is not transferred. A stream that is skipped past the end, or closed unread,
 * sends no request at all. Close every stream; an open one holds an S3 connection.
 */
public class S3ObjectResource extends AbstractResource {

    private final String key;
    private final long contentLength;
    private final Instant lastModified;
    private final LongFunction<AbortableInputStream> bodyFrom;

    /**
     * @param key           object key
     * @param contentLength length of the object in bytes
     * @param lastModified  modification time of the object; may be null when the store gave none
     * @param bodyFrom      starts a GET of the object from a byte offset
     */
    S3ObjectResource(String key, long contentLength, Instant lastModified,
                     LongFunction<AbortableInputStream> bodyFrom) {
        this.key = key;
        this.contentLength = contentLength;
        this.lastModified = lastModified;
        this.bodyFrom = bodyFrom;
    }

    @Override
    public boolean exists() {
        return true;
    }

    @Override
    public long contentLength() {
        return contentLength;
    }

    @Override
    public long lastModified() throws IOException {
        if (lastModified == null) {
            throw new FileNotFoundException(getDescription() + " has no modification time");
        }
        return lastModified.toEpochMilli();
    }

    @Override
    public String getFilename() {
        return key.substring(key.lastIndexOf('/') + 1);
    }

    @Override
    public String getDescription() {
        return "S3 object [" + key + "]";
    }

    /**
     * Returns a new stream over the object. No request is sent until it is read.
     */
    @Override
    public InputStream getInputStream() {
        return new ObjectStream();
    }

    private final class ObjectStream extends InputStream {

        private long position;
        private AbortableInputStream body;
        private boolean closed;

        @Override
        public int read() throws IOException {
            if (!open()) {
                return -1;
            }
            int value = body.read();
            if (value != -1) {
                position++;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                ensureNotClosed();
                return 0;
            }
            if (!open()) {
                return -1;
            }
            int read = body.read(buffer, offset, length);
            if (read > 0) {
                position += read;
            }
            return read;
        }

        @Override
        public long skip(long count) throws IOException {
            ensureNotClosed();
            if (count <= 0) {
                return 0;
            }
            long skipped = body == null
                ? Math.min(count, contentLength - position)
                : body.skip(count);
            position += skipped;
            return skipped;
        }

        @Override
        public int available() throws IOException {
            ensureNotClosed();
            return body == null ? 0 : body.available();
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            if (body == null) {
                return;
            }
            if (position < contentLength) {
                body.abort();
            } else {
                body.close();
            }
        }

        /**
         * Sends the GET request on the first read. Returns false when the position is already at
         * the end, where there is nothing to ask for.
         */
        private boolean open() throws IOException {
            ensureNotClosed();
            if (body == null) {
                if (position >= contentLength) {
                    return false;
                }
                body = bodyFrom.apply(position);
            }
            return true;
        }

        private void ensureNotClosed() throws IOException {
            if (closed) {
                throw new IOException("Stream closed: " + getDescription());
            }
        }
    }
}
