package dev.agentrunner.controlplane.run.dto;

import java.util.List;

import dev.agentrunner.controlplane.run.entity.RunPage;

public record RunPageResponse(List<RunResponse> items, String nextCursor) {
    public static RunPageResponse from(final RunPage page) {
        var items = page.items()
                .stream()
                .map(RunResponse::from)
                .toList();
        var nextCursor = page.next() == null ? null : page.next().encode();

        return new RunPageResponse(items, nextCursor);
    }
}
