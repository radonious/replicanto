-- Привязка идентификатора процесса к хранилищу, чтобы после рестарта
-- продолжать выдавать метки от имени той же реплики.
CREATE TABLE replicanto_replica_identity (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    replica_id text NOT NULL
);
