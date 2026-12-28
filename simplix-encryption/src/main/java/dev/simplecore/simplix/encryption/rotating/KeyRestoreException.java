package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.core.exception.ErrorCode;
import dev.simplecore.simplix.core.exception.SimpliXGeneralException;

/**
 * Thrown when a key or a version record is not restored for what the store holds. A store that cannot
 * be read or written throws a {@link KeyStoreException} instead.
 */
public class KeyRestoreException extends SimpliXGeneralException {

    /** Why nothing was restored. */
    public enum Reason {

        /** There is a key of this version. */
        KEY_EXISTS,

        /** There is a version record that can be read. */
        RECORD_EXISTS,

        /** The store holds nothing to restore from. */
        NOTHING_RETAINED,

        /** The deleted keys of this version are not all the same. */
        VALUES_DIFFER,

        /** Another one wrote the version record first. */
        CHANGED_BY_ANOTHER
    }

    private final Reason reason;

    /**
     * @param reason  Why nothing was restored
     * @param message Must contain neither key material nor the content of a record
     */
    KeyRestoreException(Reason reason, String message) {
        super(ErrorCode.GEN_CONFLICT, message, null);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
