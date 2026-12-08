package dev.simplecore.simplix.cache.config;

import dev.simplecore.simplix.cache.strategy.CacheStrategy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * The cache metrics are collected without switching on {@code @Scheduled} processing for the
 * application: an application that does not enable scheduling keeps its own jobs off.
 */
@DisplayName("Cache metrics collection and the application's scheduling")
class CacheMetricsSchedulingTest {

    /** An application job; the application does not enable scheduling. */
    static class ApplicationJob {
        final AtomicInteger runs = new AtomicInteger();

        @Scheduled(fixedRate = 20)
        void run() {
            runs.incrementAndGet();
        }
    }

    private final CacheStrategy strategy = mock(CacheStrategy.class);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SimpliXCacheAutoConfiguration.class))
            .withBean(CacheStrategy.class, () -> strategy)
            .withBean(ApplicationJob.class, ApplicationJob::new);

    @Test
    @DisplayName("metrics are collected while @Scheduled processing stays off")
    void metricsAreCollectedWithoutTheApplicationsScheduling() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeansOfType(ScheduledAnnotationBeanPostProcessor.class)).isEmpty();
            verify(strategy, timeout(5000).atLeastOnce()).getStatistics("default");
            Thread.sleep(200);
            assertThat(context.getBean(ApplicationJob.class).runs.get()).isZero();
        });
    }

    @Test
    @DisplayName("metrics switched off schedule nothing")
    void metricsSwitchedOffScheduleNothing() {
        runner.withPropertyValues("simplix.cache.metrics.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(CacheMetricsCollector.class);
            assertThat(context.getBeansOfType(ScheduledAnnotationBeanPostProcessor.class)).isEmpty();
        });
    }
}
