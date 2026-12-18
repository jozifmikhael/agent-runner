package dev.agentrunner.controlplane.run.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.agentrunner.controlplane.run.config.LeaseProperties;
import dev.agentrunner.controlplane.run.entity.Run;
import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.run.service.ClaimSignal;
import dev.agentrunner.controlplane.run.service.RunService;
import dev.agentrunner.controlplane.support.PostgresContainerConfig;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresContainerConfig.class)
class ClaimConcurrencyIT {

    private static final int QUEUED_RUN_COUNT = 30;
    private static final int WORKER_THREAD_COUNT = 10;
    private static final int PRIORITY_CLAIMERS = 5;
    private static final int PRIORITY_ROUNDS = 100;
    private static final Duration CLAIM_TASK_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration LONG_POLL_WAIT = Duration.ofSeconds(3);
    private static final Duration WAKE_BOUND = Duration.ofSeconds(2);

    @Autowired
    private RunRepository runRepository;

    @Autowired
    private RunService runService;

    @Autowired
    private ClaimSignal claimSignal;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private LeaseProperties leaseProperties;

    @BeforeEach
    void truncateRuns() {
        jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
    }

    @Test
    void concurrentClaimsEachClaimADistinctRunExactlyOnce() {
        seedQueuedRuns(QUEUED_RUN_COUNT);

        var startingGun = new CountDownLatch(1);
        var claimedRunIds = ConcurrentHashMap.<UUID>newKeySet();
        var totalClaims = new AtomicInteger();

        try (ExecutorService executor = Executors.newFixedThreadPool(WORKER_THREAD_COUNT)) {
            List<Callable<Void>> claimTasks = IntStream.range(0, WORKER_THREAD_COUNT)
                    .<Callable<Void>>mapToObj((workerIndex) -> () -> {
                        startingGun.await();
                        claimUntilEmpty("worker-" + workerIndex, claimedRunIds, totalClaims);
                        return null;
                    })
                    .toList();

            var futures = claimTasks.stream().map(executor::submit).toList();
            startingGun.countDown();
            awaitAll(futures);
        }

        assertThat(totalClaims.get()).isEqualTo(QUEUED_RUN_COUNT);
        assertThat(claimedRunIds).hasSize(QUEUED_RUN_COUNT);
    }

    // Every claimer is parked before any run exists, so each run reaches a worker only through the
    // wake-up path; the waiters stampede on one signal and SKIP LOCKED still hands each run out once.
    @Test
    void longPollingClaimersEachClaimADistinctRunExactlyOnce() {
        var claimedRunIds = ConcurrentHashMap.<UUID>newKeySet();
        var totalClaims = new AtomicInteger();

        try (ExecutorService executor = Executors.newFixedThreadPool(WORKER_THREAD_COUNT)) {
            var futures = IntStream.range(0, WORKER_THREAD_COUNT)
                    .mapToObj((workerIndex) -> executor.submit(() -> longPollUntilAllClaimed(
                            "worker-" + workerIndex, claimedRunIds, totalClaims)))
                    .toList();
            Awaitility.await()
                    .atMost(CLAIM_TASK_TIMEOUT)
                    .until(() -> claimSignal.waiterCount() == WORKER_THREAD_COUNT);

            seedQueuedRuns(QUEUED_RUN_COUNT);
            // Under the wait deadline, so only the wake-up can have delivered the runs.
            Awaitility.await()
                    .atMost(WAKE_BOUND)
                    .until(() -> totalClaims.get() == QUEUED_RUN_COUNT);
            awaitAll(futures);
        }

        assertThat(totalClaims.get()).isEqualTo(QUEUED_RUN_COUNT);
        assertThat(claimedRunIds).hasSize(QUEUED_RUN_COUNT);
    }

    @Test
    void highPriorityRunIsClaimedBeforeAnOlderNormalOne() {
        var low = seedRunWithPriority(RunPriority.LOW, 1);
        var normalOld = seedRunWithPriority(RunPriority.NORMAL, 2);
        var high = seedRunWithPriority(RunPriority.HIGH, 3);
        var normalNew = seedRunWithPriority(RunPriority.NORMAL, 4);

        var claimed = IntStream.range(0, 4)
                .mapToObj((i) -> runRepository.claimNext("worker-1",
                        leaseProperties.duration().toMillis()).orElseThrow().id())
                .toList();

        assertThat(claimed).containsExactly(high, normalOld, normalNew, low);
    }

