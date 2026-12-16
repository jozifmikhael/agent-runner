package dev.agentrunner.controlplane.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Stream;

import tools.jackson.databind.json.JsonMapper;

/**
 * A minimal Server-Sent Events reader for tests. A background thread parses the stream into a
 * queue, so a test waits on a message with a timeout instead of sleeping.
 */
public final class SseTestClient implements AutoCloseable {

    public static final String COMMENT = "comment";

    // Bounds the wait for response headers, so a server that never starts the stream fails a test
    // instead of hanging it.
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final BlockingQueue<Message> messages = new LinkedBlockingQueue<>();
    private final Stream<String> lines;

    private SseTestClient(final Stream<String> lines) {
        this.lines = lines;
        Thread.ofVirtual().name("sse-test-client").start(this::readUntilClosed);
    }

    // Returns once the response headers have arrived, so the server has registered the client.
    public static SseTestClient connect(final URI uri, final String authorization)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(uri)
                .timeout(CONNECT_TIMEOUT)
                .header("Accept", "text/event-stream")
                .header("Authorization", authorization)
                .GET()
                .build();
        var response = HttpClient.newHttpClient()
                .send(request, HttpResponse.BodyHandlers.ofLines());
        if (response.statusCode() != 200) {
            throw new IOException("Unexpected status " + response.statusCode());
        }

        return new SseTestClient(response.body());
    }

    /** Consumes messages until one matches; earlier, non-matching ones are discarded. */
    public Message await(final Predicate<Message> matches, final Duration timeout)
            throws InterruptedException {
        var deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            var remaining = deadline - System.nanoTime();
            var message = remaining <= 0 ? null
                    : messages.poll(remaining, TimeUnit.NANOSECONDS);
            if (message == null) {
                throw new AssertionError("No matching SSE message within " + timeout);
            }
            if (matches.test(message)) {
                return message;
            }
        }
    }

    /** Everything received so far, without waiting. */
    public List<Message> drain() {
        var drained = new ArrayList<Message>();
        messages.drainTo(drained);

        return drained;
    }

    @Override
    public void close() {
        lines.close();
    }

    private void readUntilClosed() {
        var event = new StringBuilder();
        var data = new StringBuilder();
        try {
            lines.forEach((line) -> {
                if (line.startsWith(":")) {
                    messages.add(new Message(COMMENT, line.substring(1).strip()));
                } else if (line.startsWith("event:")) {
                    event.append(line.substring("event:".length()).strip());
                } else if (line.startsWith("data:")) {
                    data.append(line.substring("data:".length()).strip());
                } else if (line.isEmpty() && !event.isEmpty()) {
                    messages.add(new Message(event.toString(), data.toString()));
                    event.setLength(0);
                    data.setLength(0);
                }
            });
        } catch (UncheckedIOException e) {
            // The test closed the connection; nothing more will arrive.
        }
    }

    public record Message(String event, String data) {

        public <T> T dataAs(final Class<T> type) {
            return JSON.readValue(data, type);
        }
    }
}
