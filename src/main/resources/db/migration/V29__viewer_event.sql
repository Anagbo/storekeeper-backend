-- V29: what was done with a viewer, by whom and when, for the viewer and the owner to read
-- (decision of 30 Dec 2026: nothing happens to a viewer in silence). Written in the same transaction
-- as the act. No call changes or deletes a row.
--   added          a new viewer; added_again: one the same owner had removed
--   profit_on      the owner let them see costs and profit; profit_off: no longer, or not from the start
--   pin_reset      the owner gave them a new temp PIN
--   phone_blocked  the owner blocked a phone they are signed in on; phone_removed: removed it for good
--   removed        the owner took them off the account
CREATE TABLE viewer_event (
    id           uuid        PRIMARY KEY,
    -- The order they were written in: two of one call have the same time.
    seq          bigint      GENERATED ALWAYS AS IDENTITY,
    link_id      uuid        NOT NULL REFERENCES viewer_link (id),
    kind         text        NOT NULL CHECK (kind IN ('added', 'added_again', 'profit_on', 'profit_off',
                                                      'pin_reset', 'phone_blocked', 'phone_removed', 'removed')),
    -- The names as they were then: an account gets a new name when it is added again.
    viewer_name  text        NOT NULL,
    -- No reference: blocking a phone holds the phone's row, and must not wait here for the account's
    -- row that a sign-in holds while it waits for the phone.
    by_id        uuid        NOT NULL,
    by_name      text        NOT NULL,
    at           timestamptz NOT NULL
);

CREATE INDEX viewer_event_link_idx ON viewer_event (link_id, seq);

-- Who blocked a phone, so a viewer can be told. Null for a phone that is not blocked and for a block
-- made before this migration. No reference, for the reason above.
ALTER TABLE device ADD COLUMN revoked_by uuid NULL;
