# Sign-in: how it works, known risks, and support steps

Decided by the owner on 30 Nov 2026. Code: `com.storekeeper.api.auth`. Endpoints are under `/v1`;
errors are `{"error": "<code>"}`; times are epoch milliseconds.

## In short

- **Phone number plus a 6-digit PIN.** No SMS. The phone number is an identifier only.
- **Access token** (JWT, 15 minutes): claims `userId`, `role` (`owner`, `salesperson` or `viewer`), `shopIds`, `deviceId`.
- **Viewer** ("Owner (view only)" in the app): sees the owner's shops and changes nothing. Any request
  with their token that is not a read is `403 view_only` (`ViewOnly`, one filter for every endpoint;
  push checks again), except the sign-in calls about their own account. The owner adds and removes
  them (`Viewers`, at most 5), decides whether they see costs and profit, and everything done with
  them is kept in `viewer_event`. Rules in `contract/README.md`, "Owner (view only)".
  Their access is their `membership` rows, one for every shop of the owner; whose viewer they are and
  the switch are in `viewer_link`, a row per adding, ended and never deleted by a removal.
  Whatever changes a viewer, and adding a shop, locks the owner's `app_user` row, then the viewer's,
  then the `device` row; keep that order. `viewer_event.by_id` and `device.revoked_by` have no
  foreign key to `app_user` for the same reason.
- **Refresh token**: opaque, random (256 bits), stored as a SHA-256 hash, rotated on every use.
  Owner and viewer: 30 days idle, 180 days absolute. Salesperson: 14 days idle, 90 days absolute.
  Reusing a rotated token revokes every token of that sign-in (its family), with one exception
  for weak networks: the same device (`deviceId` in the refresh body) presenting it again within
  2 minutes of its rotation (`auth.refresh.grace`, `AUTH_REFRESH_GRACE`), while its replacement
  was never used, gets a fresh replacement; the unused one is revoked. Each use logs one
  `refresh_grace_used shop=… device=…` warning (no token) and adds 1 to the Micrometer counter
  `refresh_grace_used`.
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
  15 minutes (at once for sync if the device is blocked). Users of other shops on the same device keep their sessions. Only when every user
  linked to the device belongs to the owner's shops is the device blocked too: then nobody can
  sign in again under that device id.
- **Shops** are made on the device (UUID v7). A push for a shop that was never registered is
  refused with `404 shop_not_registered`.

| Endpoint | Who | Notes |
|---|---|---|
| `POST /auth/register-shop` | anyone | creates user, shop, owner membership, device; returns tokens and the recovery code (`409 registration_failed` if the phone or shop exists) |
| `POST /auth/login` | anyone | `403 pin_change_required` when the PIN is a temp PIN |
| `POST /auth/change-pin` | anyone with the PIN | `{phone, pin, newPin, deviceId, deviceName}`; ends the user's other sessions |
| `POST /auth/recover-owner-pin` | owner or viewer with their own code | `{phone, recoveryCode, newPin, deviceId, deviceName, knownRoles}`; returns tokens and a new code; works while the PIN is locked |
| `POST /auth/new-recovery-code` | signed-in owner or viewer (bearer) | `{pin}`, same lockout and rate limits as login; returns `{recoveryCode}` once and invalidates the old code |
| `POST /auth/refresh`, `POST /auth/logout` | refresh token | `{refreshToken, deviceId}` (`deviceId` for the grace window); logout ends that sign-in |
| `POST /shops` | owner | adds a shop; returns an access token that already covers it |
| `POST /shops/{shopId}/staff` | owner | `{name, phone, tempPin}` creates a salesperson, or adds again one this owner removed |
| `POST /shops/{shopId}/staff/{userId}/reset-pin` | owner | `{tempPin}`; ends the salesperson's sessions |
| `GET /shops/{shopId}/staff` | owner | the shop's people, owner first: `{userId, name, phone, role, devices: [{id, name, lastSeenAt, revokedAt}]}` |
| `GET /shops/{shopId}/people` | owner or viewer of the shop | a name for every person a record of the shop can name, removed ones too: `{id, name, role, removed}` |
| `POST /shops/{shopId}/staff/{userId}/remove` | owner | no body; ends the salesperson's access at once, keeps their records |
| `POST /shops/{shopId}/staff/{userId}/move` | owner | `{toShopId}`, another shop of the same owner |
| `POST /viewers` | owner, `manage_viewers` | `{name, phone, tempPin, seesProfit}` adds a viewer of all the owner's shops, or adds again one this owner removed; `201 {userId}` |
| `GET /viewers` | owner, `manage_viewers` | the viewers there are now: `{id, name, phone, seesProfit, addedAt, lastSeenAt}` |
| `POST /viewers/{id}/sees-profit` | owner, `manage_viewers` | `{seesProfit}`; pull reads it at every call |
| `POST /viewers/{id}/reset-pin` | owner, `manage_viewers` | `{tempPin}`; ends the viewer's sessions |
| `POST /viewers/{id}/remove` | owner, any plan | no body; ends the viewer's access and sessions at once |
| `GET /viewer-events` | viewer: their own; owner: those of their viewers; any plan | `{id, viewerId, viewerName, kind, byName, at}`, newest first, the last 200 |
| `GET /shops/{shopId}/changes?after=&limit=` | owner or viewer of the shop, `view_changes` | who changed which price or cost and when, oldest first: `{changes, next, hasMore}`; no `cost` rows for a viewer whose switch is off (contract/README.md, "Price and cost changes") |
| `GET /devices` | owner | devices with a user of the owner's shops: `{id, name, registeredAt, lastSeenAt, revokedAt, signedInUserId, users: [{userId, userName, role, lastLoginAt}]}` |
| `POST /devices/{id}/revoke` | owner | ends the sessions of the owner's shops' users on it; returns `{endedSessionsFor: [userIds], deviceBlocked}`; `deviceBlocked` is `false` while a user of another shop is linked; `404` if no user of the owner's shops is on it |
| `POST /devices/{id}/remove` | owner, any plan | no body, `204`; revoke plus: blocked for good (`owner_removed`), off `GET /devices`, not shared, sellers flagged; idempotent; `409 device_in_other_shops` when someone outside the owner's shops is on it |
| `GET /shops/{shopId}/devices/{deviceId}/sellers` | owner, `manage_staff` | shared phone: `{deviceId, shopId, shared, sellers: [{userId, name, pinSet}]}`, never a hash |
| `POST /shops/{shopId}/devices/{deviceId}/shared` | owner; `manage_staff` to switch on, any plan to switch off | `{shared}`; off keeps the sellers |
| `POST /shops/{shopId}/devices/{deviceId}/sellers` | owner, `manage_staff` | `{userId}`, a salesperson of the shop |
| `POST /shops/{shopId}/devices/{deviceId}/sellers/{userId}/remove` | owner, any plan | no body; flags the seller as removed |
| `POST /shops/{shopId}/devices/{deviceId}/sellers/{userId}/pin` | owner, `manage_staff` | `{pin}`, 4 digits; set or reset the seller PIN |
| `GET /device/sellers?shopId=` | the phone itself (bearer) | its setting, the PIN hashing parameters and, while shared, its sellers with salt and hash |
| `POST /device/sellers/{userId}/pin` | the phone itself (bearer) | `{shopId, baseVersion, salt, hash}`: a PIN the seller changed on the phone; refused with `pin_version_conflict` unless `baseVersion` is the stored `pinVersion` |

