-- V12: a seller taken off a phone's list is flagged, not deleted (owner decision, 5 Dec 2026), so
-- a sale they really made and the phone has not sent yet is still accepted. soldBy is accepted when
-- the person is or ever was on that phone's list in that shop (any removed_at), or is the actor.
-- A removed seller is not on the list the phone and the owner get, and has no seller PIN; added
-- again, the same row comes back with removed_at null and no PIN. Rows of a salesperson removed
-- from or moved out of the shop are flagged the same way.

ALTER TABLE device_sellers ADD COLUMN removed_at timestamptz NULL;
