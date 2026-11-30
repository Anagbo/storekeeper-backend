-- V6: a device belongs to the shop, not to one person. A shared till phone is normal,
-- so several users may sign in on one device. device_user records who signed in on
-- which device; refresh token families stay per user and device.

CREATE TABLE device_user (
    device_id      uuid        NOT NULL REFERENCES device (id),
    user_id        uuid        NOT NULL REFERENCES app_user (id),
    last_login_at  timestamptz NOT NULL,
    PRIMARY KEY (device_id, user_id)
);

INSERT INTO device_user (device_id, user_id, last_login_at)
SELECT id, user_id, COALESCE(last_seen_at, registered_at) FROM device;

-- Drops device_user_idx (on device.user_id) with the column.
ALTER TABLE device DROP COLUMN user_id;
ALTER TABLE device DROP COLUMN shop_id;

CREATE INDEX device_user_user_idx ON device_user (user_id);
