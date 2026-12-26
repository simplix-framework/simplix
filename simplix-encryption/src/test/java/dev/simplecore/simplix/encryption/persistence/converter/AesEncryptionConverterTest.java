package dev.simplecore.simplix.encryption.persistence.converter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.simplecore.simplix.encryption.provider.KeyProvider;
import dev.simplecore.simplix.encryption.provider.SimpleKeyProvider;
import dev.simplecore.simplix.encryption.rotating.KeyDeclaredMissingException;
import dev.simplecore.simplix.encryption.rotating.KeyUnavailableException;
import dev.simplecore.simplix.encryption.service.EncryptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
@DisplayName("AesEncryptionConverter Tests")
class AesEncryptionConverterTest {

    @Mock
    private EncryptionService encryptionService;

    private AesEncryptionConverter converter;

    @BeforeEach
    void setUp() {
        converter = new AesEncryptionConverter();
        converter.setEncryptionService(encryptionService);
    }

    private static EncryptionService realEncryptionService() {
        SimpleKeyProvider keyProvider = new SimpleKeyProvider();
        ReflectionTestUtils.setField(keyProvider, "staticKey", "converter-test-static-key");
        keyProvider.initialize();
        return new EncryptionService(keyProvider);
    }

    @Nested
    @DisplayName("convertToDatabaseColumn()")
    class ConvertToDatabaseColumnTests {

        @Test
        @DisplayName("Should return null for null input")
        void shouldReturnNullForNullInput() {
            String result = converter.convertToDatabaseColumn(null);

            assertThat(result).isNull();
        }

