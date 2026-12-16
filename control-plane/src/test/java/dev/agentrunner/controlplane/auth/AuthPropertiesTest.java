package dev.agentrunner.controlplane.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.agentrunner.controlplane.auth.AuthProperties.ClientKey;
import dev.agentrunner.controlplane.auth.AuthProperties.WorkerKey;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;

class AuthPropertiesTest {

    private static final String HASH =
            "c46a9782ce57837df44ca52e147267f143f3a3f9e256e2ad2039c37b46d6526e";

    @Test
    void validEntriesHaveNoViolations() {
        var properties = new AuthProperties(List.of(new ClientKey("test-client", HASH)),
                List.of(new WorkerKey("worker-1", HASH)));

        assertThat(violationsFor(properties)).isEmpty();
    }

    @Test
    void aWorkerIdWithASpaceIsRejected() {
        var properties = new AuthProperties(List.of(),
                List.of(new WorkerKey("worker 1", HASH)));

        assertThat(violationsFor(properties)).extracting((violation) -> violation.getPropertyPath().toString())
                .containsExactly("workers[0].workerId");
    }

    @Test
    void aClientNameWithASpaceIsRejected() {
        var properties = new AuthProperties(List.of(new ClientKey("test client", HASH)),
                List.of());

        assertThat(violationsFor(properties)).extracting((violation) -> violation.getPropertyPath().toString())
                .containsExactly("clients[0].name");
    }

    private static Set<ConstraintViolation<AuthProperties>> violationsFor(
            final AuthProperties properties) {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            return factory.getValidator().validate(properties);
        }
    }
}
