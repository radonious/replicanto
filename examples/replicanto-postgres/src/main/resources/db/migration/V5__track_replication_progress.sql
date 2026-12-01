ALTER TABLE replicanto_crdt_state ADD COLUMN sync_revision bigint NOT NULL DEFAULT 1;

CREATE FUNCTION replicanto_advance_sync_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.snapshot IS DISTINCT FROM OLD.snapshot THEN
        NEW.sync_revision := OLD.sync_revision + 1;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER replicanto_crdt_state_sync_revision
    BEFORE UPDATE OF snapshot ON replicanto_crdt_state
    FOR EACH ROW EXECUTE FUNCTION replicanto_advance_sync_revision();

CREATE TABLE replicanto_sync_ack (
    peer_url text NOT NULL,
    team_id uuid NOT NULL REFERENCES team(id),
    revision bigint NOT NULL CHECK (revision > 0),
    snapshot jsonb NOT NULL,
    PRIMARY KEY (peer_url, team_id)
);

CREATE TABLE replicanto_sync_receipt (
    sender_id text NOT NULL,
    team_id uuid NOT NULL REFERENCES team(id),
    revision bigint NOT NULL CHECK (revision > 0),
    PRIMARY KEY (sender_id, team_id)
);
