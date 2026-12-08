-- V17: the owner's restore push (POST /v1/sync/push with "restore": true) writes one auth_audit row per call.
--   OWNER_RESTORE_PUSH  the owner of the shop pushed their phone's records back after a server wipe.
-- The row holds counts only (records received, accepted and refused), never a record's contents.
-- The counts are null on every other event type.

ALTER TABLE auth_audit DROP CONSTRAINT auth_audit_event_type_check;
ALTER TABLE auth_audit ADD CONSTRAINT auth_audit_event_type_check
    CHECK (event_type IN ('OWNER_NEW_RECOVERY_CODE', 'OWNER_RESTORE_PUSH'));

ALTER TABLE auth_audit ADD COLUMN received_count integer NULL CHECK (received_count >= 0);
ALTER TABLE auth_audit ADD COLUMN accepted_count integer NULL CHECK (accepted_count >= 0);
ALTER TABLE auth_audit ADD COLUMN refused_count  integer NULL CHECK (refused_count >= 0);
