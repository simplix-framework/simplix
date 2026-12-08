package dev.simplecore.simplix.core.scheduling;

import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

import java.util.Set;
import java.util.function.Consumer;

/**
 * Runs the periodic housekeeping of a SimpliX module on a scheduler of the module's own.
 * <p>
 * A module that marks its jobs {@code @Scheduled} needs {@code @EnableScheduling}, and that switch
 * turns on {@code @Scheduled} processing for every bean of the application, the application's own
 * jobs included. A module registers its jobs here instead, so the application decides alone whether
 * its {@code @Scheduled} methods run.
 * <p>
 * The tasks are scheduled when the application context starts, after every singleton exists, and
 * cancelled when it stops; the scheduler's thread ends with them. A task that throws is logged and
 * runs again at its next time, as a {@code @Scheduled} method does. Register an instance as a bean:
 * <pre>{@code
 * @Bean
 * ModuleTaskScheduler sessionHousekeeping(SessionManager sessions, StreamProperties properties) {
 *     return new ModuleTaskScheduler("simplix-stream-session-", tasks -> tasks.addFixedRateTask(
 *             sessions::cleanupInactiveSessions, properties.getSession().getCleanupInterval()));
 * }
 * }</pre>
 */
public class ModuleTaskScheduler implements SmartLifecycle {

    private final String threadNamePrefix;
    private final Consumer<ScheduledTaskRegistrar> tasks;

    private ThreadPoolTaskScheduler scheduler;
    private ScheduledTaskRegistrar registrar;

    /**
     * @param threadNamePrefix the prefix of the name of the scheduler's thread
     * @param tasks            adds the module's tasks to the registrar, with the intervals and cron
     *                         expressions read from the module's properties
     */
    public ModuleTaskScheduler(String threadNamePrefix, Consumer<ScheduledTaskRegistrar> tasks) {
        this.threadNamePrefix = threadNamePrefix;
        this.tasks = tasks;
    }

    @Override
    public synchronized void start() {
        if (registrar != null) {
            return;
        }
        ThreadPoolTaskScheduler taskScheduler = new ThreadPoolTaskScheduler();
        taskScheduler.setThreadNamePrefix(threadNamePrefix);
        taskScheduler.setDaemon(true);
        taskScheduler.initialize();
        ScheduledTaskRegistrar taskRegistrar = new ScheduledTaskRegistrar();
        taskRegistrar.setTaskScheduler(taskScheduler);
        tasks.accept(taskRegistrar);
        taskRegistrar.afterPropertiesSet();
        scheduler = taskScheduler;
        registrar = taskRegistrar;
    }

    @Override
    public synchronized void stop() {
        if (registrar == null) {
            return;
        }
        registrar.destroy();
        scheduler.shutdown();
        registrar = null;
        scheduler = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return registrar != null;
    }

    /**
     * @return the tasks scheduled while running; empty when stopped
     */
    public synchronized Set<ScheduledTask> getScheduledTasks() {
        return registrar == null ? Set.of() : registrar.getScheduledTasks();
    }
}
