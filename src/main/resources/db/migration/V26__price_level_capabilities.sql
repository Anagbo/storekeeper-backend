-- V26: two more capability names a plan may list, manage_price_levels (add, rename and archive price
-- levels, set item prices per level) and change_sale_price_level (switch a sale's level by hand):
-- 27 names (Capability.java).
ALTER TABLE plans DROP CONSTRAINT plans_capabilities_check;
ALTER TABLE plans ADD CONSTRAINT plans_capabilities_check CHECK (
    capabilities = '"all"'::jsonb
    OR (jsonb_typeof(capabilities) = 'array' AND capabilities <@ '["sell", "take_debt_payment", "view_today",
        "view_today_spent", "view_owed", "manage_customers", "delete_records", "add_manual_debt",
        "correct_debts", "view_items", "edit_items", "set_costs", "receive_stock", "count_stock",
        "record_expenses", "view_suppliers", "view_reports", "view_profit", "manage_staff", "manage_shops",
        "change_shop_settings", "acknowledge_attention", "choose_palette", "choose_export_look",
        "invoices", "manage_price_levels", "change_sale_price_level"]'::jsonb));

-- Every plan has both, free included (owner decision, 27 Dec 2026). pilot and paid are "all" and have
-- them already; a plan with a list (free) gets the names added and keeps the rest.
UPDATE plans SET capabilities = capabilities || '["manage_price_levels", "change_sale_price_level"]'::jsonb
WHERE jsonb_typeof(capabilities) = 'array'
  AND NOT capabilities @> '["manage_price_levels"]'::jsonb;
