package dev.simplecore.simplix.hibernate.event.isolation;

import dev.simplecore.simplix.core.event.model.EventMessage;
import dev.simplecore.simplix.hibernate.event.config.EntityEventAutoConfiguration;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Several application contexts in one JVM, as a test suite keeps them: an entity event reaches the
 * context its {@code EntityManagerFactory} belongs to, and no other.
 */
@DisplayName("Entity events reach the context of their EntityManagerFactory")
class EntityEventContextIsolationTest {

    /** JPA configured by Spring Boot, whose vendor adapter hands Hibernate the bean container. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = IsolatedItem.class)
    static class BootApp {
        @Bean
        EventCollector eventCollector() {
            return new EventCollector();
        }
    }

    private static ConfigurableApplicationContext startBoot() {
        return new SpringApplicationBuilder(BootApp.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "spring.datasource.url=jdbc:h2:mem:isolation-" + System.nanoTime(),
                        "spring.jpa.hibernate.ddl-auto=create-drop",
                        "simplix.hibernate.cache.disabled=true")
                .run();
    }

    /**
     * JPA built by hand with a vendor adapter that is not a bean, as a second data source often is:
     * Hibernate then creates the listener itself, without the bean container.
     */
    @Configuration
    @Import(EntityEventAutoConfiguration.class)
    static class HandBuiltApp {
        @Bean
        DataSource dataSource() {
            return new DriverManagerDataSource("jdbc:h2:mem:isolation-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
        }

        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            LocalContainerEntityManagerFactoryBean factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(dataSource);
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setPackagesToScan(IsolatedItem.class.getPackageName());
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "create-drop"));
            return factory;
        }

        @Bean
        PlatformTransactionManager transactionManager(EntityManagerFactory entityManagerFactory) {
            return new JpaTransactionManager(entityManagerFactory);
        }

        @Bean
        EventCollector eventCollector() {
            return new EventCollector();
        }
    }

    private static ConfigurableApplicationContext startHandBuilt() {
        return new AnnotationConfigApplicationContext(HandBuiltApp.class);
    }

    private static IsolatedItem persist(ConfigurableApplicationContext context, String name) {
        EntityManager em = SharedEntityManagerCreator.createSharedEntityManager(
                context.getBean(EntityManagerFactory.class));
        IsolatedItem item = new IsolatedItem(name);
        new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                .executeWithoutResult(tx -> em.persist(item));
        return item;
    }

    private static void rename(ConfigurableApplicationContext context, Long id, String name) {
        EntityManager em = SharedEntityManagerCreator.createSharedEntityManager(
                context.getBean(EntityManagerFactory.class));
        new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                .executeWithoutResult(tx -> em.find(IsolatedItem.class, id).setName(name));
    }

    private static java.util.List<String> received(ConfigurableApplicationContext context) {
        return context.getBean(EventCollector.class).events.stream().map(EventMessage::eventType).toList();
    }

    private void eachEventReachesItsOwnContext(Supplier<ConfigurableApplicationContext> start) {
        try (ConfigurableApplicationContext first = start.get();
             ConfigurableApplicationContext second = start.get()) {
            IsolatedItem item = persist(first, "one");
            assertThat(received(first)).containsExactly("ISOLATED_CREATED");
            assertThat(received(second)).isEmpty();

            persist(second, "two");
            assertThat(received(second)).containsExactly("ISOLATED_CREATED");
            assertThat(received(first)).containsExactly("ISOLATED_CREATED");

            rename(first, item.getId(), "renamed");
            assertThat(first.getBean(EventCollector.class).events)
                    .filteredOn(event -> event.isType("ISOLATED_UPDATED")).singleElement()
                    .satisfies(event -> assertThat(event.changedProperties()).containsExactly("name"));
            assertThat(received(second)).containsExactly("ISOLATED_CREATED");

            second.close();
            persist(first, "after the second closed");
            assertThat(received(first)).containsExactly("ISOLATED_CREATED", "ISOLATED_UPDATED", "ISOLATED_CREATED");
        }
    }

    @Test
    @DisplayName("contexts whose JPA Spring Boot configures each receive their own entity events")
    void bootConfiguredContexts() {
        eachEventReachesItsOwnContext(EntityEventContextIsolationTest::startBoot);
    }

    @Test
    @DisplayName("contexts whose vendor adapter is not a bean each receive their own entity events")
    void handBuiltContexts() {
        try (ConfigurableApplicationContext context = startHandBuilt()) {
            // The premise: Hibernate creates the listener itself, without Spring's bean container
            assertThat(context.getBean(EntityManagerFactory.class).getProperties())
                    .doesNotContainKey("hibernate.resource.beans.container");
        }
        eachEventReachesItsOwnContext(EntityEventContextIsolationTest::startHandBuilt);
    }

    @Test
    @DisplayName("a context whose vendor adapter is not a bean publishes its entity events")
    void handBuiltContextPublishes() {
        try (ConfigurableApplicationContext context = startHandBuilt()) {
            IsolatedItem item = persist(context, "one");
            rename(context, item.getId(), "renamed");
            assertThat(received(context)).containsExactly("ISOLATED_CREATED", "ISOLATED_UPDATED");
        }
    }
}
