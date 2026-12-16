package dev.agentrunner.controlplane.run.health;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import dev.agentrunner.controlplane.run.listener.RunNotificationListener;

// With no listening connection every long-poll claim waits out its deadline, so the control plane
// is not ready to hand out work. Reads a flag only: no lock, no database connection.
@Component
public class NotificationListenerHealthIndicator implements HealthIndicator {

    private final RunNotificationListener listener;

    public NotificationListenerHealthIndicator(final RunNotificationListener listener) {
        this.listener = listener;
    }

    @Override
    public Health health() {
        return (listener.isListening() ? Health.up() : Health.down()).build();
    }
}
