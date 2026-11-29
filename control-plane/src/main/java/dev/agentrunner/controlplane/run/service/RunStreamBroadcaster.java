package dev.agentrunner.controlplane.run.service;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter.SseEventBuilder;

import dev.agentrunner.controlplane.run.config.StreamProperties;
import dev.agentrunner.controlplane.run.dto.RunEventResponse;
import dev.agentrunner.controlplane.run.dto.RunResponse;
import dev.agentrunner.controlplane.run.repository.RunEventRepository;
import dev.agentrunner.controlplane.run.repository.RunRepository;
import jakarta.annotation.PreDestroy;

/**
 * Owns the open {@code /runs/stream} connections and fans database change notifications out to
 * them. A notification carries only an id, so the row is read once here and offered to every
 * client.
 *
 * <p>Reads run on one dispatcher thread, not the caller's: the caller is the notification
 * listener, which must keep polling. Writing to a client socket blocks for as long as the client
 * does not read, so no shared thread (listener, dispatcher, the {@code @Scheduled} thread that
 * also runs the lease sweep) ever does it. Each client has its own bounded outbox, drained by its
 * own virtual thread; shared threads only {@code offer}, which never blocks. A client whose outbox
 * is full is dropped and completed: {@code EventSource} reconnects. Nothing is replayed, so a
 * client that was disconnected, or connected before a listener reconnect, misses what happened
 * meanwhile and must re-fetch the list.
 */
@Component
public class RunStreamBroadcaster {

    static final int CLIENT_BUFFER_EVENTS = 64;

    private static final String RUN_EVENT_NAME = "run";
    private static final String RUN_EVENT_APPENDED_EVENT_NAME = "run-event";
    private static final String CONNECTED_COMMENT = "connected";
    private static final String KEEP_ALIVE_COMMENT = "keep-alive";

    private static final Logger log = LoggerFactory.getLogger(RunStreamBroadcaster.class);

