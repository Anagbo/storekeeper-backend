-- V30: what a price or a cost was before it was changed, by whom and when, and which items and
-- customers were deleted or brought back (decision of 30 Dec 2026). The thing itself keeps only its
-- latest value. Written in the transaction of the push that changes the thing (ThingChanges.java).
-- Nothing is filled in for the time before this migration: the old values are gone. No call changes
-- or deletes a row.
--   price        an item's own selling price
--   cost         an item's cost; null: not set
--   level_price  an item's price at a price level; null: none there, so the item's own price counts
--   deleted      an item or a customer; restored: brought back. Neither has values
CREATE TABLE thing_change (
    -- The cursor. A push holds its shop's lock from before it takes one until it is committed, so within
    -- a shop a later number is never visible before an earlier one.
    n            bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    shop_id      uuid        NOT NULL REFERENCES shop (id),
    kind         text        NOT NULL CHECK (kind IN ('price', 'cost', 'level_price', 'deleted', 'restored')),
    thing_kind   text        NOT NULL CHECK (thing_kind IN ('item', 'customer')),
    -- For a level_price the item's id, not the id of the itemPrice record.
    thing_id     uuid        NOT NULL,
    -- The names as they were then. Null when there was none.
    thing_name   text        NULL,
    level_id     uuid        NULL,
    level_name   text        NULL,
    -- Pesewas, as in the records.
    old_value    bigint      NULL,
    new_value    bigint      NULL,
    -- The person signed in on the phone that sent it. No reference, as in viewer_event.
    by_id        uuid        NOT NULL,
    by_name      text        NOT NULL,
    -- The phone of their access token.
    device_id    uuid        NOT NULL,
    -- The time on the phone, at most two minutes ahead of the server, and the time it arrived.
    at           timestamptz NOT NULL,
    received_at  timestamptz NOT NULL,
    CHECK ((kind = 'level_price') = (level_id IS NOT NULL)),
    CHECK (CASE WHEN kind IN ('deleted', 'restored') THEN old_value IS NULL AND new_value IS NULL
                ELSE thing_kind = 'item' AND old_value IS DISTINCT FROM new_value END)
);

CREATE INDEX thing_change_shop_idx ON thing_change (shop_id, n);
