CREATE TABLE project (
    id uuid PRIMARY KEY,
    name text NOT NULL,
    labels jsonb NOT NULL CHECK (jsonb_typeof(labels) = 'array')
);

CREATE TRIGGER replicanto_project_identity
AFTER INSERT OR DELETE OR UPDATE OF id ON project
FOR EACH ROW EXECUTE FUNCTION replicanto_register_entity('project');
