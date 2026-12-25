-- V22: one more capability name a plan may list, invoices (issue an invoice for a credit sale):
-- 25 names (Capability.java).
ALTER TABLE plans DROP CONSTRAINT plans_capabilities_check;
ALTER TABLE plans ADD CONSTRAINT plans_capabilities_check CHECK (
    capabilities = '"all"'::jsonb
    OR (jsonb_typeof(capabilities) = 'array' AND capabilities <@ '["sell", "take_debt_payment", "view_today",
        "view_today_spent", "view_owed", "manage_customers", "delete_records", "add_manual_debt",
        "correct_debts", "view_items", "edit_items", "set_costs", "receive_stock", "count_stock",
        "record_expenses", "view_suppliers", "view_reports", "view_profit", "manage_staff", "manage_shops",
        "change_shop_settings", "acknowledge_attention", "choose_palette", "choose_export_look",
        "invoices"]'::jsonb));

-- Every plan has it, free included (owner decision, 25 Dec 2026). pilot and paid are "all" and have it
-- already; a plan with a list (free) gets the name added and keeps the rest.
UPDATE plans SET capabilities = capabilities || '["invoices"]'::jsonb
WHERE jsonb_typeof(capabilities) = 'array' AND NOT capabilities @> '["invoices"]'::jsonb;
