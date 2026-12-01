package dev.agentrunner.controlplane.run.entity;

import java.util.List;

// next is null on the last page.
public record RunPage(List<Run> items, RunCursor next) {
}
