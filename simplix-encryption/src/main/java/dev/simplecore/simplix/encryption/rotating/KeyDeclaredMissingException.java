package dev.simplecore.simplix.encryption.rotating;

/**
 * Thrown for a key that the operator has declared missing and the store does not hold. The data made
 * with it is unreadable for as long as the key is not restored, so the encryption converters read such
 * a value as empty. {@code EncryptionService} passes it on as it is.
 */
public class KeyDeclaredMissingException extends IllegalArgumentException {

    /**
     * @param purpose Purpose of the key
     * @param version Version that is declared missing
     */
    public KeyDeclaredMissingException(String purpose, String version) {
        super("Key " + version + " of purpose '" + purpose + "' is declared missing");
    }
}
