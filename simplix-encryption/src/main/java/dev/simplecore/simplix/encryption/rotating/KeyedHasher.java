package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.provider.VersionedKey;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.List;

/**
 * HMAC-SHA256 of a text under the keys of a purpose, for a column that rows are looked up by, such as
 * the hash of an email address. The hash is stored beside its key version. Since a row may have been
 * hashed with any held version, a lookup compares with all {@link #candidates} by {@code IN}.
 *
 * <p>The text is hashed as UTF-8, as it is given. Normalising it, such as lower case for an email
 * address, is up to the caller, who has to do so the same way for storing and for looking up.
 *
 * <p>Safe for use by several threads.
 */
public final class KeyedHasher {

    private static final String ALGORITHM = "HmacSHA256";

    /**
     * A hash and the version of the key it was made with.
     *
     * @param value      64 lower case hexadecimal digits
     * @param keyVersion Version of the key
     */
    public record KeyedHash(String value, String keyVersion) {
    }

    private final KeyRing ring;

    /** @param ring Gives the keys */
    public KeyedHasher(KeyRing ring) {
        this.ring = ring;
    }

    /**
     * The hash to store, made with the version to write with now.
     *
     * @return null for a null or empty text
     * @throws KeyUnavailableException while the purpose is in error or has no version record
     */
    public KeyedHash hash(String purpose, String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        VersionedKey current = ring.current(purpose);
        return hash(current.key(), current.version(), text);
    }

    /**
     * The hashes a stored one of this text can be, one per held version and ascending by number.
     *
     * @return an empty list for a null or empty text
     * @throws KeyUnavailableException while the purpose is in error or has no version record
     */
    public List<KeyedHash> candidates(String purpose, String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        return ring.retained(purpose).entrySet().stream()
                .map(held -> hash(held.getValue(), held.getKey(), text))
                .toList();
    }

    private static KeyedHash hash(SecretKey key, String version, String text) {
        try {
            // A Mac holds the state of one computation, so each call takes its own
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            byte[] digest = mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
            return new KeyedHash(HexFormat.of().formatHex(digest), version);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot compute " + ALGORITHM, e);
        }
    }
}
