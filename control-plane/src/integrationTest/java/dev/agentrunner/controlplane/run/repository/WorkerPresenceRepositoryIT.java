package dev.agentrunner.controlplane.run.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.agentrunner.controlplane.support.PostgresContainerConfig;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresContainerConfig.class)
class WorkerPresenceRepositoryIT {

    private static final int ROUNDS = 100;
    private static final int TOUCHING_THREADS = 2;
    private static final Duration TASK_TIMEOUT = Duration.ofSeconds(10);

    @Autowired
    private WorkerPresenceRepository repository;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void truncatePresence() {
        jdbcClient.sql("TRUNCATE TABLE worker_presence").update();
    }

    // The heartbeat thread and the main loop of one worker touch at the same time; the first
    // touch of a new id is the racing insert.
    @Test
    void concurrentTouchesForOneWorkerLeaveOneRow()
            throws InterruptedException, ExecutionException, TimeoutException {
        try (ExecutorService executor = Executors.newFixedThreadPool(TOUCHING_THREADS)) {
            for (var round = 0; round < ROUNDS; round++) {
                var workerId = "worker-" + UUID.randomUUID();
                var startingGun = new CyclicBarrier(TOUCHING_THREADS);
                var touches = IntStream.range(0, TOUCHING_THREADS)
                        .mapToObj((i) -> executor.submit(() -> {
                            startingGun.await();
                            repository.touch(workerId);
                            return null;
                        }))
                        .toList();

                for (var touch : touches) {
                    touch.get(TASK_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                }

                assertThat(rowsFor(workerId)).isEqualTo(1);
            }
        }
    }

    private long rowsFor(final String workerId) {
        return jdbcClient.sql("SELECT count(*) FROM worker_presence WHERE worker_id = :workerId")
                .param("workerId", workerId)
                .query(Long.class)
                .single();
    }
}
