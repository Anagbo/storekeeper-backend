-- V11: soldBy on sale-type records (owner decision, 5 Dec 2026). On a shared phone the record is
-- stamped with the seller chosen on the phone, next to actor_id (which stays the signed-in
-- account). Null when absent: the signed-in account sold. Only on transaction sale,
-- installment_sale, installment_addon and income, and on payment. Checked in the app
-- (PushRecords, SyncService). Events stay immutable.

ALTER TABLE event ADD COLUMN sold_by uuid NULL;
