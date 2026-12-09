package dev.simplecore.simplix.file.infrastructure.upload;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("FileDirectoryResolver")
class FileDirectoryResolverTest {

    @Nested
    @DisplayName("Built-in rules")
    class BuiltInRules {

        private final FileDirectoryResolver resolver = new FileDirectoryResolver(Map.of());

        @ParameterizedTest
        @CsvSource({
            "image/png, images",
            "image/svg+xml, images",
            "video/mp4, videos",
            "application/pdf, files",
            "text/plain, files"
        })
        @DisplayName("Should resolve the directory of a MIME type")
        void shouldResolveDirectoryOfMimeType(String mimeType, String expected) {
            assertThat(resolver.resolve(mimeType)).isEqualTo(expected);
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("Should resolve the fallback directory for a missing MIME type")
        void shouldResolveFallbackForMissingMimeType(String mimeType) {
            assertThat(resolver.resolve(mimeType)).isEqualTo("files");
            assertThat(FileDirectoryResolver.FALLBACK_DIRECTORY).isEqualTo("files");
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {
            "IMAGE/PNG | images",
            "Video/MP4 | videos",
            "image/svg+xml; charset=utf-8 | images",
            "video/mp4;codecs=avc1 | videos",
            "  image/png  | images"
        })
        @DisplayName("Should ignore case and parameters of the MIME type")
        void shouldIgnoreCaseAndParameters(String mimeType, String expected) {
            assertThat(resolver.resolve(mimeType)).isEqualTo(expected);
        }

        @Test
        @DisplayName("Should accept a null rule map as no application rules")
        void shouldAcceptNullRuleMap() {
            assertThat(new FileDirectoryResolver(null).resolve("image/png")).isEqualTo("images");
        }
    }

    @Nested
    @DisplayName("Application rules")
    class ApplicationRules {

        @Test
        @DisplayName("Should add a directory next to the built-in ones")
        void shouldAddDirectory() {
            FileDirectoryResolver resolver = new FileDirectoryResolver(
                Map.of("documents", List.of("application/pdf")));

            assertThat(resolver.resolve("application/pdf")).isEqualTo("documents");
            assertThat(resolver.resolve("image/png")).isEqualTo("images");
            assertThat(resolver.resolve("video/mp4")).isEqualTo("videos");
            assertThat(resolver.resolve("text/plain")).isEqualTo("files");
        }

        @Test
        @DisplayName("Should prefer an exact MIME type over a range")
        void shouldPreferExactOverRange() {
            FileDirectoryResolver resolver = new FileDirectoryResolver(
                Map.of("documents", List.of("image/svg+xml")));

            assertThat(resolver.resolve("image/svg+xml")).isEqualTo("documents");
            assertThat(resolver.resolve("image/png")).isEqualTo("images");
        }

        @Test
        @DisplayName("Should replace a built-in rule that has the same directory name")
        void shouldReplaceBuiltInRuleOfSameName() {
            FileDirectoryResolver resolver = new FileDirectoryResolver(
                Map.of("images", List.of("image/png")));

            assertThat(resolver.resolve("image/png")).isEqualTo("images");
            assertThat(resolver.resolve("image/gif")).isEqualTo("files");
            assertThat(resolver.resolve("video/mp4")).isEqualTo("videos");
        }

        @Test
        @DisplayName("Should accept a range for another top-level type")
        void shouldAcceptRangeOfAnotherType() {
            FileDirectoryResolver resolver = new FileDirectoryResolver(
                Map.of("sounds", List.of("AUDIO/*")));

            assertThat(resolver.resolve("audio/mpeg")).isEqualTo("sounds");
        }

        @Test
        @DisplayName("Should strip the leading and trailing slashes of a directory name")
        void shouldStripSlashesOfDirectoryName() {
            FileDirectoryResolver resolver = new FileDirectoryResolver(
                Map.of("/docs/contracts/", List.of("application/pdf")));

            assertThat(resolver.resolve("application/pdf")).isEqualTo("docs/contracts");
        }
    }

    @Nested
    @DisplayName("Rejected rules")
    class RejectedRules {

        @Test
        @DisplayName("Should reject an exact MIME type listed under two directories")
        void shouldRejectDuplicateExactMimeType() {
            Map<String, List<String>> custom = new LinkedHashMap<>();
            custom.put("a", List.of("application/pdf"));
            custom.put("b", List.of("application/pdf"));

            assertThatThrownBy(() -> new FileDirectoryResolver(custom))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("application/pdf")
                .hasMessageContaining("'a'")
                .hasMessageContaining("'b'");
        }

        @Test
        @DisplayName("Should reject a range listed under two directories")
        void shouldRejectDuplicateRange() {
            assertThatThrownBy(() -> new FileDirectoryResolver(Map.of("photos", List.of("image/*"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("image/*")
                .hasMessageContaining("'images'")
                .hasMessageContaining("'photos'");
        }

        @ParameterizedTest
        @ValueSource(strings = {"image/p*", "*/*", "*/png", "image", "image/", "/png", "image/png/x", "image /png", ""})
        @DisplayName("Should reject a malformed MIME value")
        void shouldRejectMalformedMimeValue(String value) {
            assertThatThrownBy(() -> new FileDirectoryResolver(Map.of("a", List.of(value))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'a'");
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "/", "  ", "../outside", "a/../b", ".."})
        @DisplayName("Should reject an empty directory name and one that contains '..'")
        void shouldRejectBadDirectoryName(String name) {
            assertThatThrownBy(() -> new FileDirectoryResolver(Map.of(name, List.of("application/pdf"))))
                .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("Should reject two keys that name the same directory")
        void shouldRejectTwoKeysOfSameDirectory() {
            Map<String, List<String>> custom = new LinkedHashMap<>();
            custom.put("docs", List.of("application/pdf"));
            custom.put("/docs/", List.of("text/plain"));

            assertThatThrownBy(() -> new FileDirectoryResolver(custom))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("docs");
        }
    }
}
