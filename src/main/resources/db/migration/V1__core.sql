-- V1: core tables for shops, users, devices and offline sync.
-- See backend-and-sync-design.md section 3.1.
--
-- MONEY: every amount in event.payload and thing.data is an integer number of
-- pesewas (1 GHS = 100 pesewas). Never decimals, never floats.
--
-- TENANCY: every row of event and thing belongs to exactly one shop. Every query
-- on them must filter by shop_id, and shop_id comes from the JWT, never the body.

-- One global sequence for seq on both event and thing. A pull cursor is a seq value.
CREATE SEQUENCE sync_seq AS bigint START WITH 1 INCREMENT BY 1;

CREATE TABLE shop (
    id          uuid        PRIMARY KEY,
    name        text        NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    status      text        NOT NULL DEFAULT 'active'
);

-- Owner only in v1.
CREATE TABLE app_user (
    id          uuid        PRIMARY KEY,
    shop_id     uuid        NOT NULL REFERENCES shop (id),
    phone       text        NOT NULL,
    pin_hash    text        NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE device (
    id             uuid        PRIMARY KEY,
    shop_id        uuid        NOT NULL REFERENCES shop (id),
    name           text        NOT NULL,
    registered_at  timestamptz NOT NULL DEFAULT now(),
    last_seen_at   timestamptz NULL,
    revoked_at     timestamptz NULL
);

-- Append-only, immutable. id is a UUID made by the client (no default), so a
-- repeated push is a no-op on the primary key.
CREATE TABLE event (
    id           uuid        PRIMARY KEY,
    shop_id      uuid        NOT NULL REFERENCES shop (id),
    device_id    uuid        NOT NULL REFERENCES device (id),
    type         text        NOT NULL,
    v            smallint    NOT NULL,
    payload      jsonb       NOT NULL,
    created_at   timestamptz NOT NULL,                -- device time
    received_at  timestamptz NOT NULL DEFAULT now(),  -- server time
    reversal_of  uuid        NULL,                    -- id of the event this one reverses
    seq          bigint      NOT NULL DEFAULT nextval('sync_seq')
);

CREATE UNIQUE INDEX event_shop_seq_idx ON event (shop_id, seq);

-- Editable records, last write wins per field. id is a UUID made by the client
-- (no default). clock holds, per field, the time and device of the last write:
-- {"price": {"t": "...", "d": "..."}}. seq is renewed on every change.
CREATE TABLE thing (
    id          uuid        PRIMARY KEY,
    shop_id     uuid        NOT NULL REFERENCES shop (id),
    kind        text        NOT NULL,
    data        jsonb       NOT NULL,
    clock       jsonb       NOT NULL,
    deleted_at  timestamptz NULL,                     -- tombstone
    seq         bigint      NOT NULL DEFAULT nextval('sync_seq')
);

CREATE UNIQUE INDEX thing_shop_seq_idx ON thing (shop_id, seq);
