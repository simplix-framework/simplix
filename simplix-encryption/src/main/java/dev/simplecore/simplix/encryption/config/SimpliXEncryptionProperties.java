package dev.simplecore.simplix.encryption.config;

import dev.simplecore.simplix.encryption.rotating.DataRule;
import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SimpliX Encryption module configuration properties.
 * Defines all configurable properties for the encryption infrastructure.
 */
@Data
@ConfigurationProperties(prefix = "simplix.encryption")
public class SimpliXEncryptionProperties {

    /**
     * Enable/disable encryption module
     */
    private boolean enabled = true;

    /**
     * Key provider type: simple, configurable, managed, vault, or rotating
     */
    private String provider = "simple";

    /**
     * Static key for SimpleKeyProvider (development only)
     */
    private String staticKey = "dev-default-key-do-not-use-in-production";

    /**
     * Master key for key derivation
     */
    private String masterKey;

    /**
     * Salt for key derivation
     */
    private String salt;

    /**
     * Key store path for ManagedKeyProvider
     */
    private String keyStorePath;

    /**
     * Enable automatic key rotation
     */
    private boolean autoRotation = false;

    /**
     * Simple key provider configuration
     */
    private Simple simple = new Simple();

    /**
     * Vault key provider configuration
     */
    private Vault vault = new Vault();

    /**
     * Key rotation configuration
     */
    private Rotation rotation = new Rotation();

    /**
     * Configurable key provider configuration for multi-version key management
     */
    private Configurable configurable = new Configurable();

    /**
     * Settings of the rotating key store. They are read and checked with provider=rotating only.
     */
    private Rotating rotating = new Rotating();

    @Data
    public static class Simple {
        /**
         * Allow rotation for simple key provider (not recommended)
         */
        private boolean allowRotation = false;
    }

    @Data
    public static class Vault {
        /**
         * Enable Vault key provider
         */
        private boolean enabled = false;

        /**
         * Vault secret path for encryption keys
         */
        private String path = "secret/encryption";

        /**
         * Vault namespace (for Vault Enterprise)
         */
        private String namespace;
    }

    @Data
    public static class Rotation {
        /**
         * Enable key rotation
         */
        private boolean enabled = false;

        /**
         * Key rotation interval in days
         */
        private int days = 90;
    }

    @Data
    public static class Configurable {
        /**
         * Current key version to use for encryption.
         * Must exist in the keys map and must not be deprecated.
         */
        private String currentVersion;

        /**
         * Map of key versions to their configurations.
         * Key: version identifier (e.g., "v1", "v2")
         * Value: KeyConfig containing the key and metadata
         */
        private Map<String, KeyConfig> keys = new LinkedHashMap<>();

        @Data
        public static class KeyConfig {
            /**
             * Base64-encoded AES-256 key (32 bytes after decoding)
             */
            private String key;

            /**
             * Whether this key is deprecated.
             * Deprecated keys can only be used for decryption, not encryption.
             */
            private boolean deprecated = false;
        }
    }

    /**
     * A key store on local files or S3 whose keys are rotated while the servers run.
     */
    @Data
    public static class Rotating {

        /**
         * Where the keys are kept.
         */
        public enum Store {

            /** A local directory, for development */
            FILE,

            /** A bucket of AWS S3 or of a server compatible with it */
            S3
        }

        /**
         * Where the credentials for the bucket come from.
         */
        public enum Credentials {

            /** The access key and the secret key of these settings */
            STATIC,

            /** The default credentials chain of the AWS SDK, such as the role of the machine */
            CHAIN
        }

        /**
         * Data rule per key purpose: convert moves the data to the new key, keep leaves it with the
         * old one. Declared purposes are added to the default. One with a hyphen in its name cannot
         * be declared by an environment variable.
         */
        private Map<String, DataRule> purposes = new LinkedHashMap<>(Map.of("encryption", DataRule.CONVERT));

        /**
         * Lost keys to start without, each as purpose:version. The data made with them is
         * unreadable until they are restored.
         */
        private List<String> allowMissing = new ArrayList<>();

        /**
         * Where the keys are kept: file or s3. Required. One bucket or directory per database, never shared
         * between environments.
         */
        private Store store;

        /**
         * Settings of store=file
         */
        private File file = new File();

        /**
         * Settings of store=s3
         */
        private S3 s3 = new S3();

        /**
         * Time from one poll of the version records to the next
         */
        private Duration pollInterval = Duration.ofSeconds(30);

        /**
         * Time to the next poll while a key is unavailable
         */
        private Duration retryInterval = Duration.ofSeconds(10);

        /**
         * Longest a request to the S3 store may take. A read without an answer is repeated after a third of
         * it, so it has to be at least three times the slowest read of the store. Above 5s, with the other
         * defaults, it also needs a higher reference-time, which is at least poll-interval and poll-timeout
         * together, and with it a higher switch-delay, which is at least reference-time and clock-margin
         * together.
         */
        private Duration pollTimeout = Duration.ofSeconds(3);

        /**
         * How long after its last good poll a server uses its keys. At least poll-interval and
         * poll-timeout together.
         */
        private Duration referenceTime = Duration.ofSeconds(35);

        /**
         * Time from the publication of a new key to its first use. At least reference-time and
         * clock-margin together.
         */
        private Duration switchDelay = Duration.ofSeconds(60);

        /**
         * How far the clocks of two servers may be apart. A slow write of the version record takes up to the
         * poll-timeout of it.
         */
        private Duration clockMargin = Duration.ofSeconds(25);

        /**
         * Age of a key from which its rotation is due. At least switch-delay.
         */
        private Duration rotationAge = Duration.ofDays(90);

        /**
         * Time after the switch to a new key before which no older one is deleted. At least
         * switch-delay.
         */
        private Duration deletionDelay = Duration.ofHours(24);

        /**
         * How long a key is unavailable before an event reports it
         */
        private Duration unavailableNoticeAfter = Duration.ofSeconds(60);

        /**
         * How long a file store keeps deleted keys and replaced version records. At least
         * switch-delay. The lifecycle of the bucket decides on that for an S3 store.
         */
        private Duration recovery = Duration.ofDays(30);

        /**
         * Most rows that one batch of a conversion takes
         */
        private int batchSize = 500;

        @Data
        public static class File {
            /**
             * Directory of the keys, created when it does not exist
             */
            private String directory;
        }

        @Data
        public static class S3 {
            /**
             * Bucket of the keys, with versioning and default encryption
             */
            private String bucket;

            /**
             * Region of the bucket
             */
            private String region = "us-east-1";

            /**
             * Endpoint of an S3 compatible server. Blank for AWS.
             */
            private String endpoint;

            /**
             * Name the bucket in the path instead of the host name, as RustFS and MinIO need it
             */
            private boolean pathStyleAccess = true;

            /**
             * Where the credentials come from: static signs with access-key and secret-key, chain
             * with the default credentials chain of the AWS SDK and takes neither key
             */
            private Credentials credentials = Credentials.STATIC;

            /**
             * Access key ID, required with credentials=static
             */
            @ToString.Exclude
            private String accessKey;

            /**
             * Secret access key, required with credentials=static
             */
            @ToString.Exclude
            private String secretKey;
        }
    }
}
