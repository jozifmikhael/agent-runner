package dev.agentrunner.controlplane.run.exception;

public class InvalidCursorException extends RuntimeException {

    public InvalidCursorException() {
        super("The cursor is not valid; use the nextCursor of a previous page");
    }
}
