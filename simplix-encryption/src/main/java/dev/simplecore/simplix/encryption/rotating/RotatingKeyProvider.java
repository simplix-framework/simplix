package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.provider.KeyProvider;
import dev.simplecore.simplix.encryption.provider.VersionedKey;

import javax.crypto.SecretKey;
import java.util.Map;

/**
 * Gives the keys of the purpose {@code encryption} of a {@link KeyRing} to the encryption service and the
 * converters. While the ring has no key to give out, its {@link KeyUnavailableException} is passed on.
 */
public final class RotatingKeyProvider implements KeyProvider {

    private static final String PURPOSE = "encryption";

    private final KeyRing ring;

    /** @param ring Holds the keys, also of the purpose {@code encryption} */
    public RotatingKeyProvider(KeyRing ring) {
        this.ring = ring;
    }

    @Override
    public SecretKey getCurrentKey() {
        return current().key();
    }

    @Override
    public SecretKey getKey(String version) {
        return ring.key(PURPOSE, version);
    }

    @Override
    public String getCurrentVersion() {
        return current().version();
    }

    @Override
    public VersionedKey current() {
        return ring.current(PURPOSE);
    }

    /** @throws UnsupportedOperationException always, since every server has to learn of a new key before its use */
    @Override
    public String rotateKey() {
        throw new UnsupportedOperationException("Keys of the rotating provider are rotated by KeyRotation");
    }

    /** @return true, since the settings are checked before there is a ring; it says nothing about the store */
    @Override
    public boolean isConfigured() {
        return true;
    }

    @Override
    public String getName() {
        return "RotatingKeyProvider";
    }

    /** Tells the state as last polled, also while no key is given out. */
    @Override
    public Map<String, Object> getKeyStatistics() {
        return Map.of(
                "provider", getName(),
                "currentVersion", ring.writeVersion(PURPOSE).orElse("none"),
                "configured", isConfigured(),
                "available", ring.available(PURPOSE));
    }
}
