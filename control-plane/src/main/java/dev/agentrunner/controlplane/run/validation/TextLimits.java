package dev.agentrunner.controlplane.run.validation;

public final class TextLimits {

    // UTF-16 code units (String.length()), not bytes or code points.
    public static final int MAX_OUTPUT_LENGTH = 100_000;

    public static final int MAX_MESSAGE_LENGTH = 256;

    public static final int MAX_MODEL_LENGTH = 64;

    public static final int MAX_COMMENT_LENGTH = 1000;

    public static final int MAX_REASONS = 10;

    public static final int MAX_REASON_LENGTH = 500;

    private TextLimits() {
    }
}
