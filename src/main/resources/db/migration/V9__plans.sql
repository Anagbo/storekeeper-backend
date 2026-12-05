-- V9: plans and limits (owner decision, 5 Dec 2026). A plan is data: what it allows and its
-- limits live here, not in code. Effective capabilities = role capabilities AND plan
-- capabilities; sell and take_debt_payment are never removed (enforced in code).
-- See contract/README.md "Capabilities and plans".

CREATE TABLE plans (
    plan_id       text  PRIMARY KEY,
    -- "all", or an array of capability names (Capability.java).
    capabilities  jsonb NOT NULL CHECK (
        capabilities = '"all"'::jsonb
        OR (jsonb_typeof(capabilities) = 'array' AND capabilities <@ '["sell", "take_debt_payment", "view_today",
            "view_today_spent", "view_owed", "manage_customers", "delete_records", "add_manual_debt",
            "correct_debts", "view_items", "edit_items", "set_costs", "receive_stock", "count_stock",
            "record_expenses", "view_suppliers", "view_reports", "view_profit", "manage_staff", "manage_shops",
            "change_shop_settings", "acknowledge_attention"]'::jsonb)),
    -- Only the limits that are set; a missing limit is no limit. Whole numbers, 0 or more.
    -- max_salespersons and max_shops are enforced; history_days, max_items and max_customers
    -- are reserved names only.
    limits        jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (
        jsonb_typeof(limits) = 'object'
        AND limits - ARRAY['max_salespersons', 'max_shops', 'history_days', 'max_items', 'max_customers'] = '{}'::jsonb
        AND NOT jsonb_path_exists(limits, '$.* ? (@.type() != "number" || @ < 0 || @.floor() != @)')),
    note          text  NULL
);

INSERT INTO plans (plan_id, capabilities, limits, note) VALUES
    ('pilot', '"all"', '{}', 'Everything on, no limits: behaviour before plans.'),
    ('free',  '"all"', '{}', 'TODO owner decision: capabilities and limits. Same as pilot for now. A lapsed plan falls back to it.'),
    ('paid',  '"all"', '{}', 'TODO owner decision: capabilities and limits. Same as pilot for now.');

-- One plan per OWNER account, covering all their shops and salespersons. Only an owner's value
-- is read: a salesperson's plan is the plan of the owner of their shop. Existing accounts get pilot.
ALTER TABLE app_user ADD COLUMN plan_id text NOT NULL DEFAULT 'pilot' REFERENCES plans (plan_id);
