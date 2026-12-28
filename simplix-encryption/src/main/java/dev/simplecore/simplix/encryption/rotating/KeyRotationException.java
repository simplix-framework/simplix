package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.core.exception.ErrorCode;
import dev.simplecore.simplix.core.exception.SimpliXGeneralException;

import java.time.Instant;

/**
 * Thrown when a purpose is not rotated for what its version record or its keys say. A store that
 * cannot be read or written throws a {@link KeyStoreException} instead.
 */
public class KeyRotationException extends SimpliXGeneralException {

    /** Why the purpose was not rotated. */
    public enum Reason {

        /** The purpose has no version record. */
        NO_RECORD,

        /** The switch to the current version is still to come. */
        SWITCH_PENDING,

        /** The current version is not the expected one. */
        UNEXPECTED_VERSION,

        /** The new key does not read back as it was written; it stays unused. */
        READ_BACK_DIFFERS,

        /**
         * Another rotation got ahead, or an earlier attempt stored the new key and stopped before it was
         * published. Ask {@link KeyRotation#next} for the next change: when the current version has not
         * changed, the key was not replaced, and that change can be carried out.
         */
        CHANGED_BY_ANOTHER
    }

    private final Reason reason;
    private final Instant switchAt;

    KeyRotationException(Reason reason, String message) {
        this(reason, message, null);
    }

    /**
     * @param reason   Why the purpose was not rotated
     * @param message  Must not contain key material
     * @param switchAt Instant of the pending switch; null for every other reason
     */
    KeyRotationException(Reason reason, String message, Instant switchAt) {
        super(reason == Reason.READ_BACK_DIFFERS ? ErrorCode.EXT_SERVICE_ERROR : ErrorCode.GEN_CONFLICT,
                message, null);
        this.reason = reason;
        this.switchAt = switchAt;
    }

    public Reason reason() {
        return reason;
    }

    /** @return the instant of the pending switch for {@link Reason#SWITCH_PENDING}; null otherwise */
    public Instant switchAt() {
        return switchAt;
    }
}
