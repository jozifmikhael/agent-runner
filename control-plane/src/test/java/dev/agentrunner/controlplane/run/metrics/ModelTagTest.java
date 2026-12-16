package dev.agentrunner.controlplane.run.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class ModelTagTest {

    private static final int LIMIT = ModelTag.MAX_MODEL_TAG_VALUES;
    private static final int CALLERS = LIMIT * 4;
    private static final int ROUNDS = 200;

    private final ModelTag modelTag = new ModelTag();

    @Test
    void keepsAWellFormedModel() {
        assertThat(modelTag.valueFor("claude-sonnet-4.5_x")).isEqualTo("claude-sonnet-4.5_x");
    }

    @Test
    void replacesMalformedWithOther() {
        assertThat(modelTag.valueFor("has space")).isEqualTo("other");
        assertThat(modelTag.valueFor("x".repeat(65))).isEqualTo("other");
        assertThat(modelTag.valueFor("")).isEqualTo("other");
        assertThat(modelTag.valueFor(null)).isEqualTo("other");
        assertThat(modelTag.valueFor("a/b")).isEqualTo("other");
        assertThat(modelTag.valueFor("x".repeat(64))).isEqualTo("x".repeat(64));
    }

    @Test
    void seventeenthDistinctModelIsOther() {
        IntStream.range(0, LIMIT).forEach((i) -> modelTag.valueFor("model-" + i));

        assertThat(modelTag.valueFor("model-" + LIMIT)).isEqualTo("other");
    }

    @Test
    void aKnownModelStaysAfterTheLimit() {
        IntStream.range(0, LIMIT).forEach((i) -> modelTag.valueFor("model-" + i));

        assertThat(modelTag.valueFor("model-0")).isEqualTo("model-0");
    }

    // Many short rounds: one race window per round is narrow, so a single round could pass by luck.
    @Test
    void concurrentNewModelsNeverExceedTheLimit() throws Exception {
        for (var round = 0; round < ROUNDS; round++) {
            var kept = keptByConcurrentCallers(new ModelTag());

            assertThat(kept).hasSize(LIMIT);
        }
    }

    private List<String> keptByConcurrentCallers(final ModelTag tag) throws Exception {
        var start = new CountDownLatch(1);
        var results = new ArrayList<Future<String>>();
        try (var executor = Executors.newFixedThreadPool(CALLERS)) {
            for (var i = 0; i < CALLERS; i++) {
                var model = "model-" + i;
                results.add(executor.submit(() -> {
                    start.await();
                    return tag.valueFor(model);
                }));
            }
            start.countDown();
        }

        var kept = new ArrayList<String>();
        for (var result : results) {
            var value = result.get();
            if (!value.equals("other")) {
                kept.add(value);
            }
        }

        return kept;
    }
}
