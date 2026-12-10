package dev.simplecore.simplix.stream.autoconfigure.wiring;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.simplecore.simplix.stream.core.broadcast.BroadcastService;
import dev.simplecore.simplix.stream.core.model.StreamMessage;
import dev.simplecore.simplix.stream.core.model.StreamSession;
import dev.simplecore.simplix.stream.core.model.SubscriptionKey;
import dev.simplecore.simplix.stream.core.session.SessionManager;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The first event of an SSE response, over real connections to an application that signs its
 * clients in and writes Spring Security's default response headers.
 * <p>
 * The thread that handles the request has to commit the response: when a writer thread did,
 * both ran the work a commit triggers at the same time. Per connect that showed as a security
 * header written twice, or as a response with some of them missing, or as an exception thrown
 * out of the filter chain, in several of every hundred connects; the three hundred connects of
 * the first two tests are far more than it takes to meet one.
 */
@DisplayName("First event of an SSE response (HTTP)")
class SseFirstEventTest {

    private static final String USER = "board";
    private static final String PASSWORD = "board-password";
    private static final String FAIL_FIRST_WRITE = "X-Test-Fail-First-Write";
    private static final List<String> SECURITY_HEADERS = List.of("x-content-type-options", "x-xss-protection",
            "cache-control", "pragma", "expires", "x-frame-options");
    private static final int CONNECTS = 150;

    /** The exceptions that left the filter chain, the security filters included. */
    private static final List<Throwable> THROWN = new CopyOnWriteArrayList<>();

    private static ConfigurableApplicationContext application;

