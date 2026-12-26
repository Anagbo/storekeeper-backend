-- V24: a temp PIN given by support (the support reset command) stops working after 24 hours.
-- Null for every other PIN, a salesperson's temp PIN included: those do not expire.
-- An expired temp PIN is answered like any wrong PIN (401 invalid_credentials).

ALTER TABLE app_user ADD COLUMN temp_pin_expires_at timestamptz NULL;
