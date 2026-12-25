package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;

import java.nio.file.Path;
import java.time.Clock;

/** Makes the {@link KeyStore} that the settings name. */
public final class KeyStores {

    private KeyStores() {
    }

    /**
     * Asks the store for nothing yet, see {@link KeyStore#verify()}. An S3 store is
     * {@link AutoCloseable}, for its client.
     *
     * @throws IllegalArgumentException when a setting is missing or wrong
     */
    public static KeyStore create(Rotating settings) {
        KeySettings.of(settings);
        return switch (settings.getStore()) {
            case FILE -> new FileKeyStore(Path.of(settings.getFile().getDirectory()), settings.getRecovery(),
                    Clock.systemUTC());
            case S3 -> S3KeyStores.create(settings);
        };
    }
}
