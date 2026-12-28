package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.core.exception.ErrorCode;
import dev.simplecore.simplix.core.exception.SimpliXGeneralException;

/**
 * Thrown while the key of a purpose cannot be provided. The same request succeeds once the key can
 * be read again, so its error code stands for 503. {@code EncryptionService} and the encryption
 * converters pass it on as it is. A persistence provider wraps it when it is thrown from a converter,
 * so whoever writes the answer looks for it in the cause chain.
 */
public class KeyUnavailableException extends SimpliXGeneralException {

    /**
     * @param purpose Purpose whose key is unavailable
     * @param reason  Why it is unavailable; must not contain key material
     */
    public KeyUnavailableException(String purpose, String reason) {
        super(ErrorCode.EXT_SERVICE_UNAVAILABLE,
            "Key for purpose '" + purpose + "' is unavailable: " + reason, null);
    }
}
