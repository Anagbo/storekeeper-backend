-- V20: each shop has a 4-character code for its receipt numbers ("{code}-{letter}-{number}",
-- rules_global.receipt_identity), given by the server and unique across all shops, so two shops
-- never print the same receipt number. Alphabet: A to Z without I and O, digits 2 to 9.
-- Server-owned: it is a column of the shop row, never part of the synced shop record.
-- Nullable and no backfill: a shop without a code gets one at its next session reply
-- (ShopCodes.ensure), and once given it never changes.
ALTER TABLE shop ADD COLUMN code text NULL
    CONSTRAINT shop_code_check CHECK (code ~ '^[A-HJ-NP-Z2-9]{4}$');

-- Unique where set; any number of shops may still have none.
CREATE UNIQUE INDEX shop_code_key ON shop (code);
