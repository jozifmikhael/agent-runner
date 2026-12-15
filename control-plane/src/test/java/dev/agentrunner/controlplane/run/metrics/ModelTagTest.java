package dev.agentrunner.controlplane.run.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class ModelTagTest {

    private static final int LIMIT = ModelTag.MAX_MODEL_TAG_VALUES;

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

    @Test
    void concurrentNewModelsNeverExceedTheLimit() throws Exception {
        var threads = LIMIT * 4;
        var start = new CountDownLatch(1);
        var results = new ArrayList<java.util.concurrent.Future<String>>();
        try (var executor = Executors.newFixedThreadPool(threads)) {
            for (var i = 0; i < threads; i++) {
                var model = "model-" + i;
                results.add(executor.submit(() -> {
                    start.await();
                    return modelTag.valueFor(model);
                }));
            }
            start.countDown();
        }

        List<String> values = new ArrayList<>();
        for (var result : results) {
            values.add(result.get());
        }
        assertThat(values.stream().filter((value) -> !value.equals("other")).distinct())
                .hasSize(LIMIT);
    }
}
