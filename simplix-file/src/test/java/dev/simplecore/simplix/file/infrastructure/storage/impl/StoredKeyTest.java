package dev.simplecore.simplix.file.infrastructure.storage.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("StoredKey")
class StoredKeyTest {

    private static final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final String DATE_PATTERN = "\\d{4}/\\d{2}/\\d{2}";

    @ParameterizedTest
    @CsvSource({
        "clip.mp4, mp4",
        "Setup-1.2.0.EXE, exe",
        "archive.tar.gz, gz",
        "disk.7z, 7z",
        "app.webmanifest, webmanifest",
        "name.abcdefghij123456, abcdefghij123456"
    })
    @DisplayName("Should keep an extension of ASCII letters and digits, in lower case")
    void shouldKeepPlainExtension(String originalName, String extension) {
        StoredKey key = StoredKey.create("videos", originalName);

        assertThat(key.extension()).isEqualTo(extension);
        assertThat(key.storedName()).matches(UUID_PATTERN + "\\." + extension);
        assertThat(key.storedPath()).isEqualTo("videos/" + datePath(key) + "/" + key.storedName());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
        "a.mp4/../../../../x",
        "a.mp4/../../../../etc/passwd",
        "a.mp4\\..\\..\\x",
        "a./x",
        "a.mp4/",
        "a.mp 4",
        "a.mp4 ",
        "a.mp4\n",
        "a.mp4\u0000",
        "a.mp4%2f..%2fx",
        "a.mp-4",
        "a.mp_4",
        "a.영상",
        "a.abcdefghij1234567",
        "noextension",
        "trailing."
    })
    @DisplayName("Should store under the UUID alone when the extension is not a plain token")
    void shouldLeaveOutAnyOtherExtension(String originalName) {
        StoredKey key = StoredKey.create("videos", originalName);

        assertThat(key.extension()).isEmpty();
        assertThat(key.storedName()).matches(UUID_PATTERN);
        assertThat(key.storedPath()).matches("videos/" + DATE_PATTERN + "/" + UUID_PATTERN);
    }

    @Test
    @DisplayName("Should build the date path alone without a directory")
    void shouldBuildDatePathWithoutDirectory() {
        StoredKey key = StoredKey.create(null, "a.mp4/../../../../x");

        assertThat(key.storedPath()).matches(DATE_PATTERN + "/" + UUID_PATTERN);
    }

    private static String datePath(StoredKey key) {
        String[] segments = key.storedPath().split("/");
        return segments[1] + "/" + segments[2] + "/" + segments[3];
    }
}
