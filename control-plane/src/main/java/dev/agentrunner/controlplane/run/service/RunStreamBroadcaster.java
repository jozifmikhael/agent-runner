package dev.agentrunner.controlplane.run.service;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
 * them. A notification carries only an id, so the row is read once here and sent to every client.
 *
 * <p>Reads and sends run on one dispatcher thread, not the caller's: the caller is the
 * notification listener, which must keep polling, and a send can block on a slow client. A
 * failed send drops that emitter only. Nothing is replayed: a client that was disconnected, or
 * connected before a listener reconnect, misses what happened meanwhile and must re-fetch the
 * list.
 */
@Component
public class RunStreamBroadcaster {

    private static final String RUN_EVENT_NAME = "run";
    private static final String RUN_EVENT_APPENDED_EVENT_NAME = "run-event";

    private static final Logger log = LoggerFactory.getLogger(RunStreamBroadcaster.class);

    private final RunRepository runRepository;
    private final RunEventRepository runEventRepository;
    private final StreamProperties streamProperties;
    private final Set<SseEmitter> emitters = ConcurrentHashMap.newKeySet();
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
        var emitter = new SseEmitter(streamProperties.timeout().toMillis());
        emitters.add(emitter);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> emitters.remove(emitter));
        emitter.onError((error) -> emitters.remove(emitter));
        // Commits the response headers now: without a first write, a client would wait for the
        // first change or keep-alive before its connection counts as open.
        send(emitter, SseEmitter.event().comment("connected"));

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
        emitters.forEach((emitter) -> send(emitter, SseEmitter.event().comment("keep-alive")));
    }

    // Lets tests wait until a client is registered instead of sleeping and hoping.
    public int emitterCount() {
        return emitters.size();
    }

    // Spring's graceful shutdown waits for in-flight requests, and an open stream never ends on
    // its own, so the streams are ended when the context starts closing, before that wait.
    @EventListener(ContextClosedEvent.class)
    void completeStreams() {
        emitters.forEach(SseEmitter::complete);
    }

    @PreDestroy
    void stopDispatching() {
        dispatcher.shutdownNow();
    }

    // With nobody connected the row read would be wasted, so skip it entirely.
    private void dispatch(final Runnable task) {
        if (emitters.isEmpty()) {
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
        emitters.forEach((emitter) -> send(emitter,
                SseEmitter.event().name(eventName).data(payload, MediaType.APPLICATION_JSON)));
    }

    // The container reports a dead client as an IOException, and an emitter that already ended
    // as an IllegalStateException; either way only this emitter is dropped.
    private void send(final SseEmitter emitter, final SseEventBuilder event) {
        try {
            emitter.send(event);
        } catch (IOException | IllegalStateException e) {
            emitters.remove(emitter);
            log.debug("Dropped a run stream client: {}", e.getMessage());
        }
    }
}
