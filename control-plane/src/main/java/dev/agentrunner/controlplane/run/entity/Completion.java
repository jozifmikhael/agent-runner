package dev.agentrunner.controlplane.run.entity;

// What the gate decided for a worker's completion: the status to store, and the gate_held event
// message when it holds the run (null otherwise). evaluation is null on a failed completion.
public record Completion(RunStatus status, String message, String result, Evaluation evaluation,
        String heldMessage) {
}
