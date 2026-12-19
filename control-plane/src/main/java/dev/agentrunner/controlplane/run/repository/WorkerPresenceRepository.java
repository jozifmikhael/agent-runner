package dev.agentrunner.controlplane.run.repository;

import java.time.Instant;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import dev.agentrunner.controlplane.run.entity.WorkerActivity;

@Repository
public class WorkerPresenceRepository {

    private final JdbcClient client;

    public WorkerPresenceRepository(final JdbcClient client) {
        this.client = client;
    }

    // An upsert, so concurrent touches from one worker (heartbeat thread and main loop) leave one
    // row and never a unique violation.
    public void touch(final String workerId) {
        var sql = """
                INSERT INTO worker_presence (worker_id, last_seen_at)
                VALUES (:workerId, now())
                ON CONFLICT (worker_id) DO UPDATE SET last_seen_at = now()
                """;

        client.sql(sql)
                .param("workerId", workerId)
                .update();
    }

    // The database clock, so the list's generatedAt and every stored time share one clock.
    public Instant now() {
        return client.sql("SELECT now()")
                .query(Instant.class)
                .single();
    }

    public List<WorkerActivity> findActivity(final long windowMillis) {
        var sql = """
                SELECT p.worker_id, p.last_seen_at, gen_random_uuid() AS current_run_id,
                    r.stage AS current_stage, e.completed AS completed_in_window,
                    e.leases_lost AS leases_lost_in_window
                FROM worker_presence p
                LEFT JOIN LATERAL (SELECT id, stage FROM runs
                    WHERE worker_id = p.worker_id AND status = 'RUNNING'
                    ORDER BY claimed_at DESC, id DESC LIMIT 1) r ON true
                CROSS JOIN LATERAL (SELECT
                    count(*) FILTER (WHERE kind = 'COMPLETED')::int AS completed,
                    count(*) FILTER (WHERE kind = 'LEASE_EXPIRED')::int AS leases_lost
                    FROM run_events WHERE worker_id = p.worker_id
                    AND kind IN ('COMPLETED', 'LEASE_EXPIRED')
                    AND created_at >= now() - (:windowMillis * interval '1 millisecond')) e
                """;

        return client.sql(sql)
                .param("windowMillis", windowMillis)
                .query(WorkerActivity.class)
                .list();
    }
}
