package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.core.exception.ErrorCode;
import dev.simplecore.simplix.core.exception.SimpliXGeneralException;

/**
 * Thrown when a {@link KeyStore} cannot be read or written, or holds something that cannot be read.
 * Something that does not exist is no error. The message must not contain key material.
 */
public class KeyStoreException extends SimpliXGeneralException {

    public KeyStoreException(String message) {
        super(ErrorCode.EXT_SERVICE_ERROR, message, null);
    }

    public KeyStoreException(String message, Throwable cause) {
        super(ErrorCode.EXT_SERVICE_ERROR, message, cause, null);
    }
}
