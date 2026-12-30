-- V28: which owner account a viewer belongs to ("Owner (view only)", decision of 30 Dec 2026).
-- The rows in membership, one for each shop of that owner, still give the access. The link says for
-- whom a shop added later must get a row too, whether the viewer sees costs and profit, and who
-- added and removed them.
--
-- One row for each time a viewer is added: removing one ends the row (removed_at), adding them again
-- makes a new one. Rows are never deleted. No viewer exists before this migration (no endpoint made
-- one), so there is nothing to fill in.
CREATE TABLE viewer_link (
    id           uuid        PRIMARY KEY,
    owner_id     uuid        NOT NULL,
    owner_role   text        NOT NULL DEFAULT 'owner' CHECK (owner_role = 'owner'),
    viewer_id    uuid        NOT NULL,
    viewer_role  text        NOT NULL DEFAULT 'viewer' CHECK (viewer_role = 'viewer'),
    sees_profit  boolean     NOT NULL DEFAULT true,
    added_at     timestamptz NOT NULL,
    added_by     uuid        NOT NULL REFERENCES app_user (id),
    removed_at   timestamptz NULL,
    removed_by   uuid        NULL REFERENCES app_user (id),
    FOREIGN KEY (owner_id, owner_role) REFERENCES app_user (id, role),
    FOREIGN KEY (viewer_id, viewer_role) REFERENCES app_user (id, role),
    CHECK ((removed_at IS NULL) = (removed_by IS NULL))
);

-- A viewer sees the shops of one owner at a time.
CREATE UNIQUE INDEX viewer_link_one_active_idx ON viewer_link (viewer_id) WHERE removed_at IS NULL;
CREATE INDEX viewer_link_viewer_idx ON viewer_link (viewer_id);
CREATE INDEX viewer_link_owner_idx ON viewer_link (owner_id);
