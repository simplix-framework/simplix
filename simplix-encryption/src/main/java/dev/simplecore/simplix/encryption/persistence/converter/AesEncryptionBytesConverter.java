package dev.simplecore.simplix.encryption.persistence.converter;

import dev.simplecore.simplix.encryption.service.EncryptionService;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * JPA AttributeConverter that holds an encrypted secret as {@code byte[]} in Java.
 *
 * <p>For a value the application must be able to erase. A {@code String} cannot be overwritten and stays in the
 * heap until a collector moves it; an attribute of bytes can be cleared with {@link #erase(byte[])} the moment the
 * work is done.
 *
 * <p>The column holds the same AES ciphertext text that {@link AesEncryptionConverter} writes for the same UTF-8
 * plaintext, so a {@code String} attribute can switch to this converter without a schema or data change. As
 * there, a value whose key is declared missing reads as empty, here an empty array, and the encryption service
 * is asked for with the first value.
 *
 * <p>The decrypted text exists briefly as a {@code String} inside {@link #convertToEntityAttribute(String)};
 * JPA offers no way to avoid that. What this removes is the copy that would otherwise live on the entity for as
 * long as the persistence context does.
 *
 * <pre>
 * {@code
 * @Convert(converter = AesEncryptionBytesConverter.class)
 * @Column(name = "signing_key", length = 1000)
 * private byte[] signingKey;
 * }
 * </pre>
 */
@Converter(autoApply = false)
public class AesEncryptionBytesConverter implements AttributeConverter<byte[], String> {

    private final AesEncryptionConverter text = new AesEncryptionConverter();

    /**
     * Gives a converter that Spring does not create its service; the text converter it delegates to writes and
     * reads with it. It takes precedence over the service of the application context.
     *
     * @param service the encryption service to write and read with
     */
    public void setEncryptionService(EncryptionService service) {
        text.setEncryptionService(service);
    }

    /** @param service Finds the encryption service of the application context this converter belongs to */
    @Autowired
    void setContextService(ObjectProvider<EncryptionService> service) {
        text.setContextService(service);
    }

    @Override
    public String convertToDatabaseColumn(byte[] attribute) {
        if (attribute == null) {
            return null;
        }
        return text.convertToDatabaseColumn(new String(attribute, StandardCharsets.UTF_8));
    }

    @Override
    public byte[] convertToEntityAttribute(String column) {
        if (column == null) {
            return null;
        }
        String plain = text.convertToEntityAttribute(column);
        return plain == null ? null : plain.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Overwrites a secret this converter produced.
     *
     * @param secret the bytes to erase; null and empty are no-ops
     */
    public static void erase(byte[] secret) {
        if (secret != null) {
            Arrays.fill(secret, (byte) 0);
        }
    }
}
