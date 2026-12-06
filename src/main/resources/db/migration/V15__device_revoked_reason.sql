-- V15: why a device is blocked (owner decision, 6 Dec 2026, option C).
--   staff_removed  removing the salesperson blocked it; adding them back unblocks it.
--   owner_removed  the owner removed the phone; it stays blocked and leaves the devices list.
--   NULL           a plain block (POST /v1/devices/{id}/revoke), or not blocked.

ALTER TABLE device ADD COLUMN revoked_reason text NULL
    CHECK (revoked_reason IN ('staff_removed', 'owner_removed'));

ALTER TABLE device ADD CONSTRAINT device_revoked_reason_needs_revoked_at
    CHECK (revoked_reason IS NULL OR revoked_at IS NOT NULL);

-- A device blocked at the very time a linked user was removed (V8 keeps that time) was blocked by
-- that removal. Every other block made so far was a plain one.
UPDATE device d SET revoked_reason = 'staff_removed'
WHERE d.revoked_at IS NOT NULL
  AND EXISTS (SELECT 1 FROM device_user du JOIN staff_removal r ON r.user_id = du.user_id
              WHERE du.device_id = d.id AND r.removed_at = d.revoked_at);
