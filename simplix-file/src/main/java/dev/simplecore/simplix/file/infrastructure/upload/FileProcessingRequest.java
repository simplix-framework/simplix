package dev.simplecore.simplix.file.infrastructure.upload;

import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;

import java.util.Set;

/**
 * Request for file processing operation.
 * <p>
 * Contains file data and optional processing parameters.
 * This is a domain-agnostic request that does not include entity information.
 *
 * @param file                   the file to process
 * @param directory              target storage directory; null leaves the choice to
 *                               {@link FileDirectoryResolver}, which decides from the MIME type
 *                               of the content that is stored
 * @param maxFileSize            optional max file size override
 * @param allowedMimeTypes       optional allowed MIME types override
 * @param maxWidth               optional max image width (for images)
 * @param maxHeight              optional max image height (for images)
 * @param enableWebpOptimization override WebP optimization setting (null = use default)
 * @param cacheControl           {@code Cache-Control} stored with the file; null stores none.
 *                               S3 compatible storage keeps it with the object and returns it on
 *                               every read; local storage ignores it
 */
public record FileProcessingRequest(
    MultipartFile file,
    String directory,
    DataSize maxFileSize,
    Set<String> allowedMimeTypes,
    Integer maxWidth,
    Integer maxHeight,
    Boolean enableWebpOptimization,
    String cacheControl
) {

    /**
     * Create a request that names no {@code Cache-Control}.
     */
    public FileProcessingRequest(
        MultipartFile file,
        String directory,
        DataSize maxFileSize,
        Set<String> allowedMimeTypes,
        Integer maxWidth,
        Integer maxHeight,
        Boolean enableWebpOptimization
    ) {
        this(file, directory, maxFileSize, allowedMimeTypes, maxWidth, maxHeight, enableWebpOptimization, null);
    }

    /**
     * Create a simple request with just file and directory.
     *
     * @param file      the file to process
     * @param directory target storage directory; null to let the MIME type decide
     * @return new processing request
     */
    public static FileProcessingRequest of(MultipartFile file, String directory) {
        return new FileProcessingRequest(file, directory, null, null, null, null, null);
    }

    /**
     * Create a request for image processing with custom dimensions.
     * <p>
     * The request names no directory, so the MIME type decides it ({@code images} under the
     * built-in rules).
     *
     * @param file      the image file to process
     * @param maxWidth  maximum width
     * @param maxHeight maximum height
     * @return new processing request configured for images
     */
    public static FileProcessingRequest forImage(MultipartFile file, Integer maxWidth, Integer maxHeight) {
        return new FileProcessingRequest(file, null, null, null, maxWidth, maxHeight, null);
    }

    /**
     * Create a request for image processing with default dimensions.
     *
     * @param file the image file to process
     * @return new processing request configured for images
     */
    public static FileProcessingRequest forImage(MultipartFile file) {
        return forImage(file, null, null);
    }

    /**
     * Create a builder for more complex request configuration.
     *
     * @param file the file to process
     * @return new builder instance
     */
    public static Builder builder(MultipartFile file) {
        return new Builder(file);
    }

    /**
     * Builder for FileProcessingRequest.
     */
    public static class Builder {
        private final MultipartFile file;
        private String directory;
        private DataSize maxFileSize;
        private Set<String> allowedMimeTypes;
        private Integer maxWidth;
        private Integer maxHeight;
        private Boolean enableWebpOptimization;
        private String cacheControl;

        private Builder(MultipartFile file) {
            this.file = file;
        }

        /**
         * Names the storage directory. Left unset, the MIME type of the stored content
         * decides it.
         */
        public Builder directory(String directory) {
            this.directory = directory;
            return this;
        }

        public Builder maxFileSize(DataSize maxFileSize) {
            this.maxFileSize = maxFileSize;
            return this;
        }

        public Builder allowedMimeTypes(Set<String> allowedMimeTypes) {
            this.allowedMimeTypes = allowedMimeTypes;
            return this;
        }

        public Builder maxWidth(Integer maxWidth) {
            this.maxWidth = maxWidth;
            return this;
        }

        public Builder maxHeight(Integer maxHeight) {
            this.maxHeight = maxHeight;
            return this;
        }

        public Builder enableWebpOptimization(Boolean enable) {
            this.enableWebpOptimization = enable;
            return this;
        }

        /**
         * Names the {@code Cache-Control} stored with the file. Left unset, none is stored.
         * Local storage ignores it.
         */
        public Builder cacheControl(String cacheControl) {
            this.cacheControl = cacheControl;
            return this;
        }

        public FileProcessingRequest build() {
            return new FileProcessingRequest(
                file, directory, maxFileSize, allowedMimeTypes,
                maxWidth, maxHeight, enableWebpOptimization, cacheControl
            );
        }
    }
}
