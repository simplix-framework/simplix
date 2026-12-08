package dev.simplecore.simplix.core.scheduling;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ModuleTaskScheduler")
class ModuleTaskSchedulerTest {

    @Test
    @DisplayName("runs its tasks between start and stop, on a thread of its own")
    void runsBetweenStartAndStop() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch twice = new CountDownLatch(2);
        StringBuilder thread = new StringBuilder();
        ModuleTaskScheduler scheduler = new ModuleTaskScheduler("module-test-", tasks -> tasks.addFixedRateTask(() -> {
            if (thread.isEmpty()) thread.append(Thread.currentThread().getName());
            runs.incrementAndGet();
            twice.countDown();
        }, Duration.ofMillis(20)));

        assertThat(scheduler.isRunning()).isFalse();
        scheduler.start();
        assertThat(scheduler.isRunning()).isTrue();
        assertThat(scheduler.getScheduledTasks()).hasSize(1);
        assertThat(twice.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(thread.toString()).startsWith("module-test-");

        scheduler.stop();
        assertThat(scheduler.isRunning()).isFalse();
        assertThat(scheduler.getScheduledTasks()).isEmpty();
        int afterStop = runs.get();
        Thread.sleep(100);
        assertThat(runs.get()).isEqualTo(afterStop);
    }

    @Test
    @DisplayName("keeps running a task that throws, as a @Scheduled method does")
    void keepsRunningATaskThatThrows() throws Exception {
        CountDownLatch thrice = new CountDownLatch(3);
        ModuleTaskScheduler scheduler = new ModuleTaskScheduler("module-test-", tasks -> tasks.addFixedDelayTask(() -> {
            thrice.countDown();
            throw new IllegalStateException("housekeeping failed");
        }, Duration.ofMillis(20)));

        scheduler.start();
        try {
            assertThat(thrice.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            scheduler.stop();
        }
    }
}
