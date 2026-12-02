-- V7: an account is an owner or a salesperson, never both, and a salesperson belongs to
-- one shop (owner decision, 2 Dec 2026). Fails if existing rows break either rule, so
-- nothing is dropped silently.

-- The account's one role. The foreign key below makes every membership carry the same one.
ALTER TABLE app_user ADD COLUMN role text NULL CHECK (role IN ('owner', 'salesperson'));

-- A user with no membership cannot sign in; the value only fills the column.
UPDATE app_user u SET role = COALESCE(
    (SELECT min(m.role) FROM membership m WHERE m.user_id = u.id), 'salesperson');

ALTER TABLE app_user ALTER COLUMN role SET NOT NULL;
ALTER TABLE app_user ADD CONSTRAINT app_user_id_role_key UNIQUE (id, role);

ALTER TABLE membership ADD CONSTRAINT membership_account_role_fkey
    FOREIGN KEY (user_id, role) REFERENCES app_user (id, role);

-- A salesperson has at most one shop. (None once the owner has removed them.)
CREATE UNIQUE INDEX membership_one_shop_per_salesperson_idx ON membership (user_id) WHERE role = 'salesperson';