    /** Outside every other filter: records what is thrown out of them, and refuses a response's writes on request. */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    static class OutermostFilter implements Filter {
        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            ServletResponse passed = response;
            if (((HttpServletRequest) request).getHeader(FAIL_FIRST_WRITE) != null) {
                passed = new RefusingResponse((HttpServletResponse) response);
            }
            try {
                chain.doFilter(request, passed);
            } catch (IOException | ServletException | RuntimeException e) {
                THROWN.add(e);
                throw e;
            }
        }
    }

    /** A response whose connection is gone: nothing can be written to it. */
    static class RefusingResponse extends HttpServletResponseWrapper {
        RefusingResponse(HttpServletResponse response) {
            super(response);
        }

        @Override
        public void flushBuffer() throws IOException {
            throw new IOException("the connection refuses the write");
        }

        @Override
        public ServletOutputStream getOutputStream() {
            return new ServletOutputStream() {
                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setWriteListener(WriteListener listener) {
                }

                @Override
                public void write(int b) throws IOException {
                    throw new IOException("the connection refuses the write");
                }

                @Override
                public void flush() throws IOException {
                    throw new IOException("the connection refuses the write");
                }
            };
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class App {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().registerModule(new JavaTimeModule());
        }

        @Bean
        OutermostFilter outermostFilter() {
            return new OutermostFilter();
        }
    }

    /** An application that answers every exception itself, as one with a global exception handler does. */
    @RestControllerAdvice
    static class AnswersEveryException {
        @ExceptionHandler(Exception.class)
        ResponseEntity<Map<String, String>> answer(Exception e) {
            return ResponseEntity.internalServerError().body(Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    private static ConfigurableApplicationContext start(Class<?>... sources) {
        return new SpringApplicationBuilder(sources).web(WebApplicationType.SERVLET).properties(
                "server.port=0",
                "spring.datasource.url=jdbc:h2:mem:first-event-" + System.nanoTime(),
                "spring.security.user.name=" + USER,
                "spring.security.user.password=" + PASSWORD,
                // Every client signs in as the same user. With a limit, ten connects at a time end
                // each other's sessions, also one whose transport is not registered yet
                "simplix.stream.session.max-per-user=0").run();
    }

    @BeforeAll
    static void startApplication() {
        application = start(App.class);
    }

    @AfterAll
    static void stopApplication() {
        if (application != null) {
            application.close();
        }
    }

    @BeforeEach
    void forget() {
        THROWN.clear();
    }

    /** What one connect was answered: the status line, the header names, and the names of the events read. */
    private record Answer(String status, List<String> headerNames, List<String> events, List<String> payloads,
                          String ending, String raw) {

        /** What is wrong with it, or null. */
        String defect() {
            if (!status.startsWith("HTTP/1.1 200")) {
                return "status [" + status + "] " + ending;
            }
            for (String name : SECURITY_HEADERS) {
                long count = headerNames.stream().filter(name::equals).count();
                if (count != 1) {
                    return name + " written " + count + " times: " + headerNames;
                }
            }
            if (events.isEmpty() || !events.get(0).equals("connected")) {
                return "first event " + events + " " + ending;
            }
            return null;
        }
    }

    /** One connect on a connection of its own, read until {@code events} events arrived; nothing retries. */
    private static Answer connect(ConfigurableApplicationContext context, int events, String... extraHeaders) {
        String port = context.getEnvironment().getProperty("local.server.port");
        String credentials = Base64.getEncoder().encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
        StringBuilder request = new StringBuilder("GET /api/stream/connect HTTP/1.1\r\nHost: localhost:" + port
                + "\r\nAccept: text/event-stream\r\nAuthorization: Basic " + credentials + "\r\n");
        for (String header : extraHeaders) {
            request.append(header).append("\r\n");
        }
        request.append("\r\n");
        StringBuilder received = new StringBuilder();
        String ending = "";
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", Integer.parseInt(port)), 2000);
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[4096];
            while (count(eventText(received.toString()), "\n\n") < events) {
                int n = in.read(buffer);
                if (n < 0) {
                    ending = "(the server ended the response)";
                    break;
                }
                received.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
            }
        } catch (SocketTimeoutException e) {
            ending = "(nothing more within 3 s)";
        } catch (IOException e) {
            ending = "(" + e + ")";
        }
        int headEnd = received.indexOf("\r\n\r\n");
        String head = headEnd < 0 ? received.toString() : received.substring(0, headEnd);
        String body = eventText(received.toString());
        // Only whole events count: the reading stops in the middle of what follows them
        body = body.substring(0, body.lastIndexOf("\n\n") + 1);
        String[] lines = head.split("\r\n");
        List<String> names = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                names.add(lines[i].substring(0, colon).toLowerCase());
            }
        }
        List<String> eventNames = new ArrayList<>();
        List<String> payloads = new ArrayList<>();
        for (String line : body.split("\n")) {
            if (line.startsWith("event:")) {
                eventNames.add(line.substring("event:".length()).trim());
            }
            int at = line.indexOf("\"payload\":\"flood-");
            if (line.startsWith("data:") && at >= 0) {
                int from = at + "\"payload\":\"flood-".length();
                payloads.add(line.substring(from, line.indexOf('"', from)));
            }
        }
        return new Answer(lines[0], names, eventNames, payloads, ending, body);
    }

    /** The body of a response without the framing of its chunks; the events are ASCII, so a byte is a character. */
    private static String eventText(String response) {
        int at = response.indexOf("\r\n\r\n");
        if (at < 0) {
            return "";
        }
        if (!response.substring(0, at).toLowerCase().contains("transfer-encoding: chunked")) {
            return response.substring(at + 4);
        }
        at += 4;
        StringBuilder text = new StringBuilder();
        while (true) {
            int lineEnd = response.indexOf("\r\n", at);
            if (lineEnd < 0) {
                return text.toString();
            }
            int size = Integer.parseInt(response.substring(at, lineEnd).trim(), 16);
            int from = lineEnd + 2;
            if (size == 0 || from + size > response.length()) {
                return text.append(response, from, Math.min(from + size, response.length())).toString();
            }
            text.append(response, from, from + size);
            at = from + size + 2;
            if (at > response.length()) {
                return text.toString();
            }
        }
    }

    private static int count(CharSequence text, String part) {
        int count = 0;
        for (int at = text.toString().indexOf(part); at >= 0; at = text.toString().indexOf(part, at + part.length())) {
            count++;
        }
        return count;
    }

    private static List<String> defects(List<Answer> answers) {
        return answers.stream().map(Answer::defect).filter(defect -> defect != null).toList();
    }

    private static List<Answer> connectMany(int connects, int threads, int events) throws Exception {
        ExecutorService clients = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Answer>> futures = new ArrayList<>();
            for (int i = 0; i < connects; i++) {
                futures.add(clients.submit(() -> connect(application, events)));
            }
            List<Answer> answers = new ArrayList<>();
            for (Future<Answer> future : futures) {
                answers.add(future.get(30, TimeUnit.SECONDS));
            }
            return answers;
        } finally {
            clients.shutdownNow();
        }
    }

    private static Set<String> sessionIds(ConfigurableApplicationContext context) {
        return context.getBean(SessionManager.class).getAllSessions().stream()
                .map(StreamSession::getId).collect(Collectors.toSet());
    }

    @Test
    @DisplayName("every connect, one after another, is answered each security header once and `connected` first")
    void sequentialConnects() throws Exception {
        List<Answer> answers = connectMany(CONNECTS, 1, 1);

        assertThat(defects(answers)).as("defective answers of %d connects", CONNECTS).isEmpty();
        assertThat(THROWN).as("exceptions that left the filter chain").isEmpty();
    }

    @Test
    @DisplayName("every connect, ten at a time, is answered each security header once and `connected` first")
    void parallelConnects() throws Exception {
        List<Answer> answers = connectMany(CONNECTS, 10, 1);

        assertThat(defects(answers)).as("defective answers of %d connects", CONNECTS).isEmpty();
        assertThat(THROWN).as("exceptions that left the filter chain").isEmpty();
    }

    @Test
    @DisplayName("messages flooding a session while it connects arrive after `connected`, in the order they were sent")
    void floodDuringConnect() throws Exception {
        SessionManager sessions = application.getBean(SessionManager.class);
        BroadcastService broadcaster = application.getBean(BroadcastService.class);
        SubscriptionKey key = SubscriptionKey.of("flood", Map.of());
        Map<String, Integer> sent = new ConcurrentHashMap<>();
        AtomicBoolean flooding = new AtomicBoolean(true);
        Thread flood = new Thread(() -> {
            while (flooding.get()) {
                for (StreamSession session : List.copyOf(sessions.getAllSessions())) {
                    int next = sent.getOrDefault(session.getId(), 0);
                    if (next < 20 && broadcaster.sendToSession(session.getId(),
                            StreamMessage.data(key, "flood-" + next))) {
                        sent.put(session.getId(), next + 1);
                    }
                }
            }
        }, "test-flood");
        flood.setDaemon(true);
        flood.start();
        try {
            List<Answer> answers = connectMany(100, 10, 6);

            assertThat(defects(answers)).as("defective answers").isEmpty();
            for (Answer answer : answers) {
                assertThat(answer.events()).as(answer.ending() + " " + answer.raw()).hasSizeGreaterThanOrEqualTo(6);
                assertThat(answer.events().subList(1, 6)).containsOnly("data");
                assertThat(answer.payloads().subList(0, 5)).containsExactly("0", "1", "2", "3", "4");
            }
            assertThat(THROWN).as("exceptions that left the filter chain").isEmpty();
        } finally {
            flooding.set(false);
            flood.join(5000);
        }
    }

    @Test
    @DisplayName("a connect whose first event cannot be written leaves no session behind")
    void failedFirstEventLeavesNoSession() {
        Set<String> before = sessionIds(application);

        Answer answer = connect(application, 1, FAIL_FIRST_WRITE + ": 1");

        assertThat(answer.events()).isEmpty();
        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(sessionIds(application)).isSubsetOf(before));
    }

    @Test
    @DisplayName("nor does it where the application answers the exception itself")
    void failedFirstEventLeavesNoSessionWhereExceptionsAreAnswered() {
        try (ConfigurableApplicationContext answering = start(App.class, AnswersEveryException.class)) {
            Answer answer = connect(answering, 1, FAIL_FIRST_WRITE + ": 1");

            assertThat(answer.events()).isEmpty();
            await().atMost(3, TimeUnit.SECONDS).untilAsserted(() ->
                    assertThat(sessionIds(answering)).isEmpty());
        }
    }
}
