package dev.agentrunner.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

import io.micrometer.tracing.Tracer;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import dev.agentrunner.controlplane.run.dto.RunRequest;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;
import dev.agentrunner.controlplane.support.TestApiKeys;

@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import({PostgresContainerConfig.class, TracingIT.SpanExporterConfig.class})
class TracingIT {

    private static final String RUNS_PATH = "/api/v1/runs";
    private static final String TRACEPARENT = "traceparent";
    private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    private static final String PARENT_SPAN_ID = "b7ad6b7169203331";
    private static final String SAMPLED_TRACEPARENT = "00-" + TRACE_ID + "-" + PARENT_SPAN_ID + "-01";
    private static final String SECRET_TASK = "secret-task-text-for-tracing";
    private static final String OTLP_SPAN_EXPORTER =
            "io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter";
    private static final String OTLP_METER_REGISTRY = "io.micrometer.registry.otlp.OtlpMeterRegistry";
    private static final String LOGGED_MESSAGE = "inside a span";
    private static final Duration EXPORT_WAIT = Duration.ofSeconds(10);
    private static final Duration FLUSH_INTERVAL = Duration.ofMillis(50);

    private static final Logger LOG = LoggerFactory.getLogger(TracingIT.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TestConfiguration(proxyBeanMethods = false)
    static class SpanExporterConfig {

        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private InMemorySpanExporter exporter;

    @Autowired
    private ApplicationContext context;

    @BeforeEach
    void resetExporter() {
        exporter.reset();
    }

    @Test
    void incomingTraceparentBecomesTheParentOfTheServerSpan() {
        var runPath = RUNS_PATH + "/" + UUID.randomUUID();

        get(runPath, SAMPLED_TRACEPARENT).expectStatus().isNotFound();

        var span = awaitServerSpan();
        assertThat(span.getTraceId()).isEqualTo(TRACE_ID);
        assertThat(span.getParentSpanId()).isEqualTo(PARENT_SPAN_ID);
        assertThat(span.getName()).isEqualTo("http get /api/v1/runs/{runId}");
    }

    @Test
    void withoutTraceparentANewTraceStarts() {
        get(RUNS_PATH + "/" + UUID.randomUUID(), null).expectStatus().isNotFound();

        var span = awaitServerSpan();
        assertThat(span.getTraceId()).matches("[0-9a-f]{32}").isNotEqualTo(TRACE_ID);
        assertThat(span.getParentSpanContext().isValid()).isFalse();
    }

    @Test
    void malformedTraceparentIsIgnoredAndTheRequestSucceeds() {
        get(RUNS_PATH + "/" + UUID.randomUUID(), "garbage").expectStatus().isNotFound();

        var span = awaitServerSpan();
        assertThat(span.getTraceId()).matches("[0-9a-f]{32}").isNotEqualTo("garbage");
        assertThat(span.getParentSpanContext().isValid()).isFalse();
    }

    @Test
    void spanAttributesContainNoTaskOrAuthorization() {
        restTestClient.post()
                .uri("http://127.0.0.1:" + port + RUNS_PATH)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new RunRequest(SECRET_TASK, null, null))
                .exchange().expectStatus().isCreated();

        awaitServerSpan();
        var texts = exporter.getFinishedSpanItems().stream()
                .flatMap((span) -> Stream.concat(
                        Stream.of(span.getName()),
                        span.getAttributes().asMap().values().stream().map(String::valueOf)))
                .toList();
        var leaks = texts.stream()
                .filter((text) -> text.contains(SECRET_TASK)
                        || text.contains(TestApiKeys.CLIENT_KEY)
                        || text.toLowerCase(Locale.ROOT).contains("bearer"))
                .toList();
        assertThat(texts).contains("/api/v1/runs");
        assertThat(leaks).isEmpty();
    }

    @Test
    void noOtlpExporterWithoutAnEndpoint() {
        var otlpBeans = context.getBeansOfType(Object.class).values().stream()
                .map((bean) -> bean.getClass().getName())
                .filter((name) -> name.equals(OTLP_SPAN_EXPORTER) || name.equals(OTLP_METER_REGISTRY))
                .toList();

        assertThat(otlpBeans).isEmpty();
    }

    @Test
    void ecsLogLineUnderASpanCarriesTraceAndSpanIds(final CapturedOutput output) throws Exception {
        // The test application already initialised logging in this JVM, and Boot skips a second
        // initialisation, so the structured format would never apply to the app started below.
        LoggingSystem.get(getClass().getClassLoader()).cleanUp();
        var running = SpringApplication.from(ControlplaneApplication::main)
                .with(PostgresContainerConfig.class)
                .withAdditionalProfiles("test-keys")
                .run("--server.port=0", "--management.server.port=0",
                        "--logging.structured.format.console=ecs");
        try {
            var tracer = running.getApplicationContext().getBean(Tracer.class);
            var span = tracer.nextSpan().name("ecs-test").start();
            try (var ignored = tracer.withSpan(span)) {
                LOG.info(LOGGED_MESSAGE);
            }
            span.end();

            var line = output.getAll().lines()
                    .filter((candidate) -> candidate.contains(LOGGED_MESSAGE))
                    .findFirst().orElseThrow();
            var values = JSON.readTree(line).values().stream()
                    .filter(JsonNode::isString).map(JsonNode::asString).toList();
            assertThat(values).contains(span.context().traceId(), span.context().spanId());
        } finally {
            running.getApplicationContext().close();
        }
    }

    private RestTestClient.ResponseSpec get(final String path, final String traceparent) {
        var request = restTestClient.get()
                .uri("http://127.0.0.1:" + port + path)
                .header(HttpHeaders.AUTHORIZATION, TestApiKeys.clientAuthorization());
        if (traceparent != null) {
            request = request.header(TRACEPARENT, traceparent);
        }

        return request.exchange();
    }

    // Export is asynchronous (batch processor), so force a flush and wait for the span.
    private SpanData awaitServerSpan() {
        Awaitility.await().atMost(EXPORT_WAIT).pollInterval(FLUSH_INTERVAL)
                .until(() -> !serverSpans().isEmpty());

        return serverSpans().getFirst();
    }

    private List<SpanData> serverSpans() {
        return exporter.getFinishedSpanItems().stream()
                .filter((span) -> span.getKind() == SpanKind.SERVER)
                .toList();
    }
}
