package dev.simplecore.simplix.encryption.config;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import dev.simplecore.simplix.encryption.provider.KeyProvider;
import dev.simplecore.simplix.encryption.rotating.KeyBootstrap;
import dev.simplecore.simplix.encryption.rotating.KeyEvent;
import dev.simplecore.simplix.encryption.rotating.KeyMaintenance;
import dev.simplecore.simplix.encryption.rotating.KeyRestore;
import dev.simplecore.simplix.encryption.rotating.KeyRing;
import dev.simplecore.simplix.encryption.rotating.KeyRotation;
import dev.simplecore.simplix.encryption.rotating.KeyStore;
import dev.simplecore.simplix.encryption.rotating.KeyStores;
import dev.simplecore.simplix.encryption.rotating.KeyUsage;
import dev.simplecore.simplix.encryption.rotating.KeyedHasher;
import dev.simplecore.simplix.encryption.rotating.RotatingKeyProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Beans of the rotating key store, chosen by {@code simplix.encryption.provider=rotating} alone, in any
 * profile. The keys are loaded with the first bean that needs one, and checked before the web server
 * accepts requests.
 */
@Configuration
@ConditionalOnProperty(prefix = "simplix.encryption", name = "provider", havingValue = "rotating")
public class RotatingKeyConfiguration {

    private final Rotating settings;

    public RotatingKeyConfiguration(SimpliXEncryptionProperties properties, Environment environment) {
        this.settings = properties.getRotating();
        // Binding leaves out a purpose whose rule is blank, so that it would look like one never declared.
        // Without a rule in the settings it is refused
        Binder.get(environment)
                .bind("simplix.encryption.rotating.purposes", Bindable.mapOf(String.class, String.class))
                .orElse(Map.of())
                .forEach((purpose, rule) -> {
                    if (rule.isBlank()) {
                        settings.getPurposes().put(purpose, null);
                    }
                });
    }

    @Bean
    public KeyStore simplixKeyStore() {
        return KeyStores.create(settings);
    }

    @Bean
    public KeyEventPublisher simplixKeyEventPublisher(ApplicationEventPublisher events) {
        return new KeyEventPublisher(events);
    }

    @Bean
    public KeyBootstrap simplixKeyBootstrap(KeyStore simplixKeyStore, ObjectProvider<KeyUsage> usages,
                                            KeyEventPublisher events) {
        return KeyBootstrap.create(settings, simplixKeyStore, registered(usages), events);
    }

    @Bean
    public KeyRing simplixKeyRing(KeyStore simplixKeyStore, KeyBootstrap simplixKeyBootstrap,
                                  KeyEventPublisher events) {
        return KeyRing.create(settings, simplixKeyStore, simplixKeyBootstrap, events);
    }

    @Bean
    public KeyStart simplixKeyStart(KeyBootstrap simplixKeyBootstrap, KeyRing simplixKeyRing) {
        return new KeyStart(simplixKeyBootstrap, simplixKeyRing);
    }

    @Bean
    @Primary
    public KeyProvider rotatingKeyProvider(KeyRing simplixKeyRing) {
        return new RotatingKeyProvider(simplixKeyRing);
    }

    @Bean
    public KeyedHasher simplixKeyedHasher(KeyRing simplixKeyRing) {
        return new KeyedHasher(simplixKeyRing);
    }

    @Bean
    public KeyRotation simplixKeyRotation(KeyStore simplixKeyStore) {
        return KeyRotation.create(settings, simplixKeyStore);
    }

    @Bean
    public KeyMaintenance simplixKeyMaintenance(KeyStore simplixKeyStore, ObjectProvider<KeyUsage> usages,
                                                KeyEventPublisher events) {
        return KeyMaintenance.create(settings, simplixKeyStore, registered(usages), events);
    }

    @Bean
    public KeyRestore simplixKeyRestore(KeyStore simplixKeyStore) {
        return KeyRestore.create(settings, simplixKeyStore);
    }

    /** A usage often reads its data through the converters, which need the keys, so it is asked for at a count only. */
    private static Supplier<List<KeyUsage>> registered(ObjectProvider<KeyUsage> usages) {
        return () -> usages.stream().toList();
    }

    /**
     * Writes a warning line for every {@link KeyEvent} and passes the event on to the application, where
     * an {@code @EventListener} method with a {@code KeyEvent} parameter receives it.
     *
     * <p>A listener runs in the thread that polls the key store, or in the one of the start or the job the
     * event comes from. It must not block, or the keys grow too old to be used: slow work, such as sending
     * mail, belongs in another thread. A listener that throws during the start ends it.
     */
    @Slf4j
    @RequiredArgsConstructor
    public static class KeyEventPublisher implements Consumer<KeyEvent> {

        private final ApplicationEventPublisher events;

        @Override
        public void accept(KeyEvent event) {
            log.warn("⚠ {}", event);
            events.publishEvent(event);
        }
    }

    /**
     * Runs {@link KeyBootstrap#start} once all beans are there and before the web server, which starts in
     * phase 2147481599, accepts a request.
     */
    @RequiredArgsConstructor
    public static class KeyStart implements SmartLifecycle {

        private final KeyBootstrap bootstrap;
        private final KeyRing ring;
        private volatile boolean running;

        @Override
        public void start() {
            bootstrap.start(ring);
            running = true;
        }

        @Override
        public void stop() {
            running = false;
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public int getPhase() {
            return 0;
        }
    }
}
