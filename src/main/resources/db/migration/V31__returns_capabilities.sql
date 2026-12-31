-- V31: two more capability names a plan may list, record_returns and undo_returns: 33 names
-- (Capability.java). No new table: a return is an event.
--
-- One existing row changes: the free plan gets both names. pilot and paid are "all" and have them.
-- (The old CHECK let no plan name them before.)

ALTER TABLE plans DROP CONSTRAINT plans_capabilities_check;
ALTER TABLE plans ADD CONSTRAINT plans_capabilities_check CHECK (
    capabilities = '"all"'::jsonb
    OR (jsonb_typeof(capabilities) = 'array' AND capabilities <@ '["sell", "take_debt_payment", "view_today",
        "view_today_spent", "view_owed", "manage_customers", "delete_records", "add_manual_debt",
        "correct_debts", "view_items", "edit_items", "set_costs", "receive_stock", "count_stock",
        "record_expenses", "view_suppliers", "view_reports", "view_profit", "manage_staff", "manage_shops",
        "change_shop_settings", "acknowledge_attention", "choose_palette", "choose_export_look",
        "invoices", "manage_price_levels", "change_sale_price_level", "view_all_shops", "view_changes",
        "manage_viewers", "upload_stock", "record_returns", "undo_returns"]'::jsonb));

UPDATE plans SET capabilities = capabilities || '["record_returns", "undo_returns"]'::jsonb
WHERE plan_id = 'free' AND jsonb_typeof(capabilities) = 'array';
