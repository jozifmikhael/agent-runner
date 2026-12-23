package dev.agentrunner.controlplane.template.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import dev.agentrunner.controlplane.run.entity.RunPriority;
import dev.agentrunner.controlplane.template.entity.TaskTemplate;

@Repository
public class TemplateRepository {

    private static final String TEMPLATE_COLUMNS = "id, name, task, priority, "
            + "array_to_string(tags, ',') AS tags, created_at";

    private final JdbcClient client;

    public TemplateRepository(final JdbcClient client) {
        this.client = client;
    }

    public List<TaskTemplate> findAll() {
        var sql = """
                SELECT %s
                FROM task_templates
                ORDER BY name
                """.formatted(TEMPLATE_COLUMNS);

        return client.sql(sql)
                .query(TaskTemplate.class)
                .list();
    }

    public long count() {
        return client.sql("SELECT count(*) FROM task_templates")
                .query(Long.class)
                .single();
    }

    // Empty when the name is taken: the unique constraint decides a race, not a prior read.
    public Optional<TaskTemplate> insertIfAbsent(final String name, final String task,
            final RunPriority priority, final List<String> tags) {
        var sql = """
                INSERT INTO task_templates (name, task, priority, tags)
                VALUES (:name, :task, CAST(:priority AS run_priority), CAST(:tags AS text[]))
                ON CONFLICT (name) DO NOTHING
                RETURNING %s
                """.formatted(TEMPLATE_COLUMNS);

        return client.sql(sql)
                .param("name", name)
                .param("task", task)
                .param("priority", priority.name())
                .param("tags", tags.toArray(String[]::new))
                .query(TaskTemplate.class)
                .optional();
    }

    public int deleteById(final UUID templateId) {
        return client.sql("DELETE FROM task_templates WHERE id = :id")
                .param("id", templateId)
                .update();
    }
}
