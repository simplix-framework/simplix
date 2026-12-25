package dev.simplecore.simplix.encryption.rotating;

import java.util.Locale;

/**
 * What happens to the data made with an old key of a purpose. The rule is stored with each key.
 */
public enum DataRule {

    /** Data moves to the new key. */
    CONVERT,

    /** No original exists, the key stays while a row uses it. */
    KEEP;

    /** @return the form stored with a key */
    public String tag() {
        return name().toLowerCase(Locale.ROOT);
    }
}