        @Test
        @DisplayName("Should return empty string for empty input")
        void shouldReturnEmptyForEmptyInput() {
            String result = converter.convertToDatabaseColumn("");

            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("Should encrypt plain text and return encrypted data")
        void shouldEncryptPlainText() {
            EncryptionService.EncryptedData encryptedData =
                new EncryptionService.EncryptedData("v1:iv:cipher", "v1");
            when(encryptionService.encrypt("plain text")).thenReturn(encryptedData);

            String result = converter.convertToDatabaseColumn("plain text");

            assertThat(result).isEqualTo("v1:iv:cipher");
            verify(encryptionService).encrypt("plain text");
        }

        @Test
        @DisplayName("Should encrypt a value that looks like ciphertext and read it back unchanged")
        void aValueThatLooksLikeCiphertextIsEncrypted() {
            AesEncryptionConverter real = new AesEncryptionConverter();
            real.setEncryptionService(realEncryptionService());

            for (String typed : new String[] {"v9:a:b", "v1:a:b"}) {
                String column = real.convertToDatabaseColumn(typed);

                assertThat(column).isNotEqualTo(typed);
                assertThat(real.convertToEntityAttribute(column)).isEqualTo(typed);
            }
        }

        @Test
        @DisplayName("Should throw when encryption service is not available")
        void shouldThrowWhenEncryptionServiceNotAvailable() {
            AesEncryptionConverter unwired = new AesEncryptionConverter();

            assertThatThrownBy(() -> unwired.convertToDatabaseColumn("plain text"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Encryption service not initialized");
        }

        @Test
        @DisplayName("Should throw when encryption returns null")
        void shouldThrowWhenEncryptionReturnsNull() {
            when(encryptionService.encrypt("text")).thenReturn(null);

            assertThatThrownBy(() -> converter.convertToDatabaseColumn("text"))
                .isInstanceOf(RuntimeException.class);
        }

        @Test
        @DisplayName("Should throw when encryption returns EncryptedData with null data")
        void shouldThrowWhenEncryptedDataIsNull() {
            EncryptionService.EncryptedData nullData =
                new EncryptionService.EncryptedData(null, "v1");
            when(encryptionService.encrypt("text")).thenReturn(nullData);

            // IllegalStateException is caught by the outer try-catch and wrapped in RuntimeException
            assertThatThrownBy(() -> converter.convertToDatabaseColumn("text"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Failed to encrypt sensitive data")
                .hasCauseInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("Should pass KeyUnavailableException through unwrapped")
        void unavailableKeyIsNotWrappedOnWrite() {
            when(encryptionService.encrypt("text"))
                .thenThrow(new KeyUnavailableException("encryption", "poll failed"));

            assertThatThrownBy(() -> converter.convertToDatabaseColumn("text"))
                .isExactlyInstanceOf(KeyUnavailableException.class);
        }

        @Test
        @DisplayName("Should wrap encryption failure in RuntimeException")
        void shouldWrapEncryptionFailure() {
            when(encryptionService.encrypt("text"))
                .thenThrow(new RuntimeException("Encryption failed"));

            assertThatThrownBy(() -> converter.convertToDatabaseColumn("text"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Failed to encrypt sensitive data");
        }
    }

    @Nested
    @DisplayName("convertToEntityAttribute()")
    class ConvertToEntityAttributeTests {

        @Test
        @DisplayName("Should return null for null input")
        void shouldReturnNullForNullInput() {
            String result = converter.convertToEntityAttribute(null);

            assertThat(result).isNull();
        }

        @Test
        @DisplayName("Should return empty string for empty input")
        void shouldReturnEmptyForEmptyInput() {
            String result = converter.convertToEntityAttribute("");

            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("Should decrypt encrypted data")
        void shouldDecryptEncryptedData() {
            String encrypted = "v1:iv:cipher";
            when(encryptionService.isEncrypted(encrypted)).thenReturn(true);
            when(encryptionService.decrypt(encrypted)).thenReturn("plain text");

            String result = converter.convertToEntityAttribute(encrypted);

            assertThat(result).isEqualTo("plain text");
            verify(encryptionService).decrypt(encrypted);
        }

        @Test
        @DisplayName("Should return data as-is when not encrypted (legacy data)")
        void shouldReturnAsIsWhenNotEncrypted() {
            String plainData = "legacy plain text";
            when(encryptionService.isEncrypted(plainData)).thenReturn(false);

            String result = converter.convertToEntityAttribute(plainData);

            assertThat(result).isEqualTo(plainData);
            verify(encryptionService, never()).decrypt(anyString());
        }

        @Test
        @DisplayName("Should throw when encryption service is not available")
        void shouldThrowWhenEncryptionServiceNotAvailable() {
            AesEncryptionConverter unwired = new AesEncryptionConverter();

            assertThatThrownBy(() -> unwired.convertToEntityAttribute("v1:iv:cipher"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Encryption service not initialized");
        }

        @Test
        @DisplayName("Should attempt decryption when isEncrypted check throws exception")
        void shouldAttemptDecryptionWhenIsEncryptedCheckFails() {
            when(encryptionService.isEncrypted("encrypted"))
                .thenThrow(new RuntimeException("Check failed"));
            when(encryptionService.decrypt("encrypted")).thenReturn("decrypted");

            String result = converter.convertToEntityAttribute("encrypted");

            assertThat(result).isEqualTo("decrypted");
        }

        @Test
        @DisplayName("Should pass KeyUnavailableException through unwrapped")
        void unavailableKeyIsNotWrappedOnRead() {
            when(encryptionService.isEncrypted("v1:iv:cipher")).thenReturn(true);
            when(encryptionService.decrypt("v1:iv:cipher"))
                .thenThrow(new KeyUnavailableException("encryption", "poll failed"));

            assertThatThrownBy(() -> converter.convertToEntityAttribute("v1:iv:cipher"))
                .isExactlyInstanceOf(KeyUnavailableException.class);
        }

        @Test
        @DisplayName("Should read a value under a key declared missing as empty, without a log per value")
        void aValueUnderADeclaredMissingKeyReadsAsAnEmptyString() {
            KeyProvider keyProvider = mock(KeyProvider.class);
            when(keyProvider.getKey("v1")).thenThrow(new KeyDeclaredMissingException("encryption", "v1"));
            EncryptionService service = new EncryptionService(keyProvider);
            AesEncryptionConverter text = new AesEncryptionConverter();
            text.setEncryptionService(service);
            AesEncryptionBytesConverter bytes = new AesEncryptionBytesConverter();
            bytes.setEncryptionService(service);
            ListAppender<ILoggingEvent> log = new ListAppender<>();
            log.start();
            Logger logger = (Logger) LoggerFactory.getLogger("dev.simplecore.simplix.encryption");
            logger.addAppender(log);

            try {
                assertThatThrownBy(() -> service.decrypt("v1:aXY=:Y2lwaGVy"))
                    .isExactlyInstanceOf(KeyDeclaredMissingException.class);
                assertThat(text.convertToEntityAttribute("v1:aXY=:Y2lwaGVy")).isEqualTo("");
                assertThat(bytes.convertToEntityAttribute("v1:aXY=:Y2lwaGVy")).isEmpty();
            } finally {
                logger.detachAppender(log);
            }

            assertThat(log.list).noneMatch(event -> event.getLevel().isGreaterOrEqual(Level.WARN));
        }

        @Test
        @DisplayName("Should log nothing of a plain text that looks like an encrypted one")
        void aPlainTextThatLooksEncryptedIsNotLogged(CapturedOutput output) {
            KeyProvider keyProvider = mock(KeyProvider.class);
            when(keyProvider.getKey("visitor")).thenThrow(new IllegalArgumentException("No key visitor"));
            AesEncryptionConverter text = new AesEncryptionConverter();
            text.setEncryptionService(new EncryptionService(keyProvider));

            for (String value : List.of("visitor:Kims:Park", "visitor:Kims Park:Seoul")) {
                assertThatThrownBy(() -> text.convertToEntityAttribute(value))
                    .hasMessage("Failed to decrypt sensitive data");
            }

            assertThat(output).contains("Failed to decrypt value")
                .doesNotContain("visitor", "Kims", "Park", "Illegal base64 character");
        }

        @Test
        @DisplayName("Should wrap decryption failure in RuntimeException")
        void shouldWrapDecryptionFailure() {
            when(encryptionService.isEncrypted("encrypted")).thenReturn(true);
            when(encryptionService.decrypt("encrypted"))
                .thenThrow(new RuntimeException("Decryption failed"));

            assertThatThrownBy(() -> converter.convertToEntityAttribute("encrypted"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Failed to decrypt sensitive data");
        }
    }

    @Nested
    @DisplayName("Constructor")
    class ConstructorTests {

        @Test
        @DisplayName("Should create with default constructor for JPA")
        void shouldCreateWithDefaultConstructor() {
            AesEncryptionConverter defaultConverter = new AesEncryptionConverter();
            assertThat(defaultConverter).isNotNull();
        }
    }

    @Nested
    @DisplayName("setEncryptionService()")
    class SetEncryptionServiceTests {

        @Test
        @DisplayName("Each converter keeps the service it was given when another converter is wired later")
        void eachConverterKeepsItsOwnService() {
            EncryptionService other = mock(EncryptionService.class);
            when(encryptionService.isEncrypted("v1:iv:cipher")).thenReturn(true);
            when(encryptionService.decrypt("v1:iv:cipher")).thenReturn("from its own context");

            // A second application context wires its own converter in the same JVM.
            AesEncryptionConverter otherConverter = new AesEncryptionConverter();
            otherConverter.setEncryptionService(other);

            assertThat(converter.convertToEntityAttribute("v1:iv:cipher")).isEqualTo("from its own context");
            verifyNoInteractions(other);
        }
    }

    @Nested
    @DisplayName("Service of the application context")
    class ContextServiceTests {

        @Mock
        private ObjectProvider<EncryptionService> contextService;

        private final AesEncryptionConverter wired = new AesEncryptionConverter();

        @BeforeEach
        void wire() {
            wired.setContextService(contextService);
        }

        @Test
        @DisplayName("Should ask for the service with the first value, and once")
        void asksWithTheFirstValue() {
            verifyNoInteractions(contextService);
            when(contextService.getIfAvailable()).thenReturn(realEncryptionService());

            String column = wired.convertToDatabaseColumn("secret");

            assertThat(wired.convertToEntityAttribute(column)).isEqualTo("secret");
            verify(contextService).getIfAvailable();
        }

        @Test
        @DisplayName("Should use the service set by hand instead, whichever came first")
        void aServiceSetByHandWins() {
            AesEncryptionConverter setBefore = new AesEncryptionConverter();
            setBefore.setEncryptionService(encryptionService);
            setBefore.setContextService(contextService);
            wired.setEncryptionService(encryptionService);
            when(encryptionService.encrypt("secret"))
                .thenReturn(new EncryptionService.EncryptedData("v1:iv:cipher", "v1"));

            assertThat(setBefore.convertToDatabaseColumn("secret")).isEqualTo("v1:iv:cipher");
            assertThat(wired.convertToDatabaseColumn("secret")).isEqualTo("v1:iv:cipher");
            verifyNoInteractions(contextService);
        }

        @Test
        @DisplayName("Should pass on why the service cannot be created, and ask again for the next value")
        void aServiceThatCannotBeCreatedIsAskedForAgain() {
            BeanCreationException failure = new BeanCreationException("Cannot read the key store");
            when(contextService.getIfAvailable()).thenThrow(failure).thenThrow(failure)
                .thenReturn(realEncryptionService());

            assertThatThrownBy(() -> wired.convertToDatabaseColumn("secret")).isSameAs(failure);
            assertThatThrownBy(() -> wired.convertToEntityAttribute("v1:iv:cipher")).isSameAs(failure);
            assertThat(wired.convertToDatabaseColumn("secret")).isNotEqualTo("secret");
        }

        @Test
        @DisplayName("Should throw when the context has no service")
        void aContextWithoutAService() {
            assertThatThrownBy(() -> wired.convertToDatabaseColumn("secret"))
                .isInstanceOf(IllegalStateException.class).hasMessage("Encryption service not initialized");
            assertThatThrownBy(() -> wired.convertToEntityAttribute("v1:iv:cipher"))
                .isInstanceOf(IllegalStateException.class).hasMessage("Encryption service not initialized");
        }
    }
}