    private final RunRepository runRepository;
    private final RunEventRepository runEventRepository;
    private final StreamProperties streamProperties;
    private final Set<Client> clients = ConcurrentHashMap.newKeySet();
    private volatile boolean closing;
    private final AtomicLong clientIds = new AtomicLong();
    private final ExecutorService dispatcher = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("run-stream-dispatcher").daemon().factory());

    public RunStreamBroadcaster(final RunRepository runRepository,
            final RunEventRepository runEventRepository,
            final StreamProperties streamProperties) {
        this.runRepository = runRepository;
        this.runEventRepository = runEventRepository;
        this.streamProperties = streamProperties;
    }

    public SseEmitter register() {
        return register(new SseEmitter(streamProperties.timeout().toMillis()));
    }

    // Takes the emitter so tests can register one whose send blocks.
    SseEmitter register(final SseEmitter emitter) {
        var client = new Client(clientIds.incrementAndGet(), emitter);
        clients.add(client);
        emitter.onCompletion(() -> forget(client));
        emitter.onTimeout(() -> forget(client));
        emitter.onError((error) -> forget(client));
        client.start();
        // Commits the response headers now: without a first write, a client would wait for the
        // first change or keep-alive before its connection counts as open.
        offer(client, comment(CONNECTED_COMMENT));
        // A stream registered after the context began closing missed completeStreams, and the web
        // server would wait on it.
        if (closing) {
            dropAndComplete(client);
        }

        return emitter;
    }

    public void runChanged(final UUID runId) {
        dispatch(() -> runRepository.findById(runId)
                .ifPresent((run) -> broadcast(RUN_EVENT_NAME, RunResponse.from(run))));
    }

    public void runEventAppended(final long eventId) {
        dispatch(() -> runEventRepository.findById(eventId)
                .ifPresent((event) -> broadcast(RUN_EVENT_APPENDED_EVENT_NAME,
                        RunEventResponse.from(event))));
    }

    // initialDelay matches the interval, like the lease sweep, so it never fires before startup
    // has finished.
    @Scheduled(fixedDelayString = "${agent-runner.stream.keep-alive-interval}",
            initialDelayString = "${agent-runner.stream.keep-alive-interval}")
    public void sendKeepAlive() {
        offerToAll(comment(KEEP_ALIVE_COMMENT));
    }

    // Lets tests wait until a client is registered instead of sleeping and hoping.
    public int emitterCount() {
        return clients.size();
    }

    // Spring's graceful shutdown waits for in-flight requests, and an open stream never ends on
    // its own, so the streams are ended when the context starts closing, before that wait.
    @EventListener(ContextClosedEvent.class)
    void completeStreams() {
        closing = true;
        clients.forEach(this::dropAndComplete);
    }

    @PreDestroy
    void stopDispatching() {
        dispatcher.shutdownNow();
        clients.forEach(Client::stop);
    }

    // With nobody connected the row read would be wasted, so skip it entirely.
    private void dispatch(final Runnable task) {
        if (clients.isEmpty()) {
            return;
        }

        dispatcher.execute(() -> {
            try {
                task.run();
            } catch (DataAccessException e) {
                log.warn("Run stream could not read a changed row, skipping it: {}",
                        e.getMessage());
            }
        });
    }

    private void broadcast(final String eventName, final Object payload) {
        offerToAll(() -> SseEmitter.event()
                .name(eventName)
                .data(payload, MediaType.APPLICATION_JSON));
    }

    // A builder is single-use, so the outbox holds a supplier and each client's thread builds its
    // own event.
    private static Supplier<SseEventBuilder> comment(final String text) {
        return () -> SseEmitter.event().comment(text);
    }

    private void offerToAll(final Supplier<SseEventBuilder> event) {
        clients.forEach((client) -> offer(client, event));
    }

    private void offer(final Client client, final Supplier<SseEventBuilder> event) {
        if (!client.outbox.offer(event)) {
            log.warn("Run stream client {} fell {} events behind, dropping it", client.id,
                    CLIENT_BUFFER_EVENTS);
            dropAndComplete(client);
        }
    }

    private boolean forget(final Client client) {
        var wasRegistered = clients.remove(client);
        client.stop();

        return wasRegistered;
    }

    // Completing takes the emitter's write lock, which a sender stuck on a socket holds, so it is
    // done off the calling thread. The emitter may already have ended, which the container reports
    // as an IllegalStateException on this bare thread, so it is caught by name.
    private void dropAndComplete(final Client client) {
        if (forget(client)) {
            Thread.startVirtualThread(() -> {
                try {
                    client.emitter.complete();
                } catch (IllegalStateException e) {
                    log.debug("Run stream client {} had already ended: {}", client.id,
                            e.getMessage());
                }
            });
        }
    }

    private final class Client {

        private final long id;
        private final SseEmitter emitter;
        private final BlockingQueue<Supplier<SseEventBuilder>> outbox = new ArrayBlockingQueue<>(
                CLIENT_BUFFER_EVENTS);
        private final Thread sender;

        Client(final long id, final SseEmitter emitter) {
            this.id = id;
            this.emitter = emitter;
            this.sender = Thread.ofVirtual()
                    .name("run-stream-client-" + id)
                    .unstarted(this::drain);
        }

        void start() {
            sender.start();
        }

        void stop() {
            sender.interrupt();
        }

        // The container reports a dead client as an IOException and has then already started
        // ending the stream itself; completing it as well races that and Tomcat throws, so on an
        // IOException the client is only forgotten. Any other exit is unknown to the container, so
        // the stream is completed here, and only this client is dropped, so it is never left
        // registered with nobody draining its outbox. The sender holds no emitter lock here.
        private void drain() {
            var containerSawFailure = false;
            try {
                while (true) {
                    emitter.send(outbox.take().get());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                containerSawFailure = true;
                log.debug("Dropped run stream client {}: {}", id, e.getMessage());
            } catch (IllegalStateException e) {
                log.debug("Dropped run stream client {}: {}", id, e.getMessage());
            } finally {
                if (forget(this) && !containerSawFailure) {
                    emitter.complete();
                }
            }
        }
    }
}
