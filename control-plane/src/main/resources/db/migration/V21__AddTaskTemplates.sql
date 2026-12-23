-- tags_at_most_ten on runs has the same bound; both mirror TextLimits.MAX_TAGS.
CREATE TABLE task_templates (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name text NOT NULL CONSTRAINT task_templates_name_unique UNIQUE,
    task text NOT NULL,
    priority run_priority NOT NULL DEFAULT 'NORMAL',
    tags text[] NOT NULL DEFAULT '{}'
        CONSTRAINT task_templates_tags_at_most_ten CHECK (cardinality(tags) <= 10),
    created_at timestamptz NOT NULL DEFAULT now()
);
