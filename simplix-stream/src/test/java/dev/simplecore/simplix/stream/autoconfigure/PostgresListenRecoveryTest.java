package dev.simplecore.simplix.stream.autoconfigure;

import dev.simplecore.simplix.stream.autoconfigure.SimpliXStreamDistributedConfiguration.PostgresEnabledConfiguration;
import dev.simplecore.simplix.stream.config.StreamProperties;
import dev.simplecore.simplix.stream.core.enums.TransportType;
import dev.simplecore.simplix.stream.core.model.StreamSession;
import dev.simplecore.simplix.stream.core.session.SessionManager;
import dev.simplecore.simplix.stream.infrastructure.local.LocalSessionRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the PostgreSQL broker does with the sessions of its instance once it listens again.
 */
@DisplayName("Sessions closed when the PostgreSQL broker listens again")
class PostgresListenRecoveryTest {

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    /** The session whose removal fails, as a registry backed by the database fails while it is away. */
    private final AtomicReference<String> failing = new AtomicReference<>();
    private final SessionManager sessionManager = new SessionManager(new LocalSessionRegistry() {
        @Override
        public void unregister(String sessionId) {
            if (sessionId.equals(failing.get())) {
                throw new IllegalStateException("the session cannot be removed");
            }
            super.unregister(sessionId);
        }
    }, new StreamProperties(), scheduler);

    @AfterEach
    void stop() {
        scheduler.shutdownNow();
    }

    @Test
    @DisplayName("every SSE session is terminated, also after one of them failed to terminate")
    void oneFailureDoesNotStopTheRest() {
        sessionManager.createSession("user-1", TransportType.SSE);
        sessionManager.createSession("user-2", TransportType.SSE);
        sessionManager.createSession("user-3", TransportType.SSE);
        // The one the sweep reaches first, whatever order the registry returns them in
        StreamSession reachedFirst = sessionManager.getAllSessions().iterator().next();
        failing.set(reachedFirst.getId());

        PostgresEnabledConfiguration.closeSseSessions(sessionManager);

        assertThat(sessionManager.getAllSessions()).containsExactly(reachedFirst);
    }

    @Test
    @DisplayName("a WebSocket session is kept: terminating it would not close its socket")
    void webSocketSessionIsKept() {
        StreamSession sse = sessionManager.createSession("user-1", TransportType.SSE);
        StreamSession webSocket = sessionManager.createSession("user-2", TransportType.WEBSOCKET);

        PostgresEnabledConfiguration.closeSseSessions(sessionManager);

        assertThat(sessionManager.findSession(sse.getId())).isEmpty();
        assertThat(sessionManager.findSession(webSocket.getId())).contains(webSocket);
    }
}
