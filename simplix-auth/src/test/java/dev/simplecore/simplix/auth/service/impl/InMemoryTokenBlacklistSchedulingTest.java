package dev.simplecore.simplix.auth.service.impl;

import dev.simplecore.simplix.auth.properties.SimpliXAuthProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The in-memory blacklist purges its expired entries in an application that does not enable
 * scheduling, so an entry that is never looked up again does not stay for good.
 */
@DisplayName("In-memory token blacklist purge without the application's scheduling")
class InMemoryTokenBlacklistSchedulingTest {

    /** Revokes a token whose lifetime is over before the context starts. */
    @Configuration
    static class ExpiredEntry {
        @Bean
        InMemoryTokenBlacklistService inMemoryTokenBlacklistService() {
            return new InMemoryTokenBlacklistService(new SimpliXAuthProperties());
        }

        @Bean
        Object expiredEntry(InMemoryTokenBlacklistService blacklist) {
            blacklist.blacklist("expired-jti", Duration.ofMillis(-1));
            return new Object();
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ExpiredEntry.class);

    @Test
    @DisplayName("expired entries are purged while @Scheduled processing stays off")
    void expiredEntriesArePurged() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeansOfType(ScheduledAnnotationBeanPostProcessor.class)).isEmpty();
            @SuppressWarnings("unchecked")
            Map<String, Instant> entries = (Map<String, Instant>) ReflectionTestUtils.getField(
                    context.getBean(InMemoryTokenBlacklistService.class), "blacklist");
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (!entries.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(entries).isEmpty();
        });
    }
}
