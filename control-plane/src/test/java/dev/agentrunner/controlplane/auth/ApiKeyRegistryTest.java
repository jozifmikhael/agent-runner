package dev.agentrunner.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.agentrunner.controlplane.auth.AuthProperties.ClientKey;
import dev.agentrunner.controlplane.auth.AuthProperties.WorkerKey;
import dev.agentrunner.controlplane.support.TestApiKeys;

@ExtendWith(OutputCaptureExtension.class)
class ApiKeyRegistryTest {

    private static final String CLIENT_HASH = ApiKeys.sha256Hex(TestApiKeys.CLIENT_KEY);
    private static final String WORKER_HASH = ApiKeys.sha256Hex(TestApiKeys.WORKER_1_KEY);
    private static final String OTHER_HASH = ApiKeys.sha256Hex(TestApiKeys.WORKER_2_KEY);
    private static final String NO_KEYS_WARNING =
            "No API keys configured; every /api/v1 request will be refused";

    @Test
    void resolvesAClientKey() {
        var registry = registry(List.of(new ClientKey("test-client", CLIENT_HASH)),
                List.of(new WorkerKey("worker-1", WORKER_HASH)));

        assertThat(registry.resolve(TestApiKeys.CLIENT_KEY))
                .contains(new ClientPrincipal("test-client"));
    }

    @Test
    void resolvesAWorkerKey() {
        var registry = registry(List.of(new ClientKey("test-client", CLIENT_HASH)),
                List.of(new WorkerKey("worker-1", WORKER_HASH)));

        assertThat(registry.resolve(TestApiKeys.WORKER_1_KEY))
                .contains(new WorkerPrincipal("worker-1"));
    }

    @Test
    void workerIdsListsConfiguredIdsInOrder() {
        var registry = registry(List.of(new ClientKey("test-client", CLIENT_HASH)),
                List.of(new WorkerKey("worker-2", OTHER_HASH),
                        new WorkerKey("worker-1", WORKER_HASH)));

        assertThat(registry.workerIds()).containsExactly("worker-2", "worker-1");
    }

    @Test
    void unknownKeyResolvesToNothing() {
        var registry = registry(List.of(new ClientKey("test-client", CLIENT_HASH)),
                List.of(new WorkerKey("worker-1", WORKER_HASH)));

        assertThat(registry.resolve(TestApiKeys.WORKER_2_KEY)).isEmpty();
    }

    @Test
    void rejectsMalformedHashWithoutEchoingIt() {
        var malformed = "NOT-A-HASH-secret-looking-value";

        assertThatThrownBy(() -> registry(List.of(),
                List.of(new WorkerKey("worker-1", WORKER_HASH),
                        new WorkerKey("worker-2", malformed))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("agent-runner.auth.workers[1].sha256 "
                        + "must be 64 lowercase hex characters");
    }

    @Test
    void rejectsAKeyPastedAsAHash() {
        assertThatThrownBy(() -> registry(
                List.of(new ClientKey("test-client", TestApiKeys.CLIENT_KEY)), List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("agent-runner.auth.clients[0].sha256 "
                        + "holds an API key, not its SHA-256 hash");
    }

    @Test
    void rejectsDuplicateHash() {
        assertThatThrownBy(() -> registry(List.of(new ClientKey("test-client", CLIENT_HASH)),
                List.of(new WorkerKey("worker-1", WORKER_HASH),
                        new WorkerKey("worker-2", CLIENT_HASH))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("agent-runner.auth.workers[1].sha256 "
                        + "duplicates agent-runner.auth.clients[0].sha256");
    }

    @Test
    void rejectsDuplicateWorkerId() {
        assertThatThrownBy(() -> registry(List.of(),
                List.of(new WorkerKey("worker-1", WORKER_HASH),
                        new WorkerKey("worker-1", OTHER_HASH))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("agent-runner.auth.workers[1].worker-id "
                        + "duplicates agent-runner.auth.workers[0].worker-id");
    }

    @Test
    void rejectsDuplicateClientName() {
        assertThatThrownBy(() -> registry(
                List.of(new ClientKey("test-client", CLIENT_HASH),
                        new ClientKey("test-client", OTHER_HASH)),
                List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("agent-runner.auth.clients[1].name "
                        + "duplicates agent-runner.auth.clients[0].name");
    }

    @Test
    void noKeysConfiguredLogsOneWarning(final CapturedOutput output) {
        registry(List.of(), List.of());

        assertThat(output.getAll().lines().filter((line) -> line.contains(NO_KEYS_WARNING)))
                .hasSize(1);
        assertThat(output.getAll().lines()
                .filter((line) -> line.endsWith(NO_KEYS_WARNING) && line.contains("WARN")))
                .hasSize(1);
    }

    @Test
    void configuredKeysLogNoWarning(final CapturedOutput output) {
        registry(List.of(new ClientKey("test-client", CLIENT_HASH)), List.of());

        assertThat(output.getAll()).doesNotContain(NO_KEYS_WARNING);
    }

    private static ApiKeyRegistry registry(final List<ClientKey> clients,
            final List<WorkerKey> workers) {
        return new ApiKeyRegistry(new AuthProperties(clients, workers));
    }
}
