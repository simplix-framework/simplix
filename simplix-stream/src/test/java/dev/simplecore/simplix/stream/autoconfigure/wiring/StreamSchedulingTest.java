package dev.simplecore.simplix.stream.autoconfigure.wiring;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.simplecore.simplix.stream.admin.command.AdminCommandProcessor;
import dev.simplecore.simplix.stream.admin.command.AdminCommandRepository;
import dev.simplecore.simplix.stream.config.StreamProperties;
import dev.simplecore.simplix.stream.core.scheduler.SchedulerManager;
import dev.simplecore.simplix.stream.core.session.SessionManager;
import dev.simplecore.simplix.stream.core.session.SessionRegistry;
import dev.simplecore.simplix.stream.persistence.repository.StreamServerInstanceRepository;
import dev.simplecore.simplix.stream.persistence.repository.StreamSessionRepository;
import dev.simplecore.simplix.stream.persistence.service.StreamServerManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The stream module runs its housekeeping without switching on {@code @Scheduled} processing for
 * the application: an application that does not enable scheduling keeps its own jobs off.
 */
@DisplayName("Stream housekeeping and the application's scheduling")
class StreamSchedulingTest {

    @Configuration
    @EnableAutoConfiguration
    @EntityScan(basePackages = {
            "dev.simplecore.simplix.stream.persistence.entity",
            "dev.simplecore.simplix.stream.admin.command"})
    @EnableJpaRepositories(basePackageClasses = AdminCommandRepository.class)
    static class App {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().registerModule(new JavaTimeModule());
        }
    }

    /** An application job; the application does not enable scheduling. */
    static class ApplicationJob {
        final AtomicInteger runs = new AtomicInteger();

        @Scheduled(fixedRate = 20)
        void run() {
            runs.incrementAndGet();
        }
    }

    /** The module's housekeeping, counted where it is called. */
    @Configuration
    static class CountedHousekeeping {
        final CountDownLatch sessionCleanup = new CountDownLatch(2);
        final CountDownLatch serverHeartbeat = new CountDownLatch(2);
        final CountDownLatch commandPolling = new CountDownLatch(2);

        @Bean
        ApplicationJob applicationJob() {
            return new ApplicationJob();
        }

        @Bean
        SessionManager sessionManager(SessionRegistry registry, StreamProperties properties,
                                      ScheduledExecutorService streamScheduledExecutor) {
            return new SessionManager(registry, properties, streamScheduledExecutor) {
                @Override
                public void cleanupInactiveSessions() {
                    super.cleanupInactiveSessions();
                    sessionCleanup.countDown();
                }
            };
        }

        @Bean
        StreamServerManager streamServerManager(StreamServerInstanceRepository servers,
                                                StreamSessionRepository sessions, StreamProperties properties) {
            return new StreamServerManager(servers, sessions, properties) {
                @Override
                public void heartbeat() {
                    super.heartbeat();
                    serverHeartbeat.countDown();
                }
            };
        }

        @Bean
        AdminCommandProcessor adminCommandProcessor(AdminCommandRepository commands, SessionManager sessionManager,
                                                    SessionRegistry registry, SchedulerManager schedulerManager,
                                                    StreamProperties properties) {
            return new AdminCommandProcessor(commands, sessionManager, registry, schedulerManager, properties, "test") {
                @Override
                public void processCommands() {
                    super.processCommands();
                    commandPolling.countDown();
                }
            };
        }
    }

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withUserConfiguration(App.class, CountedHousekeeping.class)
            .withPropertyValues(
                    "spring.jpa.hibernate.ddl-auto=create-drop",
                    "spring.datasource.url=jdbc:h2:mem:scheduling-" + System.nanoTime(),
                    "simplix.stream.persistence.enabled=true",
                    "simplix.stream.admin.enabled=true",
                    "simplix.stream.session.cleanup-interval=50ms",
                    "simplix.stream.server.heartbeat-interval=50ms",
                    "simplix.stream.admin.polling-interval=50ms");

    @Test
    @DisplayName("the module leaves @Scheduled processing off and still runs its own housekeeping")
    void housekeepingRunsWithoutTheApplicationsScheduling() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeansOfType(ScheduledAnnotationBeanPostProcessor.class)).isEmpty();

            CountedHousekeeping counted = context.getBean(CountedHousekeeping.class);
            assertThat(counted.sessionCleanup.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(counted.serverHeartbeat.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(counted.commandPolling.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(context.getBean(ApplicationJob.class).runs.get()).isZero();
        });
    }
}
