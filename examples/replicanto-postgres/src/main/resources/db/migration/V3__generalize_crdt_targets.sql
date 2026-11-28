CREATE TABLE replicanto_entity (
    entity_type text NOT NULL,
    entity_id uuid NOT NULL,
    PRIMARY KEY (entity_type, entity_id)
);

INSERT INTO replicanto_entity (entity_type, entity_id)
SELECT 'team', id FROM team;

ALTER TABLE replicanto_crdt_state
    DROP CONSTRAINT replicanto_crdt_state_entity_type_check,
    DROP CONSTRAINT replicanto_crdt_state_entity_id_fkey,
    ADD FOREIGN KEY (entity_type, entity_id) REFERENCES replicanto_entity (entity_type, entity_id);

ALTER TABLE replicanto_applied_operation DROP CONSTRAINT replicanto_applied_operation_team_id_fkey;
ALTER TABLE replicanto_applied_operation RENAME COLUMN team_id TO entity_id;
ALTER TABLE replicanto_applied_operation ADD COLUMN entity_type text, ADD COLUMN field_id text;

UPDATE replicanto_applied_operation SET entity_type = 'team', field_id = 'active_incidents';

ALTER TABLE replicanto_applied_operation
    ALTER COLUMN entity_type SET NOT NULL,
    ALTER COLUMN field_id SET NOT NULL,
    ADD FOREIGN KEY (entity_type, entity_id) REFERENCES replicanto_entity (entity_type, entity_id);

CREATE INDEX replicanto_applied_operation_target_idx ON replicanto_applied_operation (entity_type, entity_id);

-- Приложение устанавливает этот триггер для каждой реплицируемой таблицы с UUID id.
-- Удаление прикладной строки откатывается, если на её регистрацию ещё ссылается снимок или журнал.
CREATE FUNCTION replicanto_register_entity() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF OLD.id <> NEW.id THEN
            RAISE EXCEPTION 'Replicated entity identity cannot be changed' USING ERRCODE = '23514';
        END IF;
    ELSIF TG_OP = 'INSERT' THEN
        EXECUTE format('INSERT INTO %I.replicanto_entity (entity_type, entity_id) VALUES ($1, $2)', TG_TABLE_SCHEMA)
        USING TG_ARGV[0], NEW.id;
    ELSE
        EXECUTE format('DELETE FROM %I.replicanto_entity WHERE entity_type = $1 AND entity_id = $2', TG_TABLE_SCHEMA)
        USING TG_ARGV[0], OLD.id;
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER replicanto_team_identity
AFTER INSERT OR DELETE OR UPDATE OF id ON team
FOR EACH ROW EXECUTE FUNCTION replicanto_register_entity('team');
