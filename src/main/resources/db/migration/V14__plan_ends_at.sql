-- V14: an optional end date for an owner's plan. When set and in the past, the owner's effective
-- plan is free (read at each use; nothing is deleted). Null: the plan never ends. Only an
-- owner's value is read.
ALTER TABLE app_user ADD COLUMN plan_ends_at timestamptz NULL;
