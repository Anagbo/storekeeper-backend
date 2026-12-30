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

-- Four more capability names a plan may list, view_all_shops, view_changes, manage_viewers and
-- upload_stock: 31 names (Capability.java).
ALTER TABLE plans DROP CONSTRAINT plans_capabilities_check;
ALTER TABLE plans ADD CONSTRAINT plans_capabilities_check CHECK (
    capabilities = '"all"'::jsonb
    OR (jsonb_typeof(capabilities) = 'array' AND capabilities <@ '["sell", "take_debt_payment", "view_today",
        "view_today_spent", "view_owed", "manage_customers", "delete_records", "add_manual_debt",
        "correct_debts", "view_items", "edit_items", "set_costs", "receive_stock", "count_stock",
        "record_expenses", "view_suppliers", "view_reports", "view_profit", "manage_staff", "manage_shops",
        "change_shop_settings", "acknowledge_attention", "choose_palette", "choose_export_look",
        "invoices", "manage_price_levels", "change_sale_price_level", "view_all_shops", "view_changes",
        "manage_viewers", "upload_stock"]'::jsonb));

-- pilot and paid are "all" and have the four. free gets view_all_shops and upload_stock, not
-- view_changes and not manage_viewers. (The old CHECK let no plan name them before.)
UPDATE plans SET capabilities = capabilities || '["view_all_shops", "upload_stock"]'::jsonb
WHERE plan_id = 'free' AND jsonb_typeof(capabilities) = 'array';
