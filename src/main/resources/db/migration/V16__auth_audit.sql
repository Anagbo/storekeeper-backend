-- V16: an audit trail of sensitive account changes, written in the same transaction as the change.
-- Never a PIN, a recovery code or a token: only who, where, what and when.
--   OWNER_NEW_RECOVERY_CODE  a signed-in owner made a new recovery code (POST /v1/auth/new-recovery-code).
-- shop_id is the owner's first shop (an owner's recovery code is per account, not per shop);
-- device_id is the device of the access token, kept without a reference so the row outlives the device.

CREATE TABLE auth_audit (
    id          uuid        PRIMARY KEY,
    shop_id     uuid        NULL REFERENCES shop (id),
    user_id     uuid        NOT NULL REFERENCES app_user (id),
    device_id   uuid        NULL,
    event_type  text        NOT NULL CHECK (event_type IN ('OWNER_NEW_RECOVERY_CODE')),
    at          timestamptz NOT NULL
);

CREATE INDEX auth_audit_user_at ON auth_audit (user_id, at);