    // With SKIP LOCKED a claimer skips only rows the other four have locked or claimed, so five
    // simultaneous claims over five HIGH runs always take exactly those five.
    @Test
    void concurrentClaimsNeverShareARunAcrossPriorities() {
        try (ExecutorService executor = Executors.newFixedThreadPool(PRIORITY_CLAIMERS)) {
            for (var round = 1; round <= PRIORITY_ROUNDS; round++) {
                jdbcClient.sql("TRUNCATE TABLE run_events, runs").update();
                var highIds = seedPriorityBands();

                var claimedIds = claimConcurrently(executor);

                assertThat(claimedIds).as("round %d", round)
                        .hasSize(PRIORITY_CLAIMERS)
                        .doesNotHaveDuplicates()
                        .containsExactlyInAnyOrderElementsOf(highIds);
            }
        }
    }

    private List<UUID> claimConcurrently(final ExecutorService executor) {
        var startingGun = new CountDownLatch(1);
        var futures = IntStream.range(0, PRIORITY_CLAIMERS)
                .mapToObj((workerIndex) -> executor.submit(() -> {
                    startingGun.await();
                    return runRepository.claimNext("worker-" + workerIndex,
                            leaseProperties.duration().toMillis()).orElseThrow().id();
                }))
                .toList();
        startingGun.countDown();

        return futures.stream().map(this::getWithin).toList();
    }

    private UUID getWithin(final Future<UUID> future) {
        try {
            return future.get(CLAIM_TASK_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException(e);
        }
    }

    // Oldest first: five LOW, five NORMAL, then five HIGH, so only the priority puts HIGH first.
    private List<UUID> seedPriorityBands() {
        var highIds = new ArrayList<UUID>();
        var minute = 0;
        for (var priority : List.of(RunPriority.LOW, RunPriority.NORMAL, RunPriority.HIGH)) {
            for (var i = 0; i < PRIORITY_CLAIMERS; i++) {
                var id = seedRunWithPriority(priority, minute++);
                if (priority == RunPriority.HIGH) {
                    highIds.add(id);
                }
            }
        }

        return highIds;
    }

    private UUID seedRunWithPriority(final RunPriority priority, final int minute) {
        return jdbcClient.sql("""
                INSERT INTO runs (task, priority, created_at)
                VALUES ('task', CAST(:priority AS run_priority),
                    timestamptz '2020-01-01 00:00:00+00' + :minute * interval '1 minute')
                RETURNING id
                """)
                .param("priority", priority.name())
                .param("minute", minute)
                .query(UUID.class)
                .single();
    }

    private void longPollUntilAllClaimed(final String workerId, final Set<UUID> claimedRunIds,
            final AtomicInteger totalClaims) {
        while (totalClaims.get() < QUEUED_RUN_COUNT) {
            runService.claimNext(workerId, LONG_POLL_WAIT).ifPresent((run) -> {
                claimedRunIds.add(run.id());
                totalClaims.incrementAndGet();
            });
        }
    }

    private void seedQueuedRuns(final int count) {
        IntStream.range(0, count).forEach(
                (i) -> runRepository.createRun("task-" + i, RunPriority.NORMAL, List.of()));
    }

    private void claimUntilEmpty(final String workerId, final Set<UUID> claimedRunIds,
            final AtomicInteger totalClaims) {
        Optional<Run> claim;
        while ((claim = runRepository.claimNext(workerId, leaseProperties.duration().toMillis()))
                .isPresent()) {
            claimedRunIds.add(claim.get().id());
            totalClaims.incrementAndGet();
        }
    }

    private void awaitAll(final List<? extends Future<?>> futures) {
        futures.forEach((future) -> {
            try {
                future.get(CLAIM_TASK_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException | ExecutionException | TimeoutException e) {
                throw new IllegalStateException("Claim task failed", e);
            }
        });
    }
}
