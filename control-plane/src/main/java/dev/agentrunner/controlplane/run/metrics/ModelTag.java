package dev.agentrunner.controlplane.run.metrics;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

// A worker supplies the model name, so it cannot become a tag as-is: an unbounded set of values
// would grow the registry, and the scrape, without limit.
public final class ModelTag {

    static final int MAX_MODEL_TAG_VALUES = 16;
    static final String OTHER = "other";

    private static final Pattern WELL_FORMED = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    // Guarded by this.
    private final Set<String> known = new HashSet<>();

    public synchronized String valueFor(final String model) {
        if (model == null || !WELL_FORMED.matcher(model).matches()) {
            return OTHER;
        }
        if (known.contains(model)) {
            return model;
        }
        if (known.size() >= MAX_MODEL_TAG_VALUES) {
            return OTHER;
        }
        known.add(model);

        return model;
    }
}
