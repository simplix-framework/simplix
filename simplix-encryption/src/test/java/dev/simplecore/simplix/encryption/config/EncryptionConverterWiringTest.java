package dev.simplecore.simplix.encryption.config;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import dev.simplecore.simplix.encryption.persistence.converter.AesEncryptionBytesConverter;
import dev.simplecore.simplix.encryption.persistence.converter.AesEncryptionConverter;
import dev.simplecore.simplix.encryption.provider.SimpleKeyProvider;
import dev.simplecore.simplix.encryption.rotating.KeyStore;
import dev.simplecore.simplix.encryption.rotating.KeyStoreException;
import dev.simplecore.simplix.encryption.rotating.KeyStores;
import dev.simplecore.simplix.encryption.service.EncryptionService;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Id;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

/**
 * The converters as Hibernate gets them in an application with JPA, where the entity manager factory is made
 * before the other beans.
 */
class EncryptionConverterWiringTest {

    @TempDir
    private Path directory;

    @Test
    void aStoreThatCannotBeReadOnceStopsTheStart() {
        KeyStore store = mock(KeyStore.class, delegatesTo(fileStore("keys")));
        doThrow(new KeyStoreException("Cut off for a moment")).doNothing().when(store).verify();

        try (MockedStatic<KeyStores> stores = mockStatic(KeyStores.class, CALLS_REAL_METHODS)) {
            stores.when(() -> KeyStores.create(any())).thenReturn(store);
            rotating("keys").run(context -> assertThat(context).getFailure().rootCause()
                    .isInstanceOf(KeyStoreException.class).hasMessage("Cut off for a moment"));
        }
    }

    @Test
    void theConvertersOfAContextUseItsOwnService() {
        rotating("first").run(first -> rotating("second").run(second -> {
            for (ApplicationContext context : List.of(first, second)) {
                save(context, "secret");
            }
            for (ApplicationContext context : List.of(first, second)) {
                Secret read = readAll(context.getBean(EntityManagerFactory.class)).get(0);
                assertThat(read.text).isEqualTo("secret");
                assertThat(read.bytes).asString(StandardCharsets.UTF_8).isEqualTo("secret");
            }
            assertRowsAreOnlyReadableFor(first, second);
            assertRowsAreOnlyReadableFor(second, first);
        }));
    }

    @Test
    void aKeyProviderMayNeedTheEntityManagerFactory() {
        jpa("keys").withBean(ProviderOnTheDatabase.class).run(context -> {
            assertThat(context).hasNotFailed();
            save(context, "secret");
            assertThat(readAll(context.getBean(EntityManagerFactory.class))).singleElement()
                    .satisfies(read -> assertThat(read.text).isEqualTo("secret"));
        });
    }

    @Test
    void aUsageMayCountItsRowsThroughTheConverters() {
        rotating("keys").run(context -> save(context, "secret"));

        rotating("keys").withBean(UsageOnTheDatabase.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(UsageOnTheDatabase.class).texts).contains("secret");
        });
    }

    @Test
    void aBeanMaySaveWhileItIsCreated() {
        rotating("keys").withBean(SavesAtCreation.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(readAll(context.getBean(EntityManagerFactory.class))).singleElement()
                    .satisfies(read -> assertThat(read.text).isEqualTo("saved at creation"));
        });
    }

    // --- helpers

    /**
     * An application with JPA and a database that outlives it. Spring Cloud, which only the Vault provider
     * needs, is kept out of it: its release may not match the one of Spring Boot.
     */
    private ApplicationContextRunner jpa(String database) {
        return new ApplicationContextRunner().withUserConfiguration(Application.class).withPropertyValues(
                "spring.datasource.url=jdbc:h2:mem:" + directory.getFileName() + database + ";DB_CLOSE_DELAY=-1",
                "spring.jpa.hibernate.ddl-auto=update",
                "spring.cloud.vault.enabled=false",
                "spring.cloud.compatibility-verifier.enabled=false");
    }

    private ApplicationContextRunner rotating(String name) {
        return jpa(name).withPropertyValues("simplix.encryption.provider=rotating",
                "simplix.encryption.rotating.store=file",
                "simplix.encryption.rotating.file.directory=" + directory.resolve(name));
    }

    private KeyStore fileStore(String name) {
        Rotating settings = new Rotating();
        settings.setStore(Rotating.Store.FILE);
        settings.getFile().setDirectory(directory.resolve(name).toString());
        return KeyStores.create(settings);
    }

    /** Whether the converters of {@code own} have encrypted its row with the key of {@code own}. */
    private static void assertRowsAreOnlyReadableFor(ApplicationContext own, ApplicationContext other) {
        Map<String, Object> row = own.getBean(JdbcTemplate.class).queryForMap("select text, bytes from secret");
        assertThat(row.values()).allSatisfy(value -> {
            assertThat(own.getBean(EncryptionService.class).decrypt((String) value)).isEqualTo("secret");
            assertThatThrownBy(() -> other.getBean(EncryptionService.class).decrypt((String) value))
                    .isInstanceOf(EncryptionService.DecryptionException.class);
        });
    }

    private static void save(ApplicationContext context, String text) {
        save(context.getBean(EntityManagerFactory.class), text);
    }

    private static void save(EntityManagerFactory factory, String text) {
        try (EntityManager entities = factory.createEntityManager()) {
            entities.getTransaction().begin();
            entities.persist(new Secret(text));
            entities.getTransaction().commit();
        }
    }

    private static List<Secret> readAll(EntityManagerFactory factory) {
        try (EntityManager entities = factory.createEntityManager()) {
            return entities.createQuery("select s from Secret s", Secret.class).getResultList();
        }
    }

    /** No {@code @Configuration}: the component scan of the module would find it in every other test. */
    @EnableAutoConfiguration
    static class Application {
    }

    @Entity(name = "Secret")
    static class Secret {

        @Id
        private String id;

        @Convert(converter = AesEncryptionConverter.class)
        private String text;

        @Convert(converter = AesEncryptionBytesConverter.class)
        private byte[] bytes;

        protected Secret() {
        }

        Secret(String text) {
            this.id = UUID.randomUUID().toString();
            this.text = text;
            this.bytes = text.getBytes(StandardCharsets.UTF_8);
        }
    }

    /** As a provider that keeps its keys in a table. */
    static class ProviderOnTheDatabase extends SimpleKeyProvider {

        ProviderOnTheDatabase(EntityManagerFactory factory) {
        }
    }

    static class UsageOnTheDatabase extends RotatingKeyConfigurationTest.Rows {

        private final EntityManagerFactory factory;
        private final List<String> texts = new ArrayList<>();

        UsageOnTheDatabase(EntityManagerFactory factory) {
            super("encryption", Map.of());
            this.factory = factory;
        }

        @Override
        public Map<String, Long> countByVersion() {
            readAll(factory).forEach(secret -> texts.add(secret.text));
            return Map.of("v1", (long) texts.size());
        }
    }

    static class SavesAtCreation {

        SavesAtCreation(EntityManagerFactory factory) {
            save(factory, "saved at creation");
        }
    }
}
