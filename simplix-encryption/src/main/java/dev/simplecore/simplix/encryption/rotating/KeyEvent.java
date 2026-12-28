package dev.simplecore.simplix.encryption.rotating;

/**
 * Something about the keys that the application may record or pass on to an operator. It never
 * carries a key value.
 *
 * @param type    What has happened
 * @param purpose Purpose of the key
 * @param version Version of the key; null when the event is about no single one
 * @param job     Job that failed; null for the other types
 * @param reason  Why; null when the type says it all. {@code current} for a {@link Type#KEY_MISSING} of the
 *                maintenance whose key is the one the servers write with: only their memory holds it then
 * @param forced  True only in the events of a start about a key that the operator has declared missing in
 *                {@code allow-missing}; the maintenance always sends false
 */
public record KeyEvent(Type type, String purpose, String version, String job, String reason, boolean forced) {

    public enum Type {

        /**
         * A purpose has been in error for the time after which this is reported. The lack of a key to write with
         * that the operator has declared missing is no such error: the time starts anew with the next other one.
         */
        STORE_UNAVAILABLE,

        /**
         * The store has no key of a version that data names, or that the servers write with. A start that is
         * refused for it sends this first.
         */
        KEY_MISSING,

        /**
         * A forced start made the key {@code version}. The missing version is {@code previous} of the
         * version record. Meant for the audit log of the application, not as a notice.
         */
        KEY_REPLACED,

        /**
         * A conversion or a deletion ended with an error or left data behind. A rotation that fails sends no
         * event: {@link KeyRotation} throws.
         */
        JOB_FAILED,

        /** A key was deleted because nothing uses it. */
        KEY_DELETED
    }
}
