-- V2: align event and thing with the sync contract (target-data-model.md).
-- V1 is never edited; this only adds what V1 lacks.
--
-- event: adds actor_id (who did it). Drops the device foreign key: devices are
--   registered in a later step, and one owner device can push for several shops,
--   so device.shop_id (single) cannot hold it. device_id stays NOT NULL.
-- thing: renames clock to field_clock, adds updated_at (device time of the last
--   change, the latest t in field_clock).
-- Event types and thing kinds are checked in the app (SyncTypes), one list only.

ALTER TABLE event ADD COLUMN actor_id uuid NOT NULL;
ALTER TABLE event DROP CONSTRAINT event_device_id_fkey;

ALTER TABLE thing RENAME COLUMN clock TO field_clock;
ALTER TABLE thing ADD COLUMN updated_at timestamptz NOT NULL;
