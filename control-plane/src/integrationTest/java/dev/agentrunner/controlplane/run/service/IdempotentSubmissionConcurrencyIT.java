package dev.agentrunner.controlplane.run.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresContainerConfig.class)
class IdempotentSubmissionConcurrencyIT {

    private static final int CONCURRENT_REQUEST_COUNT = 20;
    private static final String IDEMPOTENCY_KEY = "race-key";
    private static final String TASK = "do the thing";
    private static final Duration SUBMIT_TASK_TIMEOUT = Duration.ofSeconds(10);

    @Autowired
    private RunService runService;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    // Drives the full submit path, including the fallback read in replayedRun, which a repository
    // only test never exercises concurrently. Exactly one submission creates the run; the rest
    // replay it; none throw, including the fallback's own read.
    @Test
    void concurrentSubmissionsWithOneKeyCreateExactlyOneRunAndReplayTheRest() {
        var startingGun = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(CONCURRENT_REQUEST_COUNT)) {
            List<Callable<RunSubmission>> submissionTasks = IntStream
                    .range(0, CONCURRENT_REQUEST_COUNT)
                    .<Callable<RunSubmission>>mapToObj((i) -> () -> {
                        startingGun.await();
                        return runService.createRun(TASK, RunPriority.NORMAL, List.of(),
                                IDEMPOTENCY_KEY);
                    })
                    .toList();

            var futures = submissionTasks.stream().map(executor::submit).toList();
            startingGun.countDown();

            var submissions = awaitAll(futures);

            assertThat(submissions).hasSize(CONCURRENT_REQUEST_COUNT);
            assertThat(submissions.stream().filter(RunSubmission::created).count()).isEqualTo(1);
            assertThat(submissions.stream().map((submission) -> submission.run().id()).distinct())
                    .hasSize(1);
        }
    }

    private List<RunSubmission> awaitAll(final List<Future<RunSubmission>> futures) {
        return futures.stream().map(this::await).toList();
    }

    private RunSubmission await(final Future<RunSubmission> future) {
        try {
            return future.get(SUBMIT_TASK_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Submission task failed", e);
        }
    }
}
