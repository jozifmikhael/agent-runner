package dev.agentrunner.controlplane.run.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import dev.agentrunner.controlplane.run.listener.RunNotificationListener;

class NotificationListenerHealthIndicatorTest {

    private final RunNotificationListener listener = mock(RunNotificationListener.class);
    private final NotificationListenerHealthIndicator indicator =
            new NotificationListenerHealthIndicator(listener);

    @Test
    void upWhenListening() {
        when(listener.isListening()).thenReturn(true);

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).isEmpty();
    }

    @Test
    void downWhenNotListening() {
        when(listener.isListening()).thenReturn(false);

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).isEmpty();
    }
}
