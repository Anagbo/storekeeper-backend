-- V27: a third role, viewer (the app says "Owner (view only)"; decision of 30 Dec 2026). A viewer sees
-- the shops of an account and changes nothing; the server refuses every change (ViewOnlyFilter).
--
-- No existing row changes. An account still has one role (V7). A viewer may have a membership in many
-- shops, like an owner: membership_one_shop_per_salesperson_idx is for salespersons only and stays.
-- device_sellers still takes salespersons only, so a viewer is never a seller on a shared phone.

ALTER TABLE app_user DROP CONSTRAINT app_user_role_check;
ALTER TABLE app_user ADD CONSTRAINT app_user_role_check CHECK (role IN ('owner', 'salesperson', 'viewer'));

ALTER TABLE membership DROP CONSTRAINT membership_role_check;
ALTER TABLE membership ADD CONSTRAINT membership_role_check CHECK (role IN ('owner', 'salesperson', 'viewer'));
