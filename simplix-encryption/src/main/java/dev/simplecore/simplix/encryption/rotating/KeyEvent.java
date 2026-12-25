package dev.simplecore.simplix.encryption.rotating;

/**
 * Something about the keys that the application may record or pass on to an operator. It never
 * carries a key value.
 *
 * @param type    What has happened
 * @param purpose Purpose of the key
 * @param version Version of the key; null when the event is about no single one
 * @param job     Job that failed; null for the other types
 * @param reason  Why; null when the type says it all
 * @param forced  Whether it happened because the operator had declared a key missing
 */
public record KeyEvent(Type type, String purpose, String version, String job, String reason, boolean forced) {

    public enum Type {

        /** A purpose has been in error for the time after which this is reported. */
        STORE_UNAVAILABLE,

        /** Data names a version that has no key in the store. */
        KEY_MISSING,

        /**
         * A forced start made the key {@code version}. The missing version is {@code previous} of the
         * version record. Meant for the audit log of the application, not as a notice.
         */
        KEY_REPLACED,

        /** A rotation, conversion or deletion ended with an error or left data behind. */
        JOB_FAILED,

        /** A key was deleted because nothing uses it. */
        KEY_DELETED
    }
}
