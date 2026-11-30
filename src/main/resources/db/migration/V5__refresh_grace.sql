-- V5: grace window for refresh tokens on weak networks.
-- replaced_by points from a rotated token to the token that replaced it. A rotated
-- token presented again shortly after, from the same device, while its replacement
-- was never used, gets a fresh replacement instead of revoking the family.

ALTER TABLE refresh_token ADD COLUMN replaced_by uuid NULL;
