CREATE TABLE replicanto_sync_object (
    replica_id text NOT NULL,
    object_type text NOT NULL,
    object_id text NOT NULL,
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    snapshot bytea CHECK (snapshot IS NULL OR revision > 0),
    PRIMARY KEY (replica_id, object_type, object_id)
);

CREATE TABLE replicanto_sync_peer (
    replica_id text NOT NULL,
    object_type text NOT NULL,
    object_id text NOT NULL,
    peer_id text NOT NULL,
    ack_revision bigint CHECK (ack_revision > 0),
    ack_snapshot bytea,
    received_revision bigint CHECK (received_revision > 0),
    CHECK ((ack_revision IS NULL) = (ack_snapshot IS NULL)),
    PRIMARY KEY (replica_id, object_type, object_id, peer_id),
    FOREIGN KEY (replica_id, object_type, object_id)
        REFERENCES replicanto_sync_object (replica_id, object_type, object_id) ON DELETE CASCADE
);
