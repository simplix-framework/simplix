package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.core.exception.ErrorCode;
import dev.simplecore.simplix.core.exception.SimpliXGeneralException;

/**
 * Thrown while the key of a purpose cannot be provided. It answers 503 and is passed to the caller
 * unwrapped, because the same request succeeds once the key can be read again.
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
