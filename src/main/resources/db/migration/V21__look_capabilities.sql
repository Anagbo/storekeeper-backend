-- V21: two more capability names a plan may list, choose_palette (the app's colour look) and
-- choose_export_look (the look of exported reports): 24 names (Capability.java).
-- No plan row changes: pilot and paid are "all" and so allow both; free keeps its list and has neither.
ALTER TABLE plans DROP CONSTRAINT plans_capabilities_check;
ALTER TABLE plans ADD CONSTRAINT plans_capabilities_check CHECK (
    capabilities = '"all"'::jsonb
    OR (jsonb_typeof(capabilities) = 'array' AND capabilities <@ '["sell", "take_debt_payment", "view_today",
        "view_today_spent", "view_owed", "manage_customers", "delete_records", "add_manual_debt",
        "correct_debts", "view_items", "edit_items", "set_costs", "receive_stock", "count_stock",
        "record_expenses", "view_suppliers", "view_reports", "view_profit", "manage_staff", "manage_shops",
        "change_shop_settings", "acknowledge_attention", "choose_palette", "choose_export_look"]'::jsonb));
