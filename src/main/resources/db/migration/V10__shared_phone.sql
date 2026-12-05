-- V10: shared phone (owner decision, 5 Dec 2026). By default one phone is one person. The owner
-- may switch a phone to "several people sell on this phone", per phone AND per shop: the phone
-- stays signed in as one salesperson of the shop, and the people who sell on it are chosen from
-- a seller list. Since V6 a device has no shop, so the setting is keyed by (device, shop).
-- See contract/README.md "Shared phone".

-- One row once the owner has touched the setting for this phone in this shop. No row = not shared.
-- Switching shared off keeps the sellers; the phone just stops asking.
CREATE TABLE device_shop (
    device_id   uuid        NOT NULL REFERENCES device (id),
    shop_id     uuid        NOT NULL REFERENCES shop (id),
    shared      boolean     NOT NULL DEFAULT false,
    updated_at  timestamptz NOT NULL,
    PRIMARY KEY (device_id, shop_id)
);

CREATE INDEX device_shop_shop_idx ON device_shop (shop_id);

-- The seller list of one phone in one shop. No row = not a seller. A seller is a salesperson
-- account (the foreign key on (seller_user_id, seller_role)); that they belong to this shop is
-- checked when they are added and again on every read (a removed or moved salesperson drops out).
--
-- SECRETS: salt and hash are the 4-digit seller PIN as PBKDF2-HMAC-SHA256, 20000 iterations,
-- 16-byte salt, 32-byte hash, standard base64. Both null until the owner sets a first PIN. The
-- phone checks the PIN itself (offline), so the hash is sent to it: a convenience lock, not
-- account security. pin_version goes up on every accepted PIN write; updated_at decides which
-- write wins (the server's time for the owner, the phone's for a change on the phone).
CREATE TABLE device_sellers (
    device_id       uuid        NOT NULL,
    shop_id         uuid        NOT NULL,
    seller_user_id  uuid        NOT NULL,
    seller_role     text        NOT NULL DEFAULT 'salesperson' CHECK (seller_role = 'salesperson'),
    salt            text        NULL,
    hash            text        NULL,
    pin_version     integer     NOT NULL DEFAULT 0,
    updated_at      timestamptz NOT NULL,
    PRIMARY KEY (device_id, shop_id, seller_user_id),
    FOREIGN KEY (device_id, shop_id) REFERENCES device_shop (device_id, shop_id),
    FOREIGN KEY (seller_user_id, seller_role) REFERENCES app_user (id, role),
    CHECK ((salt IS NULL) = (hash IS NULL))
);

CREATE INDEX device_sellers_user_idx ON device_sellers (seller_user_id);
