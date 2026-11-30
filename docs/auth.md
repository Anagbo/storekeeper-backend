# Sign-in: how it works, known risks, and support steps

Decided by the owner on 30 Nov 2026. Code: `com.storekeeper.api.auth`. Endpoints are under `/v1`;
errors are `{"error": "<code>"}`; times are epoch milliseconds.

## In short

- **Phone number plus a 6-digit PIN.** No SMS. The phone number is an identifier only.
- **Access token** (JWT, 15 minutes): claims `userId`, `role` (`owner` or `salesperson`), `shopIds`, `deviceId`.
- **Refresh token**: opaque, random (256 bits), stored as a SHA-256 hash, rotated on every use.
  Owner: 30 days idle, 180 days absolute. Salesperson: 14 days idle, 90 days absolute.
  Reusing a rotated token revokes every token of that sign-in (its family), with one exception
  for weak networks: the same device (`deviceId` in the refresh body) presenting it again within
  2 minutes of its rotation (`auth.refresh.grace`, `AUTH_REFRESH_GRACE`), while its replacement
  was never used, gets a fresh replacement; the unused one is revoked. Each use logs a
  "refresh grace used" warning.
  Every sign-in and refresh reads the memberships again, so `role` and `shopIds` are current.
- **PIN and recovery code** are hashed with PBKDF2-HMAC-SHA256, 600,000 iterations, a salt per hash.
- **Lockout**: 5 wrong PINs lock the user for 15 minutes; a right PIN resets the count.
  **Rate limits** (in the database): 60 attempts per IP and 10 per phone every 15 minutes,
  on login, register, change-pin, recover and new-recovery-code. Unknown phone, wrong PIN and locked user get the
  same `401 invalid_credentials`.
- **Devices** belong to the shop, not one person: a shared till phone is normal. The first sign-in
  on a device id registers it; every user who signs in on it is linked to it (`device_user`), and
  each user gets their own refresh token family there. An owner lists and revokes the devices on
  which a user of one of their shops signed in; the list shows only those users. Revoking a device
  ends the sessions of the owner's shops' users on it: no refresh at once, access tokens end within
  15 minutes. Users of other shops on the same device keep their sessions. Only when every user
  linked to the device belongs to the owner's shops is the device blocked too: then nobody can
  sign in again under that device id.
- **Shops** are made on the device (UUID v7). A push for a shop that was never registered is
  refused with `404 shop_not_registered`.

| Endpoint | Who | Notes |
|---|---|---|
| `POST /auth/register-shop` | anyone | creates user, shop, owner membership, device; returns tokens and the recovery code (`409 registration_failed` if the phone or shop exists) |
| `POST /auth/login` | anyone | `403 pin_change_required` when the PIN is a temp PIN |
| `POST /auth/change-pin` | anyone with the PIN | `{phone, pin, newPin, deviceId, deviceName}`; ends the user's other sessions |
| `POST /auth/recover-owner-pin` | owner with the code | `{phone, recoveryCode, newPin, deviceId, deviceName}`; returns tokens and a new code; works while the PIN is locked |
| `POST /auth/new-recovery-code` | signed-in owner (bearer) | `{pin}`, same lockout and rate limits as login; returns `{recoveryCode}` once and invalidates the old code |
| `POST /auth/refresh`, `POST /auth/logout` | refresh token | `{refreshToken, deviceId}` (`deviceId` for the grace window); logout ends that sign-in |
| `POST /shops` | owner | adds a shop; it appears in `shopIds` at the next refresh |
| `POST /shops/{shopId}/staff` | owner | `{name, phone, tempPin}` creates a salesperson |
| `POST /shops/{shopId}/staff/{userId}/reset-pin` | owner | `{tempPin}`; ends the salesperson's sessions |
| `GET /devices` | owner | devices with a user of the owner's shops: `{id, name, registeredAt, lastSeenAt, revokedAt, users: [{userId, userName, role, lastLoginAt}]}` |
| `POST /devices/{id}/revoke` | owner | ends the sessions of the owner's shops' users on it; returns `{endedSessionsFor: [userIds], deviceBlocked}`; `deviceBlocked` is `false` while a user of another shop is linked; `404` if no user of the owner's shops is on it |

