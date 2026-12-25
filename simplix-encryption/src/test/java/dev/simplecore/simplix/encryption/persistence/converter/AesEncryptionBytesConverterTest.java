package dev.simplecore.simplix.encryption.persistence.converter;

import dev.simplecore.simplix.encryption.provider.SimpleKeyProvider;
import dev.simplecore.simplix.encryption.rotating.KeyUnavailableException;
import dev.simplecore.simplix.encryption.service.EncryptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("AesEncryptionBytesConverter")
class AesEncryptionBytesConverterTest {

    @Mock
    private EncryptionService encryptionService;

    private final AesEncryptionConverter textConverter = new AesEncryptionConverter();

    private final AesEncryptionBytesConverter converter = new AesEncryptionBytesConverter();

    @BeforeEach
    void setUp() {
        textConverter.setEncryptionService(encryptionService);
        converter.setEncryptionService(encryptionService);
    }

    @Test
    @DisplayName("writes the same column the text converter writes for the same plaintext")
    void writesTheTextConvertersColumn() {
        when(encryptionService.encrypt("secret-key"))
                .thenReturn(new EncryptionService.EncryptedData("v1:cipher", "v1"));

        String column = converter.convertToDatabaseColumn("secret-key".getBytes(StandardCharsets.UTF_8));

        assertThat(column).isEqualTo(textConverter.convertToDatabaseColumn("secret-key"));
    }

    @Test
    @DisplayName("encrypts a value that looks like ciphertext and reads it back unchanged")
    void aValueThatLooksLikeCiphertextIsEncrypted() {
        SimpleKeyProvider keyProvider = new SimpleKeyProvider();
        ReflectionTestUtils.setField(keyProvider, "staticKey", "converter-test-static-key");
        keyProvider.initialize();
        AesEncryptionBytesConverter real = new AesEncryptionBytesConverter();
        real.setEncryptionService(new EncryptionService(keyProvider));

        for (String typed : new String[] {"v9:a:b", "v1:a:b"}) {
            byte[] bytes = typed.getBytes(StandardCharsets.UTF_8);
            String column = real.convertToDatabaseColumn(bytes);

            assertThat(column).isNotEqualTo(typed);
            assertThat(real.convertToEntityAttribute(column)).isEqualTo(bytes);
        }
    }

    @Test
    @DisplayName("reads a column back as the plaintext bytes")
    void readsPlaintextBytes() {
        when(encryptionService.isEncrypted("v1:cipher")).thenReturn(true);
        when(encryptionService.decrypt("v1:cipher")).thenReturn("secret-key");

        assertThat(converter.convertToEntityAttribute("v1:cipher"))
                .isEqualTo("secret-key".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("passes KeyUnavailableException through unwrapped both ways")
    void unavailableKeyIsNotWrapped() {
        when(encryptionService.encrypt("secret-key"))
                .thenThrow(new KeyUnavailableException("encryption", "poll failed"));
        when(encryptionService.isEncrypted("v1:cipher")).thenReturn(true);
        when(encryptionService.decrypt("v1:cipher"))
                .thenThrow(new KeyUnavailableException("encryption", "poll failed"));

        assertThatThrownBy(() -> converter.convertToDatabaseColumn("secret-key".getBytes(StandardCharsets.UTF_8)))
                .isExactlyInstanceOf(KeyUnavailableException.class);
        assertThatThrownBy(() -> converter.convertToEntityAttribute("v1:cipher"))
                .isExactlyInstanceOf(KeyUnavailableException.class);
    }

    @Test
    @DisplayName("passes null through both ways")
    void nullPassesThrough() {
        assertThat(converter.convertToDatabaseColumn(null)).isNull();
        assertThat(converter.convertToEntityAttribute(null)).isNull();
    }

    @Test
    @DisplayName("erase overwrites every byte")
    void eraseOverwrites() {
        byte[] secret = "secret-key".getBytes(StandardCharsets.UTF_8);

        AesEncryptionBytesConverter.erase(secret);
        AesEncryptionBytesConverter.erase(null);

        assertThat(secret).containsOnly((byte) 0);
    }
}
