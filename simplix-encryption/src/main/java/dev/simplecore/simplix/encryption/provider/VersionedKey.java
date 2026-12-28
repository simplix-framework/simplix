package dev.simplecore.simplix.encryption.provider;

import javax.crypto.SecretKey;

/**
 * A key together with the version it belongs to, read as one so that a ciphertext is never
 * labelled with another key's version.
 *
 * @param version Key version identifier
 * @param key     Key of that version
 */
public record VersionedKey(String version, SecretKey key) {

    @Override
    public String toString() {
        return "VersionedKey[version=" + version + "]";
    }
}
