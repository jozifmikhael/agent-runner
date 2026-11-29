package dev.agentrunner.controlplane.run.validation;

public final class TextLimits {

    // UTF-16 code units (String.length()), not bytes or code points.
    public static final int MAX_OUTPUT_LENGTH = 100_000;

    public static final int MAX_MESSAGE_LENGTH = 256;

    private TextLimits() {
    }
}