## Request and response shapes

Taken from the code (`AuthApi`, `AuthResource`, `OwnerResource`, `AuthService`, `RateLimiter`,
`VersionResource`). Examples of every body are in `contract/auth/` and `AuthContractTest` checks
the server against them. All bodies are JSON (`Content-Type: application/json`). Ids are UUID
strings, times are epoch ms (JSON integers), PINs are strings of exactly 6 digits. Unknown request
fields are ignored. "Bearer" means `Authorization: Bearer <accessToken>`.

### Error bodies

Every error, from every endpoint (sync included), has the body `{"error": "<code>"}`. Status and
code go together as in the table below; nothing in an error body echoes the token or the request.
`error` is always a string. A missing body is `400 invalid_body`. A field that is missing, empty or
malformed is `400 invalid_<field>` (the field name as in the request, e.g. `invalid_newPin`). A
request that is not JSON at all gets the framework's 400, which is not part of this contract.

Codes the client must handle:

| Code | Status | Meaning |
|---|---|---|
| `invalid_<field>` | 400 | that field is missing or not valid |
| `invalid_credentials` | 401 | unknown phone, wrong PIN or recovery code, **locked** user, disabled user, or a user with no shop whom no owner removed. Locked and wrong PIN are the same answer on purpose |
| `invalid_refresh` | 401 | refresh token unknown, expired, revoked, **reused** after rotation (the whole sign-in ends), or user disabled, when none of the access reasons below applies. The client signs in again with the PIN |
| `pin_change_required` | 403 | the PIN is a temp PIN: call `change-pin`. From login the body adds `role` (`owner`, `salesperson` or `viewer`, as in the Session) and nothing else; only after a correct PIN, so a wrong or expired PIN and a locked user stay `invalid_credentials` with no role. From new-recovery-code there is no `role` |
| `app_update_required` | 403 | login, change-pin, recover-owner-pin: the person is a viewer and `knownRoles` does not hold `viewer`. Only after a correct PIN or recovery code, and before `pin_change_required`. Nothing changed: no session, no wrong try counted, the code not used up. Tell the person to update the app |
| `view_only` | 403 | a viewer's token on anything but a read, whatever the endpoint (open are login, change-pin, refresh, logout, recover-owner-pin and new-recovery-code); also on `GET /v1/device/sellers`. Nothing changed; do not retry and do not sign out |
| `device_revoked` | 403 | this `deviceId` was removed or blocked by an owner; nobody can sign in on it. Also from refresh and sync. Body adds `message`; for a viewer, when their own owner did it, also `byName` and `at` |
| `removed_from_shop` | 403 | an owner removed the person, who belongs to no shop now. From sync and refresh; at sign-in only after a correct PIN (a viewer's recovery code too). Body adds `message`; for a viewer also `removedByName` and `removedAt` |
| `moved_shop` | 403 | sync to the old shop of a person now in another shop of the same owner. Body adds `message`, `toShopId`, `toShopName`. Refresh and sign-in succeed with the new shop |
| `unauthorized` | 401 | bearer endpoint called without a token, or with an expired, tampered, wrong-issuer or incomplete one (a claim missing, an unknown role). Sends `WWW-Authenticate: Bearer`. The client refreshes, then signs in again |
| `forbidden` | 403 | the token is valid but its role or shops do not allow the call: a salesperson token on an owner endpoint, or a `shopId` (path, query or push body) not in the token. Sync sends the access reasons above instead when one applies (`contract/README.md`, "Why access was lost") |
| `owner_only` | 403 | the token says owner but the database no longer does. Treat it like `forbidden` |
| `not_found` | 404 | reset-pin, staff remove and move: the user is not a salesperson of that shop; revoke: no user of the owner's shops is on that device; shared phone: no salesperson of the shop on that phone, or the person is not on its seller list; viewer switch, reset-pin and remove: not a viewer of this owner now |
| `not_in_plan` | 403 | shop add: the owner's plan lacks `manage_shops` (`manage_staff` is never removed by a plan, so staff add and the shared-phone owner endpoints never give it); viewer add, list, switch and reset-pin: it lacks `manage_viewers`; a shop's changes: it lacks `view_changes` |
| `limit_reached` | 403 | staff add (new or again): `max_salespersons` reached; shop add: `max_shops` reached; viewer add (new or again): the owner has 5, on any plan |
| `not_shared` | 403 | a seller PIN change from a phone that is not switched to shared |
| `device_in_other_shops` | 409 | remove a phone: someone outside the owner's shops also signed in on it; nothing changed (revoke still works) |
| `seller_pin_not_set` | 409 | a seller PIN change from the phone before the owner set a first PIN |
| `pin_version_conflict` | 409 | a seller PIN change from the phone whose `baseVersion` is not the stored `pinVersion` (the owner set or reset the PIN since). Nothing changed: download `GET /v1/device/sellers` again |
| `shop_not_registered` | 404 | `POST /v1/sync/push` for a shop that was never registered |
| `registration_failed` | 409 | register-shop: the phone or the `shopId` already exists, or the phone is not on the server's pilot owner list (`PILOT_OWNER_PHONES`); the same answer for all of them |
| `user_id_taken` | 409 | register-shop: a user already has that `userId` |
| `shop_exists` | 409 | `POST /shops`: the `shopId` already exists |
| `phone_in_use` | 409 | staff create: the phone already belongs to a user, owner or salesperson (an account is never both), other than a salesperson this owner removed; viewer add the same, other than a viewer this owner removed |
| `too_many_attempts` | 429 | rate limit (per IP or per phone); counted before the fields are checked, so an invalid request counts too. Staff create: more than 30 calls for one shop within an hour; viewer add: the same for one owner |
| `pin_too_weak` | 400 | a PIN being chosen (register-shop `pin`, change-pin and recover-owner-pin `newPin`) is easy to guess: one digit repeated, an up or down run, a repeated pair or triple, or on the short common list (`WeakPins`). A temp PIN is not checked; existing PINs keep working |
| `busy` | 503 | the server is already hashing its limit of PINs (`AUTH_HASH_CONCURRENCY`, 2 per instance) and none came free within 2 s; header `Retry-After: 2`; nothing changed, try again (register, login, change-pin, recover, new-recovery-code, staff create, staff PIN reset) |

### Access reasons

`removed_from_shop`, `device_revoked` and `moved_shop` are the only three, each with a `message`
(`AccessReasons`, `AuthFailure`). They are read from the database on every call, so they repeat.

| Where | Checked in this order |
|---|---|
| sync push and pull | `removed_from_shop` (no shop now and an owner removed them), `device_revoked` (phone blocked), `moved_shop` (now a salesperson in another shop of the same owner), else `forbidden` |
| refresh with a stored token that cannot be used | `removed_from_shop`, `device_revoked`, else `invalid_refresh` |
| login, change-pin, recover-owner-pin | `device_revoked` for a blocked `deviceId`; `removed_from_shop` after a correct PIN (login, change-pin) or a viewer's correct recovery code |
| `GET /v1/viewer-events` by a viewer | `removed_from_shop`, `device_revoked` |
| `GET /v1/shops/{shopId}/changes` | `removed_from_shop`, `device_revoked` |

The phone's own seller endpoints (`/v1/device/sellers...`) give no reason, only `403 forbidden`.

### Session (response of register-shop, login, change-pin, recover-owner-pin, refresh)

| Field | Type | Present | Notes |
|---|---|---|---|
| `accessToken` | string | always | JWT, 15 minutes |
| `accessExpiresAt` | integer | always | epoch ms |
| `refreshToken` | string | always | opaque, 43 characters base64url |
| `refreshExpiresAt` | integer | always | epoch ms; idle expiry, capped by the absolute one |
| `userId` | string | always | UUID. An owner's is the `userId` sent at register-shop; a salesperson's is made by the server |
| `name` | string | always | the account's display name: an owner's from register-shop, a salesperson's as the owner typed it |
| `role` | string | always | `owner`, `salesperson` or `viewer` |
| `capabilities` | string[] | always | what the person may do now: the role's AND the plan's (below) |
| `limits` | object | always | the plan's limits that are set, name to integer; `{}` when none |
| `planCapabilities` | string[] | always | what the shop owner's plan allows before the role is applied; the same list for the owner and every salesperson |
| `planId` | string | always | the effective plan of the owner (a salesperson gets their shop owner's) |
| `shopIds` | string[] | always | sorted |
| `shops` | object[] | always | the same shops in the same order: `id`, `name`, `role` (strings). The name is the one synced from the phones, else the one given at registration. Also `phoneLetter` (string; `null` for a viewer) and `shopCode` (string) |
| `deviceId` | string | always | as sent |
| `recoveryCode` | string | register-shop and recover-owner-pin; change-pin only for an owner replacing a temp PIN from support with no code left, and for a viewer replacing any temp PIN | `XXXX-XXXX-XXXX`; show once. Absent (not null) elsewhere |
| `needsRecoveryCode` | boolean | owner and viewer | `true` when they have no usable code. Absent (not null) for a salesperson |
| `profitSwitchAt` | integer | viewer | epoch ms: when the owner's switch for costs and profit last changed, else when the viewer was added. Another value than before: load the shops anew (contract/README.md, "The switch"). Absent (not null) for an owner and a salesperson |

### Capabilities, plans and limits

The full list and the record mapping are in `contract/README.md` "Capabilities and plans" and
`contract/capabilities.json`. The server decides and enforces; the access token does not carry them.

- **Roles**: an owner has all 33 capabilities; a salesperson has `sell`, `take_debt_payment`,
  `view_today`, `view_owed`, `manage_customers`, `view_items`, `receive_stock`, `invoices`,
  `record_returns` (not `undo_returns`); a viewer
  has `view_today`, `view_today_spent`, `view_owed`, `view_items`, `view_suppliers`, `view_reports`,
  `view_profit` (not while the owner's switch for them is off), `view_all_shops`, `view_changes`.
  Every plan, `free` included, allows `invoices`, `record_returns` and `undo_returns`.
- **Plans** are rows of the `plans` table, one per owner account (`app_user.plan_id`): `pilot`
  (everything, no limits; the default), `free` (no `view_reports`, `view_profit`, `set_costs`,
  `choose_palette`, `choose_export_look`, `view_changes`, `manage_viewers`) and `paid` (same as pilot for now). Once `app_user.plan_ends_at` has passed the plan is `free`.
  `sell`, `take_debt_payment` and `manage_staff` are never removed by a plan.
- **Limits**: `free` has `max_salespersons` 1 and `max_shops` 1, counted across all the owner's
  shops. `history_days`, `max_items` and `max_customers` are reserved names, not enforced.
- A plan change counts on the server at once and reaches the phone at its next sign-in or refresh.

### `POST /v1/auth/register-shop` (no bearer) → `201` Session with `recoveryCode`

| Field | Type | Required | Rule |
|---|---|---|---|
| `phone` | string | yes | `+` and 8 to 15 digits after removing spaces, `-`, `(`, `)`, `.` |
| `pin` | string | yes | 6 digits |
| `name` | string | yes | the owner's name, 1 to 100 characters, trimmed |
| `userId` | string | yes | full UUID (36 characters), the phone's own id (`actorId` on its records); becomes the owner's user id |
| `shopId` | string | yes | UUID, made on the device |
| `shopName` | string | yes | 1 to 100 characters |
| `country` | string | yes | 2 letters, upper-cased by the server |
| `deviceId` | string | yes | UUID |
| `deviceName` | string | yes | 1 to 100 characters |

Errors: `400 invalid_phone|invalid_pin|invalid_name|invalid_userId|invalid_shopId|invalid_shopName|invalid_country|invalid_deviceId|invalid_deviceName|invalid_body`, `403 device_revoked`, `409 registration_failed`, `409 user_id_taken`, `429 too_many_attempts`.

Pilot: only owner numbers on the server's list (`PILOT_OWNER_PHONES`, see `docs/deploy/env.md`) may
register. Any other number gets `409 registration_failed`, the same status, body and PIN-hash time as a
number that has an account, after the fields are checked and before anything is stored. Reconnecting
after a server reset is a registration too, so it works for a listed owner. Salespersons need not be
listed: owners add them as before.

### `POST /v1/auth/login` (no bearer) → `200` Session

| Field | Type | Required | Rule |
|---|---|---|---|
| `phone` | string | yes | as register |
| `pin` | string | yes | 6 digits |
| `deviceId` | string | yes | UUID |
| `deviceName` | string | yes | 1 to 100 characters; renames the device |
| `knownRoles` | string[] | no | the role names the app has screens for; send it always. Read only for a viewer; unknown names are ignored |

Errors: `400 invalid_phone|invalid_pin|invalid_deviceId|invalid_deviceName|invalid_body`, `401 invalid_credentials`, `403 removed_from_shop` (only after a correct PIN), `403 app_update_required` (a viewer only, after a correct PIN), `403 pin_change_required` (only after a correct PIN; with `role`), `403 device_revoked`, `429 too_many_attempts`.

### `POST /v1/auth/change-pin` (no bearer) → `200` Session

| Field | Type | Required | Rule |
|---|---|---|---|
| `phone` | string | yes | |
| `pin` | string | yes | current (or temp) PIN, 6 digits |
| `newPin` | string | yes | 6 digits, not equal to `pin` |
| `deviceId` | string | yes | UUID |
| `deviceName` | string | yes | 1 to 100 characters |
| `knownRoles` | string[] | no | as login; without `viewer` in it a viewer gets `403 app_update_required` and the PIN stays as it was |

Ends every other session of the user. An owner who replaces a temp PIN from support and has no unused
recovery code gets a new one in `recoveryCode`, once (contract decision 31). A viewer gets one with
every temp PIN they replace, and the one they had stops working then (decision 40). Nobody else does.
Errors: `400 invalid_phone|invalid_pin|invalid_newPin|invalid_deviceId|invalid_deviceName|invalid_body`, `401 invalid_credentials`, `403 removed_from_shop` (only after a correct PIN), `403 app_update_required` (a viewer only, after a correct PIN), `403 device_revoked`, `429 too_many_attempts`.

### `POST /v1/auth/recover-owner-pin` (no bearer) → `200` Session with a new `recoveryCode`

| Field | Type | Required | Rule |
|---|---|---|---|
| `phone` | string | yes | |
| `recoveryCode` | string | yes | case, spaces and dashes ignored; a malformed code is `401`, not `400` |
| `newPin` | string | yes | 6 digits |
| `deviceId` | string | yes | UUID |
| `deviceName` | string | yes | 1 to 100 characters |
| `knownRoles` | string[] | no | as login; without `viewer` in it a viewer gets `403 app_update_required` and the code is not used up |

For an owner and a viewer; the path is from before there were viewers. Ends every other session of the user.
Errors: `400 invalid_phone|invalid_newPin|invalid_deviceId|invalid_deviceName|invalid_body`, `401 invalid_credentials` (also for a salesperson), `403 removed_from_shop` and `403 app_update_required` (a viewer only, after a correct code), `403 device_revoked`, `429 too_many_attempts`.

### `POST /v1/auth/new-recovery-code` (bearer, owner or viewer) → `200`

Request `{"pin": string}` (required, 6 digits). Response `{"recoveryCode": string}`.
Errors: `401 unauthorized`, `403 forbidden` (salesperson token), `403 removed_from_shop` (a removed viewer, after a correct PIN), `400 invalid_pin|invalid_body`, `401 invalid_credentials`, `403 pin_change_required`, `403 owner_only`, `429 too_many_attempts`.

### `POST /v1/auth/refresh` (no bearer) → `200` Session

| Field | Type | Required | Rule |
|---|---|---|---|
| `refreshToken` | string | yes | missing or blank is `401 invalid_refresh` |
| `deviceId` | string | no | needed for the 2-minute grace window; send it always |

Errors: `400 invalid_body`, `401 invalid_refresh`, `403 removed_from_shop`, `403 device_revoked`. Not rate limited.

### `POST /v1/auth/logout` (no bearer) → `204`, no body

Request as refresh (`deviceId` is accepted and ignored), plus optional `unlinkDevice` (boolean, default
`false`). An unknown or missing token is still `204`. Errors: `400 invalid_body`.

`unlinkDevice: true` is for a sign-in the app has just refused (for example `phone_used_by_other`).
Whoever holds the refresh token may send it; no bearer. Besides ending that sign-in, it takes the
person off this phone's list: their `device_user` row goes back to their previous sign-in on the phone
(the latest `created_at` of their tokens from another family), or is deleted if there was none, so
"Last signed in" names the other person again and an outsider no longer stops the owner blocking or
removing the phone. It does not change the PIN, `must_change_pin`, the recovery code or the lock (a
PIN change or recovery stays done), the person's other sign-ins, other users, the phone itself
(name, last seen, blocked) or its shared-phone settings. An expired or already ended token unlinks nothing.
Without the field, logout is unchanged and the link stays.

### `POST /v1/shops` (bearer, owner) → `201`

| Field | Type | Required | Rule |
|---|---|---|---|
| `shopId` | string | yes | UUID, made on the device |
| `shopName` | string | yes | 1 to 100 characters |
| `country` | string | yes | 2 letters |

Response `{"shopId", "accessToken", "accessExpiresAt", "shopIds", "shops"}` (types as in Session). The access token
already covers the new shop; the refresh token does not change. If the answer is lost, a retry gets
`409 shop_exists` and the shop is in the next refresh. Errors: `401 unauthorized` (also when the sign-in on this device has ended), `403 forbidden` (salesperson token), `400 invalid_shopId|invalid_shopName|invalid_country|invalid_body`, `403 owner_only`, `403 device_revoked`, `403 not_in_plan`, `403 limit_reached`, `409 shop_exists`.

### `POST /v1/shops/{shopId}/staff` (bearer, owner of that shop) → `201`

| Field | Type | Required | Rule |
|---|---|---|---|
| `name` | string | yes | 1 to 100 characters |
| `phone` | string | yes | |
| `tempPin` | string | yes | 6 digits; must be changed at first sign-in |

Response `{"userId": string}`. Errors: `401 unauthorized`, `400 invalid_shopId` (path), `403 forbidden` (salesperson token, or `shopId` not in the token), `400 invalid_name|invalid_phone|invalid_tempPin|invalid_body`, `403 owner_only`, `403 limit_reached`, `409 phone_in_use`, `429 too_many_attempts` (more than 30 calls for this shop within an hour; each call hashes a PIN).

A phone that has an account is `409 phone_in_use`, except a salesperson who belongs to no shop now and
was removed from a shop of this owner. They are added to `shopId` again with the same `userId`, the
request's `name` and `tempPin` (to be changed at first sign-in), and the devices their removal blocked
work again. Devices blocked otherwise stay blocked; refresh tokens from before stay revoked. People
removed before the server recorded removals (migration V8) stay `phone_in_use`.

### `POST /v1/shops/{shopId}/staff/{userId}/reset-pin` (bearer, owner of that shop) → `204`, no body

Request `{"tempPin": string}` (required, 6 digits). Ends the salesperson's sessions.
Errors: `401 unauthorized`, `400 invalid_shopId|invalid_userId` (path), `403 forbidden` (salesperson token, or `shopId` not in the token), `400 invalid_tempPin|invalid_body`, `403 owner_only`, `404 not_found`.

### `GET /v1/shops/{shopId}/staff` (bearer, owner of that shop) → `200` array

The shop's users, owner first, then by name. Each item: `userId`, `name`, `phone`, `role` (strings) and
`devices` (latest sign-in first, `[]` if none): `id` string, `name` string, `lastSeenAt` integer or
null, `revokedAt` integer or null.
Errors: `401 unauthorized`, `400 invalid_shopId` (path), `403 forbidden`, `403 owner_only`.

### `GET /v1/shops/{shopId}/people` (bearer, owner or viewer of that shop) → `200` array

Everyone a stored record of the shop can name (`actorId`, `soldBy`), the owner first, then by name:
`id`, `name`, `role` (`owner` or `salesperson`) and `removed` (boolean: not in this shop now, also when
moved to another shop). No phone number, date or PIN state. Who cannot be in it is in
`contract/README.md`, "Owner (view only)". Any plan. Code: `People`, `PeopleResource`.
Errors: `401 unauthorized`, `400 invalid_shopId` (path), `403 forbidden` (salesperson token, `shopId` not in the token, or no longer in the shop).

### `POST /v1/shops/{shopId}/staff/{userId}/remove` (bearer, owner of that shop) → `204`, no body

No request body. Ends the membership and the refresh tokens, and blocks the devices only they used; a
device someone else also signed in on is unlinked from them instead. Sync refuses their access token
at once. Records already on the server stay; records still only on their phone can no longer be sent.
The phone number stays in use; only this owner can add it again (staff create, above).
Errors: `401 unauthorized`, `400 invalid_shopId|invalid_userId` (path), `403 forbidden`, `403 owner_only`, `404 not_found`.

### `POST /v1/shops/{shopId}/staff/{userId}/move` (bearer, owner of both shops) → `204`, no body

Request `{"toShopId": string}` (required, a different shop). The salesperson stays signed in: the next
refresh gives the new shop. Sync to the old shop stops at once, so their phone should sync first.
Errors: `401 unauthorized`, `400 invalid_shopId|invalid_userId` (path), `400 invalid_toShopId|invalid_body`, `403 forbidden`, `403 owner_only` (also when `toShopId` is not the caller's), `404 not_found`.

### `GET /v1/devices` (bearer, owner) → `200` array

Phones not seen for 30 days are left out, except the caller's own and one with a live sign-in of the
owner's shops' users; `?includeOld=true` lists them too (`contract/README.md`, "Phones not seen for
30 days"). No request body. Each item (every field always present; `null` where shown):

| Field | Type | Notes |
|---|---|---|
| `id` | string | the device id |
| `name` | string | the latest `deviceName` sent |
| `registeredAt` | integer | |
| `lastSeenAt` | integer or null | set at registration, so always an integer in practice. Moves at sign-in, at refresh, and on a successful push or pull (at most once every 5 minutes) |
| `revokedAt` | integer or null | set only when the device is blocked. A phone the owner removed (`POST /v1/devices/{id}/remove`) is not listed at all |
| `shared` | boolean | "several people sell on this phone" is on in one of the owner's shops |
| `sellerCount` | integer | people on its seller lists in the owner's shops, removed sellers not counted (kept while `shared` is off) |
| `signedInUserId` | string or null | the account signed in on the phone: of the `users` below, the one with the latest sign-in; `null` when none. Sign-out does not clear it, and a later sign-in by another owner's user does not show |
| `users` | object[] | everyone of the owner's shops who ever signed in on it, latest sign-in first: `userId` string, `userName` string, `role` string (the account's role, a viewer's too), `lastLoginAt` integer |

Errors: `401 unauthorized`, `403 forbidden` (salesperson token), `403 owner_only`.

### `POST /v1/devices/{id}/revoke` (bearer, owner) → `200`

No request body (any or no `Content-Type`). Response:

| Field | Type | Notes |
|---|---|---|
| `endedSessionsFor` | string[] | user ids of the owner's shops whose sessions on the device ended |
| `deviceBlocked` | boolean | `false` while a user of another shop is linked to the device |

Errors: `401 unauthorized`, `400 invalid_deviceId` (path), `403 forbidden` (salesperson token), `403 owner_only`, `404 not_found`.

### `POST /v1/devices/{id}/remove` (bearer, owner) → `204`

No request body. Rules and an example in `contract/README.md` "Removing a phone". Errors: `401 unauthorized`,
`400 invalid_deviceId` (path), `403 owner_only` (also a salesperson token), `404 not_found`, `409 device_in_other_shops`.

### Shared phone: owner endpoints (bearer, owner of that shop, `manage_staff` except to take access away)

Rules in `contract/README.md` "Shared phone". Every one: `401 unauthorized`, `400 invalid_shopId|invalid_deviceId|invalid_userId` (path), `403 forbidden` (salesperson token, or `shopId` not in the token), `403 owner_only`, `404 not_found` (no salesperson of the shop signed in on that phone).

- `GET /v1/shops/{shopId}/devices/{deviceId}/sellers` → `200` `{deviceId, shopId, shared, sellers: [{userId, name, pinSet}]}`; sellers on the list now, by name.
- `POST /v1/shops/{shopId}/devices/{deviceId}/shared` `{"shared": boolean}` → `204`. `400 invalid_shared`. `true` needs `manage_staff`; `false` works on any plan.
- `POST /v1/shops/{shopId}/devices/{deviceId}/sellers` `{"userId": string}` → `204`; twice changes nothing; a removed seller comes back with no PIN. `400 invalid_userId`; `404 not_found` when the user is not a salesperson of the shop.
- `POST /v1/shops/{shopId}/devices/{deviceId}/sellers/{userId}/remove`, no body → `204`, any plan. The row is flagged (`device_sellers.removed_at`), not deleted, and its seller PIN cleared with `pinVersion` up: off the lists the owner and the phone get, but `soldBy` on their earlier sales is still accepted. Staff remove and move flag the same way. `404 not_found` when not on the list.
- `POST /v1/shops/{shopId}/devices/{deviceId}/sellers/{userId}/pin` `{"pin": "4 digits"}` → `204`. The server hashes it and keeps only the salt and hash; `pinVersion` goes up. `400 invalid_pin`; `404 not_found` when not on the list.

### Shared phone: the phone itself (bearer; the device is the one in the token)

- `GET /v1/device/sellers?shopId=` → `200` `{deviceId, shopId, shared, pinHashing: {algorithm, iterations, saltBytes, hashBytes, encoding}, sellers: [{userId, name, pinSet, salt, hash, pinVersion, iterations}]}`. `sellers` is `[]` while `shared` is false; removed sellers are never in it. `salt` and `hash` are null while `pinSet` is false. Errors: `401 unauthorized`, `400 invalid_shopId`, `403 forbidden` (shop not in the token, removed salesperson, blocked device).
- `POST /v1/device/sellers/{userId}/pin` `{shopId, baseVersion, salt, hash}` → `200` `{userId, pinVersion}`. `baseVersion` is the seller's `pinVersion` the phone started from (integer, 0 or more), `salt` base64 of 16 bytes, `hash` base64 of 32 bytes. When the stored `pinVersion` equals `baseVersion` the new salt and hash are kept and `pinVersion` goes up by one (the reply carries it); otherwise `409 pin_version_conflict` and nothing changes, so an owner's set or reset is never overwritten by a change the phone started before it. No phone time is read or kept (`updated_at` is server time; an `updatedAt` an older phone still sends is ignored). Rate limited like sign-in (per IP and per signed-in phone number). Errors: `401 unauthorized`, `400 invalid_body|invalid_shopId|invalid_userId|invalid_baseVersion|invalid_salt|invalid_hash`, `403 forbidden`, `403 not_shared` (`contract/auth/errors/not_shared.json`), `404 not_found` (not on this phone's list), `409 seller_pin_not_set` (the owner has not set a first PIN), `409 pin_version_conflict` (`contract/auth/errors/pin_version_conflict.json`), `429 too_many_attempts`.

### `GET /v1/version` (no bearer) → `200`

Response `{"app": string, "quarkus": string}` (`quarkus` is `unknown` if it cannot be read). No errors.

### Health (no bearer, outside `/v1`)

`GET /healthz/live`, `/healthz/ready` (includes the database) and `/healthz` (both):
`{"status": "UP"|"DOWN", "checks": [{"name": string, "status": "UP"|"DOWN", "data"?: object}]}`,
`200` when `UP`, `503` when `DOWN`. Liveness has one check, `alive`.

## Deliberate behaviours

These look like gaps but are on purpose; do not "fix" them in the client or the server.

- **A locked user and a wrong PIN get the same answer**: 401 `invalid_credentials`, as does an
  unknown phone. The client cannot tell a lock from a typo, so it should say "wrong phone or PIN,
  or too many tries: wait 15 minutes" rather than guess.
- **Expired, reused and revoked refresh tokens get the same answer**: 401 `invalid_refresh`
  (also for a disabled user). The client signs in again with the PIN in every case. The exceptions
  are the access reasons (decision 15): a stored token of a person an owner removed is
  `403 removed_from_shop`, and one on a blocked phone `403 device_revoked`. Only a caller who holds
  the token (or, at sign-in, the right PIN) hears them.
- Both keep the server from telling a caller which phone numbers exist or what happened to an account.
- **`logout` accepts `deviceId` but does not use it.** The body is the same as refresh, so the
  client can send what it has; the sign-in to end is found from the refresh token alone.

## Sign-in history

Table `auth_audit` (V16, V17, V23; `AuthAudit`). A row holds an id, the time (`at`), the user, the
kind (`event_type`), the user's first shop and the device id the request sent (null when there is
none). It is written in the same transaction as what it records.

| Kind | Written when | Kept |
|---|---|---|
| `SIGN_IN_OK` | login with the right PIN gave a session | 90 days |
| `SIGN_IN_FAILED` | a counted wrong PIN: login, change-pin or new-recovery-code (also any try on a disabled account) | 90 days |
| `RECOVERY_FAILED` | a counted wrong recovery code: recover-owner-pin | 90 days |
| `SIGN_IN_LOCKED` | the 5th wrong try locked the account; next to that try's own row | 90 days |
| `PIN_CHANGED` | the person changed their own PIN (change-pin), a temp PIN included | 365 days |
| `PIN_RECOVERED` | an owner or a viewer set a new PIN with their recovery code | 365 days |
| `STAFF_PIN_RESET` | an owner gave a salesperson or a viewer a temp PIN; the row's user is that person | 365 days |
| `SUPPORT_PIN_RESET` | support gave an owner a temp PIN | 365 days |
| `OWNER_NEW_RECOVERY_CODE`, `OWNER_RESTORE_PUSH` | a signed-in owner or viewer made a new code (a viewer's row has no shop); a restore push (counts only) | not deleted |

- **Never stored**: a PIN, a recovery code, a token, a hash, a typed phone number, the caller's address.
- **No row** for a number that has no account, for a try made while the account is locked (it is not
  counted either), for a refresh or logout, or for a right PIN that gave no session
  (`pin_change_required`, `removed_from_shop`, `device_revoked`).
- A refused request (`401`) keeps its row: these flows do not roll back on a refusal (`AuthFailure`).
- About one history write in a hundred also deletes old rows, at most 500 at a time. There is no
  scheduled job, so on a quiet server a row can stay longer than the table says.
- What an owner does with a viewer is kept apart, in `viewer_event` (V29), and never deleted: the
  viewer and the owner read it (`GET /v1/viewer-events`). It holds their names as they were then.
- Who changed a price or a cost, and who deleted an item or a customer, is in `thing_change` (V30),
  written with the push that did it and never deleted. It holds the names of the person, the item, the
  level and the customer as they were then, and no phone number.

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
   send `deviceId` with every refresh. Watch the `refresh_grace_used` and "refresh token reused"
   warning counts during the pilot. A token copied off the phone and replayed within 2 minutes
   with the right device id gets the same grace; the window is kept short for that reason.
5. **Behind a proxy** the per-IP limit counts the `X-Forwarded-For` entry `CLIENT_IP_FROM_RIGHT`
   places from the right (default 1, the last one, which Cloud Run's front end appends), never the
   left-most one the caller writes; without the header, the socket address (`ClientAddress`). Keep
   `HTTP_PROXY_FORWARDING=false`. Check it once on Cloud Run (`docs/deploy/env.md`).
6. **Device ids are not secret** (mitigated: a revoke cannot affect another shop's users). Anyone
   who knows a device id (say, a former salesperson) can sign in on it with their own account.
   That links the device to their shop, so their owner sees it in the list and can revoke it, but
   that ends only their own shop's sessions on it; the device is not blocked while another shop's
   user is linked to it. Revocations are logged with the owner's id.

## Support: owner lost the recovery code and every signed-in device

There is no endpoint for this on purpose. One command does it (`SupportResetCommand`, the logic in
`SupportReset`). During the pilot the product owner is the support person and the only one who runs
it, on their own computer, because it needs the production database password.

**1. Check the person first.** Nothing is run before this is done.

- Call the phone number on the account from our own phone; never call back a number they give.
- Ask for facts only the owner knows: shop name and town, roughly when they registered, a recent
  sale amount or a customer name that is on the server.
- Never ask for the old PIN or the recovery code. If anything does not match, stop.
- Write in the support log: date, who checked, what was checked.

**2. Prepare a PowerShell window** in the repo folder, with JDK 21, on the same version of the code as
the server (the command needs the database at V24 or later; it runs no migration itself):

```powershell
.\mvnw.cmd -q package -DskipTests
$env:QUARKUS_DATASOURCE_JDBC_URL = Read-Host 'Database address (jdbc:postgresql://...)'
$env:QUARKUS_DATASOURCE_USERNAME = Read-Host 'Database user'
$env:QUARKUS_DATASOURCE_PASSWORD = [Net.NetworkCredential]::new('', (Read-Host 'Database password' -AsSecureString)).Password
```

The three values live only in this window. `Read-Host` keeps them out of the shell history; never put
them in a file or on the command line. The address must ask for TLS (`sslmode=require`).

**3. Look first, change nothing** (the dry run), then do it:

```powershell
java -cp "target/quarkus-app/app/*;target/quarkus-app/lib/boot/*;target/quarkus-app/lib/main/*" com.storekeeper.api.auth.SupportResetCommand --dry-run
java -cp "target/quarkus-app/app/*;target/quarkus-app/lib/boot/*;target/quarkus-app/lib/main/*" com.storekeeper.api.auth.SupportResetCommand
```

The class path is the same in both and needs all three folders: without `lib/boot` the dry run works and the
real run stops with `NoClassDefFoundError`, changing nothing. `SupportResetCommandLineTest` runs these two lines.

It asks for the phone number of the account and shows the shop name and the last three digits only.
Compare them with the caller's, then type `yes` (anything else stops). It refuses a number with no
account, a salesperson (their owner resets their PIN in the app) and a disabled account.

In one transaction it sets a random 6-digit temp PIN, ends every sign-in of the owner, cancels their
unused recovery code, clears the wrong tries and the lock, and writes a `SUPPORT_PIN_RESET` row in the
sign-in history. An access token the owner's old phone still holds works for at most 15 minutes more.

**4. Give the temp PIN by voice, once**, on the call to the account's number. It is shown once and is
stored nowhere in clear: if it is lost, run the command again (the earlier one stops working). Never
send it in a message, and never write it, or the full phone number, in the support log or a ticket.
Then close the window.

**5. The owner signs in within 24 hours** with the temp PIN and must choose a new PIN (`change-pin`).
After 24 hours the temp PIN is answered like any wrong PIN (`401 invalid_credentials`): run the command
again. The `change-pin` reply carries a new recovery code, shown once: ask the owner to write it down
before the call ends. If they miss it, they make another one while signed in (`new-recovery-code`).
**An app version that does not yet show the code from `change-pin` gives no sign of it** (the reply also
says `needsRecoveryCode: false`, so there is no reminder): until the app shows it, always have the owner
make a new code in the app during the call. If a phone was lost or stolen, the owner removes it in the app
(`POST /v1/devices/{id}/remove`), which also ends a salesperson's sign-in on it.

**Rehearse it** before the first real case, and after a change to the command: register a test shop with
a number of our own, do the dry run, then the real run, sign in with the temp PIN and choose a new one.
