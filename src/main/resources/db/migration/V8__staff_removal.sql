-- V8: who removed a salesperson, so that owner can add them again (owner decision, 4 Dec 2026).
-- Removal deletes the membership, which records nothing. Removals made before this migration
-- have no row here, so their phone numbers stay in use.

-- One row while a salesperson is removed; deleted when they are added again. The owner is
-- whoever owns shop_id. removed_at equals device.revoked_at of the devices the removal blocked.
CREATE TABLE staff_removal (
    user_id     uuid        PRIMARY KEY REFERENCES app_user (id),
    shop_id     uuid        NOT NULL REFERENCES shop (id),
    removed_at  timestamptz NOT NULL
);
