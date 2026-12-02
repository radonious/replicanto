ALTER TABLE project
    ADD COLUMN status text,
    ADD COLUMN balance bigint NOT NULL DEFAULT 0,
    ADD COLUMN visits bigint NOT NULL DEFAULT 0,
    ADD COLUMN contributors jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(contributors) = 'array'),
    ADD COLUMN description text NOT NULL DEFAULT '';
