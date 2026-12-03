package dev.simplecore.simplix.file.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

import java.util.ArrayList;
import java.util.List;

/**
 * Storage configuration properties for file upload system.
 * <p>
 * Configuration in application.yml:
 * <pre>{@code
 * simplix:
 *   file:
 *     storage:
 *       provider: local  # local or s3
 *       local:
 *         base-path: ./uploads
 *         public-url-prefix: /files
 *       s3:
 *         endpoint: http://localhost:9000  # MinIO/RustFS endpoint
 *         credentials: static  # static (access-key, secret-key) or chain (AWS SDK default chain)
 *         access-key: minioadmin
 *         secret-key: minioadmin
 *         bucket: my-bucket
 *         region: us-east-1
 *         path-style-access: true  # Required for MinIO/RustFS
 *         multipart-part-size: 8MB  # Upload part size, between 5MB and 512MB
 * }</pre>
 */
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "simplix.file.storage")
public class StorageProperties {

    /**
     * Storage provider type: local, s3
     */
    private String provider = "local";

    /**
     * Local storage configuration
     */
    private LocalStorageConfig local = new LocalStorageConfig();

    /**
     * S3 compatible storage configuration (AWS S3, MinIO, RustFS)
     */
    private S3StorageConfig s3 = new S3StorageConfig();

    /**
     * Local file system storage configuration
     */
    @Getter
    @Setter
    public static class LocalStorageConfig {

        /**
         * Base path for file storage
         */
        private String basePath = "./uploads";

        /**
         * Public URL prefix for serving files
         */
        private String publicUrlPrefix = "/files";
    }

    /**
     * Where the S3 store takes the credentials it signs requests with.
     */
    public enum S3Credentials {

        /**
         * The {@code access-key} and {@code secret-key} of these settings.
         */
        STATIC,

        /**
         * The AWS SDK default credentials provider chain, which looks in order at the Java system
         * properties, the environment variables, a web identity token, the {@code ~/.aws} profile,
         * the container credentials endpoint (ECS, EKS Pod Identity) and the EC2 instance metadata.
         * It is not tied to AWS: an S3 compatible server accepts it when one of those sources holds
         * that server's keys.
         */
        CHAIN
    }

    /**
     * S3 compatible storage configuration (AWS S3, MinIO, RustFS)
     */
    @Getter
    @Setter
    public static class S3StorageConfig {

        /**
         * S3 endpoint URL (required for MinIO/RustFS, optional for AWS S3)
         */
        private String endpoint;

        /**
         * Where the credentials come from: {@code static} (default) signs with {@code access-key}
         * and {@code secret-key}; {@code chain} signs with the AWS SDK default credentials chain and
         * takes neither key.
         */
        private S3Credentials credentials = S3Credentials.STATIC;

        /**
         * Access key ID, required with {@code credentials=static}
         */
        private String accessKey;

        /**
         * Secret access key, required with {@code credentials=static}
         */
        private String secretKey;

        /**
         * S3 bucket name
         */
        private String bucket;

        /**
         * AWS region (default: us-east-1)
         */
        private String region = "us-east-1";

        /**
         * Use path-style access instead of virtual-hosted style.
         * Required for MinIO and RustFS.
         */
        private boolean pathStyleAccess = true;

        /**
         * Public URL prefix for serving files.
         * If not set, generates presigned URLs.
         */
        private String publicUrlPrefix;

        /**
         * Presigned URL expiration time in minutes (default: 60)
         */
        private int presignedUrlExpiration = 60;

        /**
         * Size of one part of a multipart upload, and so the most memory one {@code store} call
         * holds. A stream smaller than one part is sent in a single request. Values outside
         * {@link #MIN_PART_SIZE} to {@link #MAX_PART_SIZE} are moved to the nearest bound (S3
         * refuses parts under 5 MB). Default: 8 MB.
         */
        private DataSize multipartPartSize = DataSize.ofMegabytes(8);

        /** Smallest part S3 accepts for any part but the last. */
        public static final DataSize MIN_PART_SIZE = DataSize.ofMegabytes(5);

        /** Largest part size this module buffers in memory. */
        public static final DataSize MAX_PART_SIZE = DataSize.ofMegabytes(512);

        /**
         * Names of the settings that must be present before the storage can be used.
         * <p>
         * The bucket and the credentials setting are always required; a
         * {@code StorageConfigurationSource} that returns no {@code credentials} value is reported
         * here rather than read as one of the two methods (an empty property keeps the default). With {@code credentials=static} the access key and secret key are
         * required too; with {@code credentials=chain} they are not, since the chain supplies the
         * credentials. Only the names are returned, never a value.
         *
         * @return the missing setting names in property notation, empty when the configuration is complete
         */
        public List<String> missingSettings() {
            List<String> missing = new ArrayList<>();
            if (!StringUtils.hasText(bucket)) {
                missing.add("bucket");
            }
            if (credentials == null) {
                missing.add("credentials");
            } else if (credentials == S3Credentials.STATIC) {
                if (!StringUtils.hasText(accessKey)) {
                    missing.add("access-key");
                }
                if (!StringUtils.hasText(secretKey)) {
                    missing.add("secret-key");
                }
            }
            return missing;
        }

        /**
         * Names of the settings that contradict the chosen credentials: with
         * {@code credentials=chain} an access key or secret key that is set, since the chain would
         * not use it. Only the names are returned, never a value.
         *
         * @return the conflicting setting names in property notation, empty when there is none
         */
        public List<String> conflictingSettings() {
            List<String> conflicting = new ArrayList<>();
            if (credentials == S3Credentials.CHAIN) {
                if (StringUtils.hasText(accessKey)) {
                    conflicting.add("access-key");
                }
                if (StringUtils.hasText(secretKey)) {
                    conflicting.add("secret-key");
                }
            }
            return conflicting;
        }

        /**
         * The part size in bytes after it is moved into the supported range.
         *
         * @return the effective part size in bytes
         */
        public int effectivePartSizeBytes() {
            long bytes = multipartPartSize == null ? MIN_PART_SIZE.toBytes() : multipartPartSize.toBytes();
            return (int) Math.max(MIN_PART_SIZE.toBytes(), Math.min(MAX_PART_SIZE.toBytes(), bytes));
        }

        /**
         * An independent copy, so a caller can keep the settings it built a client for while the
         * source goes on editing its own object.
         *
         * @return a copy holding the same values
         */
        public S3StorageConfig copy() {
            S3StorageConfig copy = new S3StorageConfig();
            copy.endpoint = endpoint;
            copy.credentials = credentials;
            copy.accessKey = accessKey;
            copy.secretKey = secretKey;
            copy.bucket = bucket;
            copy.region = region;
            copy.pathStyleAccess = pathStyleAccess;
            copy.publicUrlPrefix = publicUrlPrefix;
            copy.presignedUrlExpiration = presignedUrlExpiration;
            copy.multipartPartSize = multipartPartSize;
            return copy;
        }
    }
}
