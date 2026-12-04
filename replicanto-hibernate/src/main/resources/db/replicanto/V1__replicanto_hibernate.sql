CREATE TABLE replicanto_entity (
    entity_type text NOT NULL,
    entity_id uuid NOT NULL,
    PRIMARY KEY (entity_type, entity_id)
);

CREATE TABLE replicanto_crdt_state (
    entity_type text NOT NULL,
    entity_id uuid NOT NULL,
    field_id text NOT NULL,
    snapshot jsonb NOT NULL CHECK (jsonb_typeof(snapshot) = 'object'),
    PRIMARY KEY (entity_type, entity_id, field_id),
    FOREIGN KEY (entity_type, entity_id) REFERENCES replicanto_entity (entity_type, entity_id)
);

CREATE TABLE replicanto_applied_operation (
    operation_id uuid PRIMARY KEY,
    entity_type text NOT NULL,
    entity_id uuid NOT NULL,
    field_id text NOT NULL,
    command_name text NOT NULL,
    command_params jsonb NOT NULL CHECK (jsonb_typeof(command_params) = 'object'),
    FOREIGN KEY (entity_type, entity_id) REFERENCES replicanto_entity (entity_type, entity_id)
);

CREATE INDEX replicanto_applied_operation_target_idx ON replicanto_applied_operation (entity_type, entity_id);

CREATE TABLE replicanto_replica_identity (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    replica_id text NOT NULL
);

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
