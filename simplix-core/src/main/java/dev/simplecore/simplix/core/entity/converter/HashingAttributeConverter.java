package dev.simplecore.simplix.core.entity.converter;


import dev.simplecore.simplix.core.security.hashing.HashingUtils;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * JPA AttributeConverter that automatically hashes values for storage and comparison.
 * This converter provides transparent hashing for fields that need to be searchable
 * but should not be stored in plain text.
 * <p>
 * Features:
 * - Automatically hashes plain text values when saving to database
 * - Prevents double-hashing by detecting already-hashed values
 * - Works transparently with JPA queries and comparisons
 * - One-way hashing (values cannot be reversed)
 * - Logs lengths only, never the value or its hash
 * <p>
 * A value counts as already hashed when it has the exact shape {@link HashingUtils#hash(String)}
 * produces: 43 Base64 characters followed by one {@code =} ({@link HashingUtils#isValidSha256Hash(String)}).
 * Such a value is stored and compared as given. This keeps an entity loaded from the database, whose
 * attribute holds the hash, unchanged on its next flush, and lets a query take a hash as its parameter.
 * Two consequences follow, which no check of the shape can remove:
 * <ul>
 *   <li>A plain value that happens to have that shape, such as a 32-byte secret in standard padded
 *       Base64, is stored as given, not hashed. Do not put such values through this converter;
 *       hash them with {@link HashingUtils#hash(String)} or store them in another form.</li>
 *   <li>A query through the converted attribute matches a stored row when it is given the stored hash
 *       itself. A caller that looks a row up by a secret received from outside (a token, a key) must
 *       not pass that input to the query as it came: whoever holds the stored hash could present it in
 *       place of the secret. Hash the input with {@link HashingUtils#hash(String)} and compare against
 *       a column that is not converted, or refuse an input that has the shape of a hash.</li>
 * </ul>
 * <p>
 * Usage:
 * <pre>
 * @Column(name = "email_hashed")
 * @Convert(converter = HashingAttributeConverter.class)
 * private String emailHashed;
 * </pre>
 */
@Converter(autoApply = false)  // Don't auto-apply to all String fields, use @Convert annotation explicitly
@Component
@Slf4j
public class HashingAttributeConverter implements AttributeConverter<String, String> {

    /**
     * Default constructor for JPA
     */
    public HashingAttributeConverter() {
    }

    /**
     * Converts the entity attribute value to database column value.
     * Automatically hashes the value if it's not already hashed.
     *
     * @param attribute The entity attribute value (plain text or already hashed)
     * @return The hashed value for database storage
     */
    @Override
    public String convertToDatabaseColumn(String attribute) {
        log.trace("convertToDatabaseColumn called with input: {}",
                attribute == null ? "null" : "length=" + attribute.length());

        if (attribute == null || attribute.isEmpty()) {
            return attribute;
        }

        try {
            // Check if already hashed to prevent double-hashing
            if (isAlreadyHashed(attribute)) {
                log.trace("Value is already hashed (length: {}), storing as-is", attribute.length());
                return attribute;
            }

            // Hash the plain text value
            String hashed = HashingUtils.hash(attribute);
            log.trace("Hashed value for database: input length={}, hash length={}",
                    attribute.length(), hashed.length());
            return hashed;
        } catch (Exception e) {
            log.error("Hashing failed", e);
            throw new RuntimeException("Failed to hash value", e);
        }
    }

    /**
     * Converts the database column value to entity attribute value.
     * Since hashing is one-way, this returns the hashed value as-is.
     *
     * @param dbData The database column value (hashed)
     * @return The hashed value (cannot be reversed)
     */
    @Override
    public String convertToEntityAttribute(String dbData) {
        // Hashing is one-way, so we return the hashed value as-is
        // The entity will contain the hashed value, not the plain text
        return dbData;
    }

    /**
     * Checks if a value is already hashed: the exact shape of a SHA-256 hash in Base64
     * (43 characters and one {@code =}), as {@link HashingUtils#hash(String)} produces it.
     *
     * @param value The value to check
     * @return true if the value appears to be already hashed
     */
    private boolean isAlreadyHashed(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }

        // Use the hashing utility's validation
        return HashingUtils.isValidSha256Hash(value);
    }
}