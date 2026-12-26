package dev.simplecore.simplix.encryption.persistence.converter;

import dev.simplecore.simplix.encryption.rotating.KeyDeclaredMissingException;
import dev.simplecore.simplix.encryption.rotating.KeyUnavailableException;
import dev.simplecore.simplix.encryption.service.EncryptionService;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * JPA AttributeConverter for two-way AES encryption
 * <p>
 * Automatically encrypts data when saving to database and decrypts when loading from database.
 * Uses EncryptionService for AES-GCM authenticated encryption.
 * <p>
 * Usage:
 * <pre>
 * {@code
 * @Entity
 * public class UserAccount {
 *     @Convert(converter = AesEncryptionConverter.class)
 *     @Column(name = "email")
 *     private String email;  // Automatically encrypted/decrypted
 * }
 * }
 * </pre>
 * <p>
 * Features:
 * - AES-GCM with 256-bit keys
 * - Authenticated encryption (prevents tampering)
 * - Every non-empty value is encrypted on write, including one shaped like ciphertext
 * - Thread-safe
 * <p>
 * NOTE: Hibernate obtains this converter from the Spring context (Spring registers itself as
 * Hibernate's bean container), so each application context holds its own instance with its own
 * {@link EncryptionService}. The service is never shared between contexts: two contexts in one JVM
 * (cached test contexts, a second application) keep the keys their own configuration names.
 * <p>
 * The service is asked for with the first value and not when the converter is created: when Spring fails to
 * create a converter, for example because the key store cannot be read, Hibernate silently makes one without
 * a service, and the application would start and fail on every encrypted value.
 */
@Converter(autoApply = false)
@Component
@Slf4j
public class AesEncryptionConverter implements AttributeConverter<String, String> {

    private volatile EncryptionService encryptionService;
    private ObjectProvider<EncryptionService> contextService;

    /**
     * Creates a converter without a service. Spring gives it access to the one of its context, other callers
     * use {@link #setEncryptionService}.
     */
    public AesEncryptionConverter() {
    }

    /**
     * Gives a converter that Spring does not create its service. It takes precedence over the service of
     * the application context.
     *
     * @param service the encryption service to write and read with
     */
    public void setEncryptionService(EncryptionService service) {
        this.encryptionService = service;
    }

    /** @param service Finds the encryption service of the application context this converter belongs to */
    @Autowired
    void setContextService(ObjectProvider<EncryptionService> service) {
        this.contextService = service;
    }

    /** The service set by hand, or that of the context; null without either. A failure to create it is passed on. */
    private EncryptionService service() {
        if (encryptionService == null && contextService != null) {
            encryptionService = contextService.getIfAvailable();
        }
        return encryptionService;
    }

    /**
     * Encrypt plain text before saving to database
     *
     * @param plainText Plain text value
     * @return Encrypted value
     */
    @Override
    public String convertToDatabaseColumn(String plainText) {
        if (plainText == null || plainText.isEmpty()) {
            return plainText;
        }

        // Check if encryption service is available
        EncryptionService service = service();
        if (service == null) {
            log.error("Encryption service not available - cannot store sensitive data");
            throw new IllegalStateException("Encryption service not initialized");
        }

        // Encrypt the plain text value
        try {
            var encryptedData = service.encrypt(plainText);
            if (encryptedData != null && encryptedData.getData() != null) {
                log.debug("Value encrypted successfully");
                return encryptedData.getData();
            } else {
                log.error("Encryption returned null, cannot store data securely");
                throw new IllegalStateException("Encryption service returned null");
            }
        } catch (KeyUnavailableException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to encrypt value", e);
            throw new RuntimeException("Failed to encrypt sensitive data", e);
        }
    }

    /**
     * Decrypt encrypted value when loading from database
     * <p>
     * If value is not encrypted, returns as-is (for backward compatibility with existing plain text data)
     *
     * @param encryptedText Encrypted value from database
     * @return Decrypted plain text value; empty when the key of the value is declared missing
     */
    @Override
    public String convertToEntityAttribute(String encryptedText) {
        if (encryptedText == null || encryptedText.isEmpty()) {
            return encryptedText;
        }

        // Check if encryption service is available
        EncryptionService service = service();
        if (service == null) {
            log.error("Encryption service not available - cannot decrypt sensitive data");
            throw new IllegalStateException("Encryption service not initialized");
        }

        // Check if value is actually encrypted
        try {
            if (!service.isEncrypted(encryptedText)) {
                log.warn("Value not encrypted, returning as-is (legacy data?)");
                return encryptedText;
            }
        } catch (Exception e) {
            log.debug("Could not determine if value is encrypted, attempting decryption");
        }

        // Decrypt the encrypted value
        try {
            String decrypted = service.decrypt(encryptedText);
            log.debug("Value decrypted successfully");
            return decrypted;
        } catch (KeyDeclaredMissingException e) {
            // Not logged: a list of rows would flood the log, and the start has reported the version
            return "";
        } catch (KeyUnavailableException e) {
            throw e;
        } catch (Exception e) {
            // The messages of the causes may quote the value
            log.error("Failed to decrypt value: {}", e.getClass().getName());
            throw new RuntimeException("Failed to decrypt sensitive data", e);
        }
    }
}
