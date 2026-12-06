package dev.simplecore.simplix.stream.infrastructure.distributed;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Starts the subscription to the channels of the other instances without holding the
 * application's start on Redis.
 * <p>
 * Redis is another server: it can be down when an instance starts, and an instance that
 * serves its own sessions without it must still start. The listener container therefore does
 * not start with the context. This lifecycle starts it on the stream scheduler and, when Redis
 * cannot be reached, starts it again after {@link #RETRY_INTERVAL} until it stands. A
 * subscription lost later is recovered by the container itself.
 */
@Slf4j
public class RedisSubscription implements SmartLifecycle {

    /** The pause between two attempts to subscribe while Redis cannot be reached. */
    static final Duration RETRY_INTERVAL = Duration.ofSeconds(5);

    private final RedisMessageListenerContainer container;
    private final ScheduledExecutorService scheduler;
    private final Duration retryInterval;

    private volatile boolean running;
    private volatile ScheduledFuture<?> attempt;

    public RedisSubscription(RedisMessageListenerContainer container, ScheduledExecutorService scheduler) {
        this(container, scheduler, RETRY_INTERVAL);
    }

    RedisSubscription(RedisMessageListenerContainer container, ScheduledExecutorService scheduler,
                      Duration retryInterval) {
        this.container = container;
        this.scheduler = scheduler;
        this.retryInterval = retryInterval;
    }

    @Override
    public void start() {
        running = true;
        attempt = scheduler.schedule(this::subscribe, 0, TimeUnit.MILLISECONDS);
    }

    private void subscribe() {
        if (!running) {
            return;
        }
        try {
            container.start();
            log.info("Subscribed to the Redis channels of the other instances");
        } catch (RuntimeException e) {
            // A failed start leaves the container marked as started: stop it so the next attempt starts it again
            container.stop();
            log.warn("Redis cannot be reached, stream data of the other instances is not received; "
                    + "next attempt in {} s: {}", retryInterval.toSeconds(), e.toString());
            if (running) {
                attempt = scheduler.schedule(this::subscribe, retryInterval.toMillis(), TimeUnit.MILLISECONDS);
            }
        }
    }

    @Override
    public void stop() {
        running = false;
        ScheduledFuture<?> pending = attempt;
        if (pending != null) {
            pending.cancel(false);
        }
        container.stop();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /**
     * @return true while this instance is subscribed to the channels of the other instances
     */
    public boolean isSubscribed() {
        return container.isListening();
    }
}
