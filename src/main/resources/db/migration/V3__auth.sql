-- V3: sign-in, memberships, devices, refresh tokens and recovery codes.
-- See backend-and-sync-design.md sections 11 and 13, target-data-model.md section 11.
-- V1 and V2 are never edited; this adjusts their tables.
--
-- SECRETS: pin_hash and code_hash are PBKDF2-HMAC-SHA256 with a per-row salt;
-- token_hash is SHA-256 of a 256-bit random token. No secret is stored in clear.

-- Shops are made on the device; registration fills the name and country.
ALTER TABLE shop ADD COLUMN country text NULL;      -- ISO 3166-1 alpha-2, e.g. GH

-- app_user: one row per person (owner or salesperson), across shops.
-- The phone is an identifier, not verified (no SMS in v1).
ALTER TABLE app_user DROP COLUMN shop_id;            -- membership replaces it
ALTER TABLE app_user ADD COLUMN name text NOT NULL DEFAULT '';
ALTER TABLE app_user ADD COLUMN disabled_at timestamptz NULL;
ALTER TABLE app_user ADD COLUMN failed_attempts integer NOT NULL DEFAULT 0;
ALTER TABLE app_user ADD COLUMN locked_until timestamptz NULL;
ALTER TABLE app_user ADD COLUMN must_change_pin boolean NOT NULL DEFAULT false;  -- temp PIN set by the owner
ALTER TABLE app_user ADD CONSTRAINT app_user_phone_key UNIQUE (phone);

-- Who may use which shop, and as what. Read again on every sign-in and refresh.
CREATE TABLE membership (
    user_id      uuid        NOT NULL REFERENCES app_user (id),
    shop_id      uuid        NOT NULL REFERENCES shop (id),
    role         text        NOT NULL CHECK (role IN ('owner', 'salesperson')),
    permissions  jsonb       NOT NULL DEFAULT '[]'::jsonb,   -- e.g. ["stock.add", "stock.count"]
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, shop_id)
);

CREATE INDEX membership_shop_idx ON membership (shop_id);

-- device: registered by the first sign-in on it (the client makes the id).
-- shop_id is set for a salesperson device (one shop) and null for an owner's.
ALTER TABLE device ALTER COLUMN shop_id DROP NOT NULL;
ALTER TABLE device ADD COLUMN user_id uuid NOT NULL REFERENCES app_user (id);

CREATE INDEX device_user_idx ON device (user_id);

-- Opaque refresh tokens, rotated on every use. family_id ties every rotation of one
-- sign-in together, so reusing a rotated token revokes the whole family.
CREATE TABLE refresh_token (
    id                   uuid        PRIMARY KEY,
    user_id              uuid        NOT NULL REFERENCES app_user (id),
    device_id            uuid        NOT NULL REFERENCES device (id),
    family_id            uuid        NOT NULL,
    token_hash           text        NOT NULL UNIQUE,
    created_at           timestamptz NOT NULL,
    expires_at           timestamptz NOT NULL,   -- sliding (idle) limit
    absolute_expires_at  timestamptz NOT NULL,   -- cap for the family, never extended
    rotated_at           timestamptz NULL,
    revoked_at           timestamptz NULL
);

CREATE INDEX refresh_token_family_idx ON refresh_token (family_id);
CREATE INDEX refresh_token_user_idx ON refresh_token (user_id);
CREATE INDEX refresh_token_device_idx ON refresh_token (device_id);

-- One-time owner recovery codes. At most one unused code per user.
CREATE TABLE recovery_code (
    user_id     uuid        NOT NULL REFERENCES app_user (id),
    code_hash   text        NOT NULL,
    created_at  timestamptz NOT NULL,
    used_at     timestamptz NULL
);

CREATE UNIQUE INDEX recovery_code_unused_idx ON recovery_code (user_id) WHERE used_at IS NULL;
