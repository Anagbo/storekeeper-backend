-- V13: the values of the free plan (owner decision, 6 Dec 2026). Plans are data: nothing here is
-- read by code except through the plans table.
--
-- free: every capability except view_reports, view_profit and set_costs; one salesperson and one
-- shop (counted across all the owner's shops). Nobody is on it until a plan ends or is set by hand.
-- pilot stays everything on with no limits; paid stays a placeholder equal to pilot.
UPDATE plans SET
    capabilities = '["sell", "take_debt_payment", "view_today", "view_today_spent", "view_owed", "manage_customers",
        "delete_records", "add_manual_debt", "correct_debts", "view_items", "edit_items", "receive_stock",
        "count_stock", "record_expenses", "view_suppliers", "manage_staff", "manage_shops", "change_shop_settings",
        "acknowledge_attention"]'::jsonb,
    limits = '{"max_salespersons": 1, "max_shops": 1}'::jsonb,
    note = 'Free: no view_reports, view_profit or set_costs; one salesperson, one shop. A lapsed plan falls back to it.'
WHERE plan_id = 'free';