## Risks for the pilot

1. **Phone numbers are not verified.** Anyone can register any number that is not taken yet.
   - Someone could register a merchant's number before the merchant does; the merchant then
     gets `registration_failed` and needs support (below).
   - `registration_failed` and `phone_in_use` tell the caller a number is already registered
     (the login error does not). Rate limits slow down anyone trying many numbers.
   - Fix later, when there is revenue: SMS or WhatsApp verification, or a call from support.
2. **A 6-digit PIN has a million values.** Online guessing is held back by the lockout and the
   rate limits. Someone who copies the database could try all PINs for one user in hours, despite
   PBKDF2. Protect database backups like the data itself.
3. **The recovery code is the only self-service way back for an owner.** It is shown once. A
   signed-in owner can make a new one with the PIN (`new-recovery-code`). If it is lost together
   with every signed-in device, only support can help. Every owner session response carries
   `needsRecoveryCode`; when it is `true` the app asks the owner to make a code.
4. **Flaky networks and token reuse.** If a refresh succeeds on the server but the answer never
   reaches the phone, the phone retries with the old token. Within the 2-minute grace window from
   the same device it gets a new token; later, or once the lost replacement was used, the whole
   sign-in ends and the user types the PIN again (the shop keeps selling offline). The client must
   send `deviceId` with every refresh. Watch the "refresh grace used" and "refresh token reused"
   warning counts during the pilot. A token copied off the phone and replayed within 2 minutes
   with the right device id gets the same grace; the window is kept short for that reason.
5. **Behind a proxy**, set `HTTP_PROXY_FORWARDING=true`, or all clients share one IP limit.
6. **Device ids are not secret** (mitigated: a revoke cannot affect another shop's users). Anyone
   who knows a device id (say, a former salesperson) can sign in on it with their own account.
   That links the device to their shop, so their owner sees it in the list and can revoke it, but
   that ends only their own shop's sessions on it; the device is not blocked while another shop's
   user is linked to it. Revocations are logged with the owner's id.

## Support: owner lost the recovery code and every signed-in device

There is no endpoint for this on purpose. Steps, done by two people where possible:

1. **Verify the person.** Call the phone number on the account from our own phone (do not call
   back a number they give). Ask for details only the owner knows: shop name and town, roughly when
   they registered, a recent sale amount or customer name that is on the server. Ask for a photo
   of an ID that matches the account name. If anything does not match, stop.
2. **Record the request** (date, who checked, what was checked) in the support log.
3. **Find the user**: `SELECT id, name, created_at, locked_until FROM app_user WHERE phone = '<number>';`
4. **Revoke what is left**, in one transaction:
   `UPDATE refresh_token SET revoked_at = now() WHERE user_id = '<id>' AND revoked_at IS NULL;`
   If a phone was lost or stolen, also revoke it (this ends everyone's sessions on it, staff too):
   `UPDATE device SET revoked_at = now() WHERE id = '<device id>' AND revoked_at IS NULL;`
   (the owner's devices: `SELECT device_id, last_login_at FROM device_user WHERE user_id = '<id>';`)
5. **Set a temp PIN**: generate the hash with the app's `SecretHash.hash("<6 digits>")` (from a
   one-off `jshell` with the app jar on the classpath), then
   `UPDATE app_user SET pin_hash = '<hash>', must_change_pin = true, failed_attempts = 0, locked_until = NULL WHERE id = '<id>';`
   and mark the old code used: `UPDATE recovery_code SET used_at = now() WHERE user_id = '<id>' AND used_at IS NULL;`
6. **Tell the owner the temp PIN by voice** on the account's phone number. They sign in, must
   choose a new PIN (`change-pin`), and then have no recovery code: the app sees
   `needsRecoveryCode: true` and prompts them. Finally, the owner makes a new recovery code after
   signing in (`new-recovery-code`) and keeps it safe.
7. Never write the temp PIN, the hash or the full phone number in the support log or a ticket.
