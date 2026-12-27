-- V25: price levels. A shop may sell the same item at more than one price.
--
-- A level and an item's price at a level are synced things like items and customers: kinds
-- priceLevel (data: name, isBase, sort, archivedAt, createdAt) and itemPrice (data: productId,
-- priceLevelId, pricePesewas). Every rule is checked on push (PriceLevels.java); the constraint and
-- the indexes below are the second line.
--
-- Every shop has exactly one base level, made here for the shops that exist and with the shop from
-- now on. Its price is the item's own price, and its name is null: the app shows its own word.
--
-- Sales are not touched: events are immutable, and a changed sale would refuse the phone's retry of
-- it. A sale or a line without a level was made at the base level.

-- Pushes to the existing shops wait outside (they are answered busy) until this is committed, so no
-- phone's pull cursor can pass the seq of its shop's new base level.
DO $$
BEGIN
    PERFORM 1 FROM shop ORDER BY id FOR NO KEY UPDATE;
END
$$;

-- The base level has no name and is never archived or deleted; every other level has a name.
ALTER TABLE thing ADD CONSTRAINT thing_price_level_check CHECK (
    kind <> 'priceLevel'
    OR CASE WHEN data @> '{"isBase": true}'
            THEN data->>'name' IS NULL AND data->>'archivedAt' IS NULL AND deleted_at IS NULL
            ELSE data->>'name' IS NOT NULL
       END);

CREATE UNIQUE INDEX thing_base_price_level_key ON thing (shop_id)
    WHERE kind = 'priceLevel' AND data @> '{"isBase": true}';

-- Also the expression PriceLevels.java compares names with.
CREATE UNIQUE INDEX thing_price_level_name_key ON thing (shop_id, lower(btrim(data->>'name')))
    WHERE kind = 'priceLevel' AND NOT data @> '{"isBase": true}' AND data->>'archivedAt' IS NULL
          AND deleted_at IS NULL;

-- One price per item and level.
CREATE UNIQUE INDEX thing_item_price_key ON thing (shop_id, (data->>'productId'), (data->>'priceLevelId'))
    WHERE kind = 'itemPrice' AND deleted_at IS NULL;

-- The id of a shop's base level: a name-based UUID (version 3 form) made from the shop's id. A shop
-- registered again after a wipe gets the same one, so the owner's restore push finds its base level.
CREATE FUNCTION base_price_level_id(shop uuid) RETURNS uuid
LANGUAGE sql IMMUTABLE AS $$
    SELECT overlay(overlay(h PLACING '3' FROM 13 FOR 1)
                   PLACING to_hex((('x' || substr(h, 17, 1))::bit(4)::int & 3) | 8) FROM 17 FOR 1)::uuid
    FROM (SELECT md5('storekeeper/base-price-level/' || shop::text) AS h) AS hashed
$$;

-- Makes the base level of a shop. The field clocks are the oldest valid time (2020-01-01) and no
-- device, so any change an owner ever made to the level wins over them.
CREATE FUNCTION create_base_price_level(new_shop uuid) RETURNS void
LANGUAGE sql AS $$
    INSERT INTO thing (id, shop_id, kind, data, field_clock, updated_at)
    SELECT base_price_level_id(s.id), s.id, 'priceLevel', d.data,
           (SELECT jsonb_object_agg(k, '{"t": 1577836800000, "d": "00000000-0000-0000-0000-000000000000"}'::jsonb)
            FROM jsonb_object_keys(d.data) AS k),
           timestamptz '2020-01-01 00:00:00+00'
    FROM shop AS s
    CROSS JOIN LATERAL (SELECT jsonb_build_object('name', NULL, 'isBase', true, 'sort', 0, 'archivedAt', NULL,
           'createdAt', floor(extract(epoch FROM s.created_at) * 1000)::bigint) AS data) AS d
    WHERE s.id = new_shop
$$;

DO $$
BEGIN
    PERFORM create_base_price_level(id) FROM shop ORDER BY id;
END
$$;
