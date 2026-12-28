package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;

/**
 * Reads the settings and makes the {@link KeyStore} that they name, without a bean: the start of the application
 * uses it, and so does a command that an application adds for rotating or restoring a key from a terminal.
 */
public final class KeyStores {

    private KeyStores() {
    }

    /**
     * Reads the settings, with or without a Spring context. They are checked by what takes them, such as
     * {@link #create}.
     */
    public static Rotating settings(Environment environment) {
        Binder binder = Binder.get(environment);
        Rotating settings = binder.bind(KeySettings.ROOT, Rotating.class).orElseGet(Rotating::new);
        // Binding leaves out a purpose whose rule is blank, so that it would look like one never declared,
        // or like the default. Without a rule in the settings it is refused
        binder.bind(KeySettings.ROOT + ".purposes", Bindable.mapOf(String.class, String.class)).orElse(Map.of())
                .forEach((purpose, rule) -> {
                    if (rule.isBlank()) {
                        settings.getPurposes().put(purpose, null);
                    }
                });
        return settings;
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
