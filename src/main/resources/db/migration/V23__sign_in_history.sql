-- V23: a sign-in history in auth_audit, so support can see what happened to an account.
--   SIGN_IN_OK         a sign-in with the right PIN (POST /v1/auth/login) that gave a session.
--   SIGN_IN_FAILED     a counted wrong PIN (login, change-pin, new-recovery-code).
--   RECOVERY_FAILED    a counted wrong recovery code (recover-owner-pin).
--   SIGN_IN_LOCKED     the 5th wrong try locked the account; written next to that try's own row.
--   PIN_CHANGED        the person changed their own PIN (change-pin).
--   PIN_RECOVERED      an owner set a new PIN with the recovery code (recover-owner-pin).
--   STAFF_PIN_RESET    an owner gave a salesperson a temp PIN; user_id is the salesperson.
--   SUPPORT_PIN_RESET  support gave an owner a temp PIN (the support reset command).
-- Never a PIN, a code, a token, a typed phone number or the caller's address. No row for an unknown
-- number, nor for a try made while the account is locked.
-- Kept 90 days (the first four) or 365 days (the PIN_ and _RESET kinds); see AuthAudit.deleteOld.

ALTER TABLE auth_audit DROP CONSTRAINT auth_audit_event_type_check;
ALTER TABLE auth_audit ADD CONSTRAINT auth_audit_event_type_check
    CHECK (event_type IN ('OWNER_NEW_RECOVERY_CODE', 'OWNER_RESTORE_PUSH',
                          'SIGN_IN_OK', 'SIGN_IN_FAILED', 'RECOVERY_FAILED', 'SIGN_IN_LOCKED',
                          'PIN_CHANGED', 'PIN_RECOVERED', 'STAFF_PIN_RESET', 'SUPPORT_PIN_RESET'));

-- For deleting old rows by kind and age.
CREATE INDEX auth_audit_type_at ON auth_audit (event_type, at);
