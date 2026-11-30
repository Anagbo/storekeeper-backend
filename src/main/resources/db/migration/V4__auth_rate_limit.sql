-- V4: rate limits for sign-in, kept in the database (no Redis).
-- One row per bucket: "ip:<address>" or "phone:<sha-256 of the number>" (numbers that
-- may not belong to anyone are not stored in clear). A fixed window starts at the
-- first hit; rows older than a day are deleted now and then.

CREATE TABLE auth_rate_limit (
    bucket        text        PRIMARY KEY,
    window_start  timestamptz NOT NULL,
    hits          integer     NOT NULL
);

CREATE INDEX auth_rate_limit_window_idx ON auth_rate_limit (window_start);
