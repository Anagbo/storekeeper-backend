-- V19: each phone of a shop has a letter for its receipt numbers (rules_global.receipt_identity):
-- A to Z, then two letters AA, AB ... AZ, BA ... ZZ, so at most 702 phones per shop. The server
-- gives it at the phone's first sign-in for the shop, so two phones of one shop never share a
-- letter, even while both are offline.
-- Rows are never deleted: a removed phone keeps its letter and no other phone gets it.
CREATE TABLE phone_letter (
    shop_id     uuid        NOT NULL REFERENCES shop (id),
    device_id   uuid        NOT NULL REFERENCES device (id),
    letter      text        NOT NULL CHECK (letter ~ '^[A-Z]{1,2}$'),
    assigned_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (shop_id, device_id),
    CONSTRAINT phone_letter_shop_letter_key UNIQUE (shop_id, letter)
);

-- A shop that exists already: the owner's most recently signed-in phone that is not blocked
-- gets A, so the owner's phone is A there too. Every other phone gets the next free letter at
-- its next sign-in or refresh.
INSERT INTO phone_letter (shop_id, device_id, letter)
SELECT DISTINCT ON (m.shop_id) m.shop_id, du.device_id, 'A'
FROM membership m
JOIN device_user du ON du.user_id = m.user_id
JOIN device d ON d.id = du.device_id
WHERE m.role = 'owner' AND d.revoked_at IS NULL
ORDER BY m.shop_id, du.last_login_at DESC, du.device_id;
