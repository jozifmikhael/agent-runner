package dev.agentrunner.controlplane.run.controller;

import java.util.Arrays;

import org.springframework.core.convert.converter.Converter;
import org.springframework.stereotype.Component;

import dev.agentrunner.controlplane.run.entity.RunStatus;

// Spring's built-in enum conversion matches constant names (QUEUED), but the API speaks the
// lowercase values RunStatus serializes to, so a query parameter must accept those instead.
@Component
public class RunStatusConverter implements Converter<String, RunStatus> {

    @Override
    public RunStatus convert(final String source) {
        return Arrays.stream(RunStatus.values())
                .filter((status) -> status.getStatus().equals(source))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Unknown run status: " + source));
    }
}
