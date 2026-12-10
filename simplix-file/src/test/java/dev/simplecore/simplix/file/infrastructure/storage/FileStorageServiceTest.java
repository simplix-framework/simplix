package dev.simplecore.simplix.file.infrastructure.storage;

import dev.simplecore.simplix.file.infrastructure.exception.StorageException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

@DisplayName("FileStorageService defaults")
class FileStorageServiceTest {

    private static final Duration VALID_FOR = Duration.ofMinutes(5);

    @Nested
    @DisplayName("createDirectUpload() of an implementation that overrides nothing")
    class WithoutDirectUpload {

        private final FileStorageService service = mock(FileStorageService.class, CALLS_REAL_METHODS);

        @Test
        @DisplayName("Should throw UNSUPPORTED_OPERATION with and without a Cache-Control")
        void shouldRefuseEveryCall() {
            assertUnsupported(() -> service.createDirectUpload("d", "a.bin", "x/y", 1, VALID_FOR));
            assertUnsupported(() -> service.createDirectUpload("d", "a.bin", "x/y", 1, VALID_FOR, null));
            assertUnsupported(() -> service.createDirectUpload("d", "a.bin", "x/y", 1, VALID_FOR, " "));
            assertUnsupported(() -> service.createDirectUpload("d", "a.bin", "x/y", 1, VALID_FOR, "no-store"));
        }
    }

    @Nested
    @DisplayName("createDirectUpload() of an implementation that issues tickets without a Cache-Control")
    class WithoutCacheControl {

        private final PresignedUpload ticket = new PresignedUpload(
            "d/a.bin", "https://store.example.com/d/a.bin", "PUT", Map.of("content-type", "x/y"), Instant.EPOCH);
        private final FileStorageService service = mock(FileStorageService.class, CALLS_REAL_METHODS);

        WithoutCacheControl() {
            doReturn(ticket).when(service).createDirectUpload("d", "a.bin", "x/y", 1, VALID_FOR);
        }

        @Test
        @DisplayName("Should issue the ticket of the call without the argument for a null or blank Cache-Control")
        void shouldDelegateForNullOrBlank() {
            for (String cacheControl : new String[]{null, "", "   "}) {
                assertThat(service.createDirectUpload("d", "a.bin", "x/y", 1, VALID_FOR, cacheControl))
                    .isSameAs(ticket);
            }
        }

        @Test
        @DisplayName("Should throw UNSUPPORTED_OPERATION for a Cache-Control it cannot fix")
        void shouldRefuseCacheControl() {
            assertUnsupported(() -> service.createDirectUpload("d", "a.bin", "x/y", 1, VALID_FOR, "no-store"));
        }
    }

    @Nested
    @DisplayName("store() with a Cache-Control of an implementation that keeps none")
    class StoreWithCacheControl {

        @Test
        @DisplayName("Should store through the method without the argument, whatever the value is")
        void shouldStoreWithoutCacheControl() {
            FileStorageService service = mock(FileStorageService.class, CALLS_REAL_METHODS);
            InputStream content = new ByteArrayInputStream(new byte[]{1});
            StoredFileInfo stored = new StoredFileInfo("a.bin", "uuid.bin", "d/uuid.bin", "x/y", 1L, "bin", "checksum");
            doReturn(stored).when(service).store(content, "a.bin", "x/y", "d");

            assertThat(service.store(content, "a.bin", "x/y", "d", "private, no-store")).isSameAs(stored);
            assertThat(service.store(content, "a.bin", "x/y", "d", null)).isSameAs(stored);
        }
    }

    private static void assertUnsupported(Runnable call) {
        assertThatThrownBy(call::run)
            .isInstanceOf(StorageException.class)
            .satisfies(e -> assertThat(((StorageException) e).getErrorCode())
                .isEqualTo(StorageException.StorageErrorCode.UNSUPPORTED_OPERATION));
    }
}
