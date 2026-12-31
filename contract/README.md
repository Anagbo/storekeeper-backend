# contract/

Shared JSON fixtures for sync. This folder is the source of truth. The backend tests
read it from the test classpath as `contract/...` (mapped in `pom.xml`), and the PWA
(`storekeeper-light`) copies the files into its own tests, so both sides agree on the
wire format and the merge rules.

- `events/` – one file per event type (`transaction`, `payment`, `reminder`, `signature`, `stockEvent`, `attentionAck`), `transaction-credit-sale.json`, a sale on credit with an `invoice_no`, `transaction-price-level.json`, a sale at a price level, and `transaction-price-level-mixed.json`, a sale whose lines are at different levels (`transaction.json` is a sale without one, as older apps send it). `transaction-return.json`, a return of one piece of the credit sale, and `transaction-return-undo.json`, the undo of that return (see "Returns").
- `things/` – one file per thing kind (`product`, `customer`, `supplier`, `debt`, `shop`, `priceLevel`, `itemPrice`).
- `batches/` – scenarios: a merge of two devices, a tombstone against an older update, cache fields that get stripped, a debt collection (payment and income pair), the owner's restore push after a server wipe (`restore-push.json`, see "Restore push"), and pull answers with `latestSeq` and `serverEpoch` (`pull-latest-seq.json`, see "Pull").
- `capabilities.json` – capability names, the role table, limit names, plan reasons and which capability each record kind needs.
- `shared-phone.json` – the seller PIN hashing parameters with test vectors (PIN, salt, hash) for the phone's own hashing, and where `soldBy` is allowed. `batches/shared-phone-sale.json` – a sale with `soldBy` accepted and one rejected with `invalid_soldBy`. See "Shared phone".
- `auth/` – one file per sign-in endpoint (`method`, `path`, `bearer` (`null`, `owner`, `salesperson` or `viewer`), `request`, `status`, `response`; `null` means no body), and `auth/errors/` one per error the client must handle (wrong PIN, locked, rate limited, revoked device, reused refresh token, unregistered shop, a user id that is taken, a staff phone that is in use, a new PIN that is the same as the current or temp one, `not_in_plan` and `limit_reached` (see "Capabilities and plans"), `not_shared` for a seller PIN change from a phone that is not shared and `pin_version_conflict` for one started from an older `pinVersion` (see "Shared phone"), `device_in_other_shops` for removing a phone someone outside the owner's shops also uses (see "Removing a phone"), `removed_from_shop` and `moved_shop` (see "Why access was lost"), `owner_only` for a restore push by a salesperson (see "Restore push"), `too_many_phones` for a 703rd phone of a shop (see "Receipt identity"), `view_only` for any change by a viewer and `app_update_required` for a viewer's sign-in from an app that does not know the role (see "Owner (view only)"), `unauthorized` for a missing or invalid token, `forbidden` for a salesperson on an owner endpoint or a shop not in the token). Every error body is `{"error": "<code>"}`, except the three access reasons (`device_revoked`, `removed_from_shop`, `moved_shop`), which also carry `message` (plain English the phone may show) and, for `moved_shop`, `toShopId` and `toShopName`, and for a viewer who did it and when (`removed_from_shop_viewer`, `device_revoked_viewer`), and `pin_change_required` from `login`, which also carries `role` (decision 32). `AuthContractTest` (for the calls about viewers `ViewerContractTest`) calls each endpoint with the request (ids, phones, PINs and tokens swapped for live ones) and checks the answer has exactly the fixture's status, field names and JSON types; values may differ, except an error's code, which must match. The tables are in `docs/auth.md`.

Payload fields follow what the app stores. The server stores payloads as JSON and only checks
times, money, `items_json`, `receipt_no`, `invoice_no` and the shop's `address`, `phone`, `appPalette` and `exportLook`, and the price level fields (see "Price levels"). Ids are fixed, so tests replace them (and `shopId`) with fresh
ones before pushing.

## Decisions (owner, 30 Nov 2026)
1. **Times are epoch milliseconds** (JSON integers) everywhere: `createdAt`, `updatedAt`, `deletedAt`, a change's `at` and field-clock `t`. ISO strings are rejected. The server stores them as `timestamptz` and returns the same epoch ms on pull.
2. **Names stay as the app stores them.** Exceptions to camelCase: `total_amount`, `cost_price_pesewas`, `cost_at_sale_pesewas`, `items_json`. Sale lines are a JSON string in `items_json`; the server parses it for validation and filtering and returns it as the same string, with two exceptions. A sale pushed by a salesperson (`sale`, `installment_sale`, `installment_addon`, not a reversal): the server fills each empty `cost_at_sale_pesewas` (null or missing) of a line that has a `productId` with the item's cost it holds at receipt, once and never replacing a stored value, and returns that sale to the owner as re-serialised compact JSON (key order and number formats kept) with the costs in it; if no cost is filled, the string is stored as sent. A salesperson's own pull has the cost key removed (re-serialised). Date-only values (`dueDate`, `firstDueDate`, `nextDueDate`) are `yyyy-mm-dd` strings.
3. **Event types:** `transaction` (its own `type` stays inside the payload: `sale`, `installment_sale`, `installment_addon`, `manual_debt`, `debt_adjustment`, `income`, `income_reversal`, `expense`, `supplier_payment`, and since 2.5.0 `return` and `return_undo`, see "Returns"), `payment`, `reminder`, `signature`, `stockEvent`, and `attentionAck` (accepted, nothing sends it yet). Thing kinds: `product`, `customer`, `supplier`, `debt`, `shop`, `priceLevel`, `itemPrice`.
4. **Deletion is `deletedAt` only.** A product with `active: false` is not deleted (the app is dropping `active`).
5. **A debt collection writes two events for the same money:** a `payment` (it carries `signedAmountPesewas`) and an `income` transaction (it does not). Only records with `signedAmountPesewas` count toward balances. Never add the payment and the income together: the income is money in, the payment is the debt going down. See `batches/debt-collection.json`.

## Decisions (owner, 2 Dec 2026)
6. **The owner's phone id is the owner's user id.** `register-shop` sends `userId`, the id the phone already writes as `actorId` on its records, and the server keeps it as the user id. It must be a full UUID (`400 invalid_userId`) that no user has (`409 user_id_taken`). A salesperson's user id is made by the server.
7. **One account, one role.** An account is an owner, a salesperson or (since 30 Dec 2026, decision 34) a viewer, never two of them, and a salesperson belongs to exactly one shop. A viewer may have several. Adding a salesperson with a phone that already has an account (an owner's included) is `409 phone_in_use`; signing up as owner with a salesperson's phone is `409 registration_failed`. The database enforces both rules.
8. **Shops list.** Every sign-in and refresh returns `shops: [{ id, name, role, phoneLetter, shopCode }]` next to `shopIds` (same shops, same order). `POST /v1/shops` returns an access token that already covers the new shop. `phoneLetter` and `shopCode` were added on 15 Dec 2026 (decisions 28 and 29).

## Decisions (owner, 4 Dec 2026)
9. **An owner may add a removed salesperson again.** `POST /v1/shops/{shopId}/staff` with their phone is `201` (`auth/staff-readd.json`) when the account is a salesperson's, belongs to no shop now, and was removed from a shop of this owner; `shopId` may be any shop of this owner. The `userId` is the same as before, so earlier records stay theirs. The name and temp PIN are the request's, and the PIN must be changed at first sign-in. Phones the removal blocked work again; a phone blocked otherwise stays blocked, and refresh tokens from before the removal stay revoked. Every other taken phone stays `409 phone_in_use` (`auth/errors/phone_in_use.json`): an owner's, a salesperson's who belongs to a shop now, and a person another owner removed. So do people removed before the server recorded removals.

10. **Sign-in sends the person's name.** Every session reply (register-shop, login, change-pin, recover-owner-pin, refresh) has a top-level `name` string: the signed-in account's display name (an owner's from register-shop, a salesperson's as the owner typed it, the new one after being added again). It is not a shop name (`shops[].name`). It is read again on every refresh.
11. **A new PIN must differ.** `change-pin` with a `newPin` equal to `pin` (the current or temp PIN), or not exactly 6 digits, is `400 invalid_newPin` and changes nothing (`auth/errors/invalid_newPin.json`).

## Decisions (owner, 5 Dec 2026)
12. **Capabilities and plans.** What a person may do is a list of capabilities (role AND the plan of the shop's owner), sent in every session reply. The server decides and enforces; the app only asks `can(name)` and `limit(name)`. See "Capabilities and plans" below and `capabilities.json`.
13. **Shared phone.** One phone per person stays the default. The owner may switch a phone to "several people sell on this phone", per phone and per shop; sale-type records made on it carry `soldBy`. See "Shared phone" below and `shared-phone.json`.

## Decisions (owner, 6 Dec 2026)
14. **The owner may remove a phone for good.** See "Removing a phone" below.
15. **Say why access was lost.** `device_revoked`, `removed_from_shop` and `moved_shop` instead of the generic `forbidden` or `invalid_refresh`. See "Why access was lost" below.

## Decisions (owner, 8 Dec 2026)
16. **Restore push.** After a server wipe the owner re-registers the same shop id and the owner's phone pushes everything it holds back with `"restore": true`, the shop's owner only. The first phone to register the shop id after a full wipe gets the shop; a half-forgotten server is a support case. The plan need not be restored first. See "Restore push" below.

## Decisions (security fixes before the pilot, 12 Dec 2026)
17. **Registration only for pilot owners.** `POST /v1/auth/register-shop` accepts only owner phone numbers on the server's pilot list. Any other number gets `409 {"error": "registration_failed"}`, exactly what a number that already has an account gets, so the app's existing message is reused. Reconnecting after a server reset is a registration too and works for a listed owner. Salespersons need not be listed. Adding a salesperson (`POST /v1/shops/{shopId}/staff`) is limited to 30 calls per shop per hour; over it the answer is `429 {"error": "too_many_attempts"}`, the body of `auth/errors/too_many_attempts.json`.
18. **`503 busy` instead of waiting.** A push that meets another push of the same shop, and a call that would hash a PIN or recovery code while the server is already hashing its limit of them (`register-shop`, `login`, `change-pin`, `recover-owner-pin`, `new-recovery-code`, adding a salesperson, resetting a salesperson's PIN), is answered `503 {"error": "busy"}` with `Retry-After: 2` (`auth/errors/busy.json`) and changes nothing. The client tries again a little later. On a sign-in screen it is a "try again in a moment" message, not a refusal.
19. **A salesperson's phone gets no spending or supplier records.** Pull leaves out, for a salesperson, transactions of kind `expense` and `supplier_payment` and `supplier` things (see "Pull"); the cursor moves past them. A salesperson could not push them before either. Records of these kinds that a salesperson's phone already pulled stay on it until the app clears them.
20. **Weak chosen PINs are refused.** A PIN the person chooses (`register-shop` `pin`, `change-pin` `newPin`, `recover-owner-pin` `newPin`) that is one digit repeated, an up or down run (123456, 654321, 890123), a repeated pair or triple (121212, 123123) or on the server's short list of common PINs (000000, 111111, 123456, 112233, 666666, 888888, 520520, 696969, 159753, 007007, 202020 and a few more) is `400 {"error": "pin_too_weak"}` (`auth/errors/pin_too_weak.json`) and changes nothing. A temp PIN the owner gives is not checked, and existing accounts keep signing in with the PIN they have.
21. **A thing change's time is held to 2 minutes ahead.** `at` of a thing change is stored as `min(at, server time + 2 minutes)`; `fieldClock` `t` and `updatedAt` therefore never run more than 2 minutes ahead of the server. Times within that are stored as sent. Clocks stored before this change are not rewritten.
22. **A `shop` thing's id is the shop's id.** A `shop` thing whose `id` is not the batch `shopId` is rejected `invalid` for that record only. Thing ids stay unique across shops for now (a later change may make them per shop), so another shop's shop record can no longer be taken by pushing its id.
23. **Money has bounds.** Any money field above 10^12 pesewas or below -10^12 (the largest `Long` included) makes the record `invalid`, so no sum can overflow. A sale-type transaction (`sale`, `installment_sale`, `installment_addon`) never has a negative line `total_amount` or `unitPricePesewas`; a refund or correction is its own record (`payment` with a negative `signedAmountPesewas`, `income_reversal`), not a negative sale line. The shared fixtures have no discount lines, and the app has no discount concept.
24. **No U+0000 in text.** PostgreSQL cannot store the character U+0000 in a JSON string. A record carrying it anywhere (a key or a text, at any depth, or inside the lines of `items_json`) is rejected `invalid` for that record only, and the rest of the batch is stored. In the sign-in endpoints a name with it (`name`, `shopName`, `deviceName`) is `400 invalid_<field>`.
25. **Owner-only names in any spelling.** What a salesperson may not push, and what their pull hides (cost price, a line's cost at sale, a stock event's unit cost, the shop's Paystack payout fields), is matched on the field name lower-cased with `_` and `-` removed. Spelling a cost field `Unit_Cost_Pesewas` no longer gets past either check. The plan checks for owners (`set_costs`) still use the exact spellings of `OwnerOnly.java`.
26. **Only the owner can restore a removed customer or debt, or reassign a stored debt.** Sending `deletedAt: null` for a stored tombstone or a different `customerId` for a stored debt is `owner_only` for a salesperson, regardless of the change's clock. A salesperson can still create the debt for their own credit sale and send `deletedAt: null` for a live record.
27. **Known text fields reject JSON objects and arrays.** An affected sync record is `invalid` and the rest of the batch is stored. Staff creation rejects an object or array in `name` with HTTP 400.

## Decisions (owner, 15 Dec 2026)
28. **Receipt identity.** The text receipt shows the shop's address and phone number and a receipt number `{code}-{letter}-{number}`. The server stores the shop details, gives each phone its letter, gives each shop its code, and stores the receipt number. The app gives `{number}`. See "Receipt identity" below.
29. **The server gives the shop code.** The 4-character `{code}` is no longer made by the app from the shop id: two shops could get the same one. The server gives every shop a code that no other shop has (a database rule) and never changes it: `shops[].shopCode`. See "Receipt identity" below.

## Decisions (owner, 25 Dec 2026)
30. **Invoice number.** A credit sale can carry an optional `invoice_no`, taken by the phone when the sale is saved. The server only stores it. See "Invoice number" below.

## Decisions (owner, 26 Dec 2026)
31. **A new recovery code after a support reset.** An owner who lost the PIN and the recovery code gets a temp PIN from support: `login` answers `403 pin_change_required`, as for a salesperson's temp PIN. When that owner then sends `change-pin` and has no recovery code left, the reply carries `recoveryCode`, the same field and shape (`XXXX-XXXX-XXXX`) as in the `register-shop` and `recover-owner-pin` replies, and `needsRecoveryCode` is `false`. The app shows it once, as it does there. In every other `change-pin` reply `recoveryCode` is absent (not null): an owner who still has a code, an ordinary PIN change, and always a salesperson. (A viewer gets one with every temp PIN they replace, decision 40.) A temp PIN from support works for 24 hours; after that it is `401 invalid_credentials`, like any wrong PIN.
32. **The role in `pin_change_required`.** When `login` is sent a correct temp PIN the answer is `403 {"error": "pin_change_required", "role": "owner"}` (or `"salesperson"`), the same values as `role` in the session reply, so the app can word "Choose your own PIN" for the right person. Nothing else is in the body. The role is never sent before the PIN is correct: a wrong PIN, an expired temp PIN, a locked account and an unknown number stay `401 {"error": "invalid_credentials"}`. `new-recovery-code` answers `pin_change_required` without a role.

## Decisions (owner, 27 Dec 2026)
33. **Price levels.** A shop may sell the same item at more than one price. Its levels and the items' prices at them are synced records, on every plan. See "Price levels" below.

## Decisions (owner, 30 Dec 2026)
34. **Owner (view only).** A third role, `viewer`: sees all the shops they have a row for as the owner sees them, and changes nothing. The server refuses every change. See "Owner (view only)" below.
35. **An app says which roles it knows.** `login`, `change-pin` and `recover-owner-pin` take an optional `knownRoles`. Only a viewer is refused without it (`app_update_required`). See "Owner (view only)" below.
36. **Names for the ids on records.** `GET /v1/shops/{shopId}/people`, for the owner and viewers of the shop. See "Owner (view only)" below.
37. **The owner adds and removes viewers.** At most 5, each for all the owner's shops, also later ones. See "The owner's calls" below.
38. **The owner decides whether a viewer sees costs and profit.** The server leaves the costs out of pull. See "The switch" below.
39. **Nothing is done to a viewer in silence.** Everything the owner does with them is kept and they can read it, and when they are out they hear who did it and when. See "What was done is kept" below.
40. **A viewer has their own recovery code,** which the owner of the account never sees. See "A viewer's recovery code" below.
41. **Price and cost changes are kept,** with the old value, the new value, who and when, from this version on. `GET /v1/shops/{shopId}/changes`, for the owner and viewers of the shop. See "Price and cost changes" below.
42. **`profitSwitchAt`** in a viewer's session reply says when the switch last changed. See "The switch" below.

## Owner (view only)
The role `viewer` is for the real owner of a business whose shops someone else runs in the app. In the app it is called "Owner (view only)". For owners and salespersons nothing changes. The owner of the account adds and removes viewers (see "The owner's calls" below).

**What they get.** `role` is `viewer` in the access token, the session reply, `shops[].role`, `pin_change_required` and the `users` of `GET /v1/devices`. A viewer may have more than one shop. Sessions last as long as an owner's (30 days idle, 180 days in all). Their plan is the plan of the shops' owner. Fixture: `auth/login-viewer.json`.

| | A viewer |
|---|---|
| rights (role AND plan) | `view_today`, `view_today_spent`, `view_owed`, `view_items`, `view_suppliers`, `view_reports`, `view_profit`, `view_all_shops`, `view_changes`. On `free`, without `view_reports`, `view_profit` and `view_changes`. Without `view_profit` when the owner's switch is off |
| pull | what the owner gets (costs, expenses, supplier payments, suppliers), for each of their shops, without the Paystack payout number and network, and without costs when the owner's switch is off (see "The switch"). The plan does not change it. Another shop is `403 forbidden` |
| push, and every other change | `403 view_only`, nothing stored |
| `GET /v1/shops/{shopId}/people` | yes |
| the owner's lists (`GET .../staff`, `GET /v1/devices`, the owner's seller list) | `403 forbidden` |
| `GET /v1/device/sellers` | `403 view_only`: it holds the seller PIN hashes, and nobody sells on a viewer's phone |
| `phoneLetter` | `null`, see "Invoice number" |
| the owner's calls about viewers (`/v1/viewers…`) | `GET` is `403 forbidden`, the others are `403 view_only` |
| `GET /v1/viewer-events` | their own events |
| `GET /v1/shops/{shopId}/changes` | yes, with `view_changes`; without the `cost` rows when the owner's switch is off |
| recovery code | their own, as an owner has one (see "A viewer's recovery code") |

**`view_only`** (`auth/errors/view_only.json`): any request with a viewer's token that is not a read (`GET`, `HEAD`, `OPTIONS`) is `403 {"error": "view_only"}`, whatever the endpoint and before the body is looked at, so a push is refused whole and not record by record. The client does not retry it, does not sign out, and never queues a record for a viewer. Six calls about their own account are open to them: `login`, `change-pin`, `refresh`, `logout`, `recover-owner-pin` and `new-recovery-code`. `register-shop` is not. Only `new-recovery-code` needs the access token; send none on the other five. A live one does no harm there, but an expired one is `401 unauthorized` before the call is looked at, for every role, also on `refresh` (the refresh token is not used up by it).

**`knownRoles`** on `login`, `change-pin` and `recover-owner-pin`: an optional array of the role names the app has screens for, such as `["owner", "salesperson", "viewer"]`. Send it always. It is read only for a viewer: when it does not hold `viewer` (absent, null, empty or other names), the answer is `403 {"error": "app_update_required"}` (`auth/errors/app_update_required.json`), so an older app never opens another person's screens for them.
- Only after the PIN or the recovery code was right, and before `pin_change_required`. A wrong one is `401 invalid_credentials` with or without the field.
- Nothing is kept: no session, no phone, no changed PIN, no used-up recovery code, and it is not counted as a wrong try.
- Names the server does not know are ignored. Owners and salespersons are never refused for it, so older apps keep working. `refresh` does not take it.

**`GET /v1/shops/{shopId}/people`** (`auth/people.json`): `[{ id, name, role, removed }]`, the owner first, for the owner and the viewers of the shop; a salesperson, or another shop, is `403 forbidden`. It has a name for every `actorId` and `soldBy` a record of the shop can hold: the owner, the salespersons and the sellers, also removed ones. `removed` is `true` for someone who is not in this shop now, which includes a person moved to another shop. No phone number, date or PIN state. Viewers are not in it: no record names them. Never refused by a plan.
- Not in it, so show such an id without a name: an id with no account on this server (after a server wipe, a restore push brings back the records of people who were not added again), a person of another owner's shop named by a restored record, and a person removed before the server recorded removals (migration V8) of whom no record is stored.

### The owner's calls
For the owner of the account, with their access token. `{viewerId}` is the `userId` that adding gave, the `id` in the list.

| Call | Body | Answer | Fixture |
|---|---|---|---|
| `POST /v1/viewers` | `{name, phone, tempPin, seesProfit}` | `201 {"userId"}` | `auth/viewer-add.json` |
| `GET /v1/viewers` | – | `200 [{id, name, phone, seesProfit, addedAt, lastSeenAt}]`, the viewers there are now, by name | `auth/viewers.json` |
| `POST /v1/viewers/{viewerId}/sees-profit` | `{seesProfit}` | `204` | `auth/viewer-sees-profit.json` |
| `POST /v1/viewers/{viewerId}/reset-pin` | `{tempPin}` | `204`; ends their sign-ins | `auth/viewer-reset-pin.json` |
| `POST /v1/viewers/{viewerId}/remove` | none | `204`; ends their sign-ins and their access to every shop at once | `auth/viewer-remove.json` |

- **Adding** makes them a viewer of every shop the owner has. A shop added later is theirs too, at their next refresh. They sign in with the temp PIN and choose their own, as a salesperson does. `seesProfit` left out is `true`.
- **At most 5** at a time, on every plan: the sixth is `403 limit_reached`. Removed ones do not count, and viewers never count as salespersons. Adding is also limited to 30 tries an hour per owner (`429 too_many_attempts`).
- **Adding again**: the phone number of a viewer this owner removed brings the same account back, with the name, temp PIN and switch of this call. Any other number that has an account is `409 phone_in_use`, whoever's it is.
- **`lastSeenAt`** is their latest sign-in or refresh, so it can be about 15 minutes behind; `null` when they never signed in since they were added.
- **Refusals:** a salesperson `403 forbidden`; a viewer `403 forbidden` on the list and `403 view_only` on the rest; an id that is not a viewer of this owner now, another owner's viewer included, `404 not_found`; a wrong field `400 invalid_<field>` (`invalid_viewerId` for an id that is no UUID).
- **Plan:** all of it needs `manage_viewers`, else `403 not_in_plan`; only removing is allowed on every plan. When an account falls to `free` its viewers stay: they can still sign in and look (with the rights above), and the owner can still remove them. `GET /v1/viewers` is refused then; the ids are in `GET /v1/viewer-events`.
- Removing does not block their phones. To block one, use `/v1/devices/{id}/revoke` or `/remove` while they are still a viewer.

### The switch (`seesProfit`)
With it off:
- `capabilities` has no `view_profit`, from their next refresh or sign-in (`auth/refresh-viewer-no-profit.json`). `planCapabilities` does not change: that is the owner's plan.
- pull leaves out every cost a salesperson does not get either, from `data`, `payload` and `fieldClock`, in any spelling: the item cost, the cost at sale and the unit cost of a stock arrival. It counts from the next pull, also with an access token from before the switch.
- the lines (`items_json`) of a transaction of kind `expense` also come without `unitPricePesewas` and `total_amount`, in any spelling: there they are what the shop paid. A line keeps its name, its quantity and every other field. The app must be able to show such a line without a price.
- everything else still comes: sales with their prices (a sale line's `unitPricePesewas` and `total_amount` are the selling price), expenses with their own total, supplier payments and suppliers. Money spent is therefore complete, and an expense for stock still shows what was paid in all.

**`profitSwitchAt`** is in every session reply of a viewer (`login`, `change-pin`, `refresh`, `recover-owner-pin`) and of nobody else: epoch ms, the time the switch last changed, else the time they were added (again). Setting the switch to what it is already does not move it.

**What the app must do when it changes.** Keep `profitSwitchAt` with the shops' records and compare it with the one in each session reply. The same: nothing to do. Another one, or none kept yet:
- **`view_profit` is not in `capabilities`:** delete every cost stored on the phone, or delete the shops' records and load them anew. The server cannot take back what the phone already has.
- **`view_profit` is there:** load every shop anew, from `since=0`. A record that was pulled without its cost is not sent again by itself: the cursor is past it. This is also the case when the switch went off and on again between two refreshes: the rights are as they were, but records pulled in between have no cost.
- Keep the new `profitSwitchAt` only when that is done, so an interrupted load is done again.
- `view_profit` can also come and go with the plan. Pull does not change then, so there is nothing to load.

`GET /v1/viewer-events` is not needed for this (corrected 30 Dec 2026): it is there for the viewer to read.

### What was done is kept: `GET /v1/viewer-events`
`auth/viewer-events.json`: `[{ id, viewerId, viewerName, kind, byName, at }]`, newest first, the last 200. A viewer gets their own; an owner gets those of all their viewers, removed ones included; a salesperson gets `403 forbidden`. On every plan. No call changes or deletes one.

| `kind` | The owner … |
|---|---|
| `added`, `added_again` | added them, or added them back after removing them. The switch is on unless a `profit_off` with the same `at` stands next to it |
| `profit_on`, `profit_off` | changed the switch. Setting it to what it is already writes nothing |
| `pin_reset` | gave them a new temp PIN |
| `phone_blocked` | blocked a phone they are signed in on (`/v1/devices/{id}/revoke`). Also written when the phone itself was not blocked, because someone of another owner uses it too, and only their sign-in there ended |
| `phone_removed` | removed such a phone for good (`/v1/devices/{id}/remove`) |
| `removed` | removed them |

`viewerName` and `byName` are the names at that time. Show an unknown `kind` as "changed", never fail on it.

**Told when they are out.** For a viewer `removed_from_shop` also has `removedByName` and `removedAt` (`auth/errors/removed_from_shop_viewer.json`), and `device_revoked` also has `byName` and `at` (`auth/errors/device_revoked_viewer.json`): on sync, on refresh, on `GET /v1/viewer-events`, and at sign-in after the right PIN or recovery code. A wrong PIN never tells anything. `device_revoked` comes without the two when the phone was blocked by another owner, or before the server kept who did it, so treat them as optional. For owners and salespersons both answers are what they were.

### Price and cost changes: `GET /v1/shops/{shopId}/changes?after=0&limit=500`
`auth/changes.json`: `{ changes: [{ n, kind, thing, thingId, name, levelName, old, new, byId, byName, at, receivedAt }], next, hasMore }`, oldest first. For the owner and the viewers of the shop, with `view_changes`: without it in the plan `403 not_in_plan`. A salesperson, or another shop, is `403 forbidden`. No call changes or deletes a row. Nothing is known from before the server had this (migration V30).

| `kind` | `thing` | `old` and `new` (pesewas) |
|---|---|---|
| `price` | `item` | the item's own price (`defaultPricePesewas`); null: it had none |
| `cost` | `item` | the item's cost, in any spelling; null: not set |
| `level_price` | `item` | the item's price at the level `levelName`; null: none there, so the item's own price counts. `thingId` is the item, not the `itemPrice` record |
| `deleted`, `restored` | `item` or `customer` | both null |

- **Paging:** `after` is 0 the first time, then the `next` of the answer before; go on while `hasMore` is true. `limit` is at most 500. An empty page can have a higher `next`, as in a pull. `next` is not the pull cursor: keep the two apart, both per shop.
- **The switch off:** a viewer gets no `cost` row at all, and `next` moves on past them. It is read at every call. When it is on again (another `profitSwitchAt`), read the changes anew from `after=0`.
- **Who:** `byId` and `byName` are the account signed in on the phone that sent the change, never a seller chosen on a shared phone: the seller is on sales only. `name`, `levelName` and `byName` are the names at that time, and `name` can be null.
- **When:** `at` is the time on the phone, `receivedAt` the time the server got it. A phone that was offline sends later, so rows are in the order they arrived, not of `at`.
- **One row for each change of the stored value.** No row for: a new item and the level prices that come in the same push; a value that is the same, or that loses against a newer one; a repeated push; names, stock, settings, customer levels and archived levels. Show an unknown `kind` as "changed", never fail on it.
- **A restore push leaves rows by the same rule:** one for each stored value it really changes, with the owner who sent it as `byId`, whatever `actorId` the record has. What was not stored yet leaves none, a first level price of a stored item included, so a restore after a server wipe is silent as long as each record comes back in one piece.
- No customer's phone number is in it, only the name.

### A viewer's recovery code
Their own, as an owner has one, with the same fields and limits. The owner of the account never sees it and is not needed for it.
- `change-pin` from a temp PIN always gives one, the first time and after every reset by the owner: `recoveryCode`, shown once (`auth/change-pin-viewer.json`). Until then the code they had before a reset still works.
- `needsRecoveryCode` is in their session replies, `new-recovery-code` gives a new one for their PIN, and `recover-owner-pin` takes it (`auth/recover-viewer-pin.json`; send `knownRoles`). After a recovery all their other sign-ins have ended.
- A removed viewer cannot use it: the right code is `403 removed_from_shop`. After being added again they get a new one, and the old one does not work.
- Support does not reset a viewer's PIN: the owner does.

**Asked by the app only:** `view_all_shops` and `upload_stock`. The server never refuses anything for want of them. (`view_changes` is asked by the server for `GET /v1/shops/{shopId}/changes`, and by the app for the rest it shows: pull is not limited by it.) For `upload_stock` it cannot: a record from an uploaded stock list looks like any other `product` or `stockEvent`, so the app alone decides who may upload, and the server checks only what such a record always needs (`edit_items`, `count_stock`, `set_costs`).

**Order of going live.** (1) The server with this change and its migration. (2) Wait until no instance of the old revision runs. (3) The app that knows the role and sends `knownRoles`. (4) Only then the first viewer. The old revision runs on the new database as long as no viewer exists; it does not know the role, so once there is one, do not go back to it. The same holds for the calls about viewers (migrations V28 and V29, which only add): the revision before them runs on the new database, but it does not know the switch (it would send costs to a viewer who may not see them), gives a shop added meanwhile no viewers and keeps no events. V30 (`thing_change`) only adds a table: the revision before it runs on the new database, but a price or cost changed through it is not kept, and its session replies have no `profitSwitchAt`.

## Price levels
Every shop has exactly one base level, made by the server with the shop (and for every older shop). Its price is the item's own price (`defaultPricePesewas`), its `name` is `null` (the app shows its own word), and it is never renamed, archived or deleted. Its id is made from the shop's id, so a shop registered again after a wipe gets the same one; read it from the pull, never work it out. The server never computes a price: it stores what the app sends and checks the rules here. A record that breaks one is `invalid`, and the rest of the batch is stored.

| Record | Fields | Rules |
|---|---|---|
| thing `priceLevel` (`things/priceLevel.json`) | `name`, `isBase`, `sort` (whole number), `archivedAt` (epoch ms or null), `createdAt` | `name` is trimmed, 1 to 40 characters, no control character, and unique among the shop's levels that are not archived (upper and lower case are the same). At most 5 levels that are not archived, the base level included. Never a second `isBase: true`. Never deleted (`deletedAt`): archive it. On the base level only `sort` may change; its other fields may be sent again as they are |
| thing `itemPrice` (`things/itemPrice.json`) | `productId`, `priceLevelId`, `pricePesewas` (0 or more), `createdAt`, `deletedAt` | An item and a level of the shop, not the base level. One record per item and level: change the one that exists, never make a second. The two ids never change. `deletedAt` removes the price |
| thing `customer` (`things/customer.json`) | `priceLevelId`: the level a sale to this customer starts at, or null (the base level); `allowedPriceLevelIds`: the levels the customer may buy at besides the base level, or null | Levels of the shop. The list is optional, holds at most 20 ids, no id twice, and may hold archived levels. See "A customer's levels" |
| transaction `sale`, `installment_sale`, `installment_addon` (`events/transaction-price-level.json`, `events/transaction-price-level-mixed.json`) | `priceLevelId` in the payload; `priceLevelId` and `priceSource` on each line of `items_json` | Levels of the shop. `priceSource` is `level` (the level's own price), `fallback` (the level has no price for the item, so the base price) or `manual` (typed). `unitPricePesewas` stays the price charged |

- **A customer's levels** (owner, 28 Dec 2026). A customer may buy at more than one level, for example as a wholesaler and as a distributor. `priceLevelId` is the level a sale to the customer starts at; `allowedPriceLevelIds` lists the levels they may buy at besides the base level. A missing or null list means no extra level is listed: the app reads it as the base level plus `priceLevelId`, so records saved before keep their meaning. The server does not compare the two fields (they can arrive in separate edits; the app resolves them). The list merges like any other field: the whole array is one value and the last change wins.
- **Mixed lines** (owner, 28 Dec 2026). The lines of one sale may be at levels that differ from the sale's `priceLevelId` and from each other: some items at wholesale, others at distributor. This holds for a cash or MoMo sale, a credit sale, an instalment sale and an instalment add-on. Each line's level must be one of the shop's (archived accepted); an unknown level or another shop's on any line makes the whole sale `invalid`.
- **Fallback.** No `itemPrice` for an item at a level means the item's own price applies. The app works that out; nothing is stored for it.
- **Older apps.** Every new field on a customer, a sale or a line is optional. A sale or line without `priceLevelId` (or with null) was made at the base level, and one without `priceSource` has the source `level`. The server stores such a sale as sent, without filling the fields in, because events are immutable.
- **Archive.** An archived level still comes back on pull, so old sales can show its name. It is refused for a new item price, or for a customer change made at or after `archivedAt` (by the change's `at`) that would make it the customer's `priceLevelId`. Sending the stored `priceLevelId` again is accepted, and so is an archived id in `allowedPriceLevelIds`, so archiving a level never blocks a later edit of a customer. A sale, `installment_sale` or `installment_addon` that names an archived level of the shop, on the sale or on a line, is always accepted, whenever it was made and whenever it arrives: it is history of what happened, and a phone that has not heard of the archive never loses a sale. A level that is not the shop's is still `invalid`. A customer who has the level already keeps it.
- **Order.** Within a batch the server stores levels first and item prices last, so a new level may be sent with the sales and prices that name it. Across batches, send a level before anything that names it. Pull stays in `seq` order for all records, so a record can arrive before the level it names (an older customer or sale, after a level was changed): resolve names once `hasMore` is false.
- **Who.** `priceLevel` and `itemPrice` need `manage_price_levels` (owner only; a salesperson's push is `owner_only`, and their pull has both kinds). A customer's level needs `manage_customers`, like the customer's other fields. `change_sale_price_level` is asked by the app only: a sale's level may come from its customer, so the server cannot tell a hand switch and never refuses a sale for it.
- **Restore push.** The levels and items that records name are not looked up, and the limit of 5 is not checked, because the records were accepted before the wipe and may arrive in any order.

## Receipt identity
Four shapes (rules_global.receipt_identity):

**1. Shop details** on the `shop` thing (`things/shop.json`), next to `name`:

| Field | Type | Limit | Who writes | Who reads |
|---|---|---|---|---|
| `address` | string or null | 80 characters | owner only (`change_shop_settings`); a salesperson's push is `owner_only` | owner and salesperson, on pull |
| `phone` | string or null | 20 characters | owner only, as above | owner and salesperson, on pull |

- Both are optional. A shop that never had them pulls without the keys; read absent as null.
- The server trims spaces at both ends, and an empty or blank value becomes `null`. Characters are counted after trimming, as Unicode characters (an emoji counts as one). Over the limit, or a number, object or array, makes the shop change `invalid` and stores nothing from it.
- `phone` is the shop's number, stored as typed text. It has no country rule and no format check. It is not the owner's sign-in phone.
- They merge field by field like every shop field and go in the Settings save's shop change.

**2. Phone letter** in every session reply (register-shop, login, change-pin, recover-owner-pin, refresh) and in `POST /v1/shops`: each `shops[]` item has `phoneLetter`, one or two capital letters (`[A-Z]{1,2}`): `A` to `Z`, then `AA` to `ZZ`. It is this phone's letter in that shop (the `deviceId` the sign-in sent), for the owner and for a salesperson. For a viewer it is `null` (see "Invoice number").

```json
"shops": [{ "id": "…a1", "name": "Ama's Provisions", "role": "owner", "phoneLetter": "A", "shopCode": "K7M2" }]
"shops": [{ "id": "…a1", "name": "Ama's Provisions", "role": "owner", "phoneLetter": "AB", "shopCode": "K7M2" }]
```

(`auth/refresh.json` shows a two-letter one.)

- The server gives the letter at the phone's first sign-in or refresh for the shop: the next free letter, in the order `A`, `B` … `Z`, `AA`, `AB` … `AZ`, `BA` … `ZZ` (26 + 676 = 702 letters). Every new device identity (a reinstall, cleared site data, a new phone) takes a new letter, so a long-lived shop can pass `Z`. The phone that registers a shop gets `A`. For a shop that existed before 15 Dec 2026, the owner's most recently signed-in phone got `A`.
- The same phone gets the same letter on every later sign-in, from any account of the shop (a shared phone has one letter). One phone in two shops may have a different letter in each.
- Two phones of one shop never share a letter, also when they sign in at the same moment. A letter is never given again, even after its phone is removed or blocked.
- Save it per shop and use it offline. Read it again from every session reply.
- A 703rd phone of a shop is refused at sign-in: `403 {"error": "too_many_phones"}` (`auth/errors/too_many_phones.json`). Nothing is kept for that sign-in. Phones that already have a letter keep signing in.

**3. Shop code** in the same replies, next to `phoneLetter`: each `shops[]` item has `shopCode`, a string of exactly 4 characters from the 32-symbol alphabet `ABCDEFGHJKLMNPQRSTUVWXYZ23456789` (capital letters without `I` and `O`, digits `2` to `9`; never lowercase, `0` or `1`). It is the `{code}` of that shop's receipt numbers.

- Server-owned. The server picks it at random and a database rule makes it unique across all shops. It is the same for every phone and every role (owner and salesperson) of the shop.
- It never changes once given. A new shop gets it when it is created (`register-shop`, `POST /v1/shops`). A shop made before 15 Dec 2026 gets it at its first session reply after that (sign-in or refresh, of any role), and keeps it.
- The client cannot set it. It is not a field of the `shop` thing: a `shopCode` (or any other field) sent in a shop change does not touch it. Such a field is kept in the synced shop data like any other field the server does not know, and the owner-only rule still applies (a salesperson's shop push is `owner_only`).
- Save it per shop and use it offline. Read it from every session reply.

**4. Receipt number** in a `transaction` payload: `receipt_no`.

| Field | Type | Limit | Who writes | Who reads |
|---|---|---|---|---|
| `receipt_no` | string, or null or absent | 1 to 24 characters, `A`–`Z`, `a`–`z`, `0`–`9` and `-` only | the phone that saves the sale (owner or salesperson), in the payload, for example `"7QX2-A-0001"` or `"7QX2-AB-10000"` | owner and salesperson, on pull, exactly as sent |

- Sales made before have none: absent or `null` is fine.
- Any other character (space, `_`, `/`, accents, other scripts), an empty string, more than 24 characters, or a number, object or array makes the event `invalid`, and the rest of the batch is stored.
- The server does not build, check or make it unique. It plays no part in the cost stamp (decision 2). A salesperson's sale is stamped as before.
- Events are immutable. A retried push of the same sale with the same `receipt_no` is accepted. The same id with a different `receipt_no` is `conflict`.
- It is never written to the server's logs.

## Invoice number
A credit sale can carry `invoice_no` in its `transaction` payload, next to its `receipt_no` (decision 30, `events/transaction-credit-sale.json`).

| Field | Type | Limit | Who writes | Who reads |
|---|---|---|---|---|
| `invoice_no` | string, or null or absent | the same as `receipt_no`: 1 to 24 characters, `A`–`Z`, `a`–`z`, `0`–`9` and `-` only | the phone that saves the credit sale (owner or salesperson), for example `"INV-7QX2-A-0001"` | owner and salesperson, on pull, exactly as sent |

- **Format:** `INV-{code}-{letter}-{number}`. `{code}` and `{letter}` are the `shopCode` and `phoneLetter` of the receipt number. `{number}` is the phone's own invoice counter for that shop, separate from its receipt counter.
- **A viewer has no letter.** A viewer makes neither invoices nor receipts, so for them `shops[].phoneLetter` is `null` in the `login`, `change-pin` and `refresh` replies, and their sign-in uses up no letter. A letter the phone already has from an owner or a salesperson stays that phone's and is not given to another; the viewer still gets `null`. An owner or a salesperson who signs in on a viewer's phone later gets the phone's letter as always. The app must never build a number from a `null` letter.
- **A credit sale only.** The app gives no invoice number to any other transaction. The server does not check this.
- **Not unique, not checked.** The server does not build the number, does not check its format beyond the characters and the length, and has no unique rule for it, the same as `receipt_no`. Two phones of a shop do not clash because their letters differ.
- **Sales are immutable.** The number is taken when the credit sale is saved. It cannot be added to a sale already sent: the same id with an `invoice_no` added or changed is `conflict`. Older credit sales have none: absent or `null` is fine.
- A bad value makes the event `invalid`, and the rest of the batch is stored. The number is never written to the server's logs.

**First due date.** A credit sale can also carry `firstDueDate` in its payload (`events/transaction-credit-sale.json`): the first due date of the sale, a `yyyy-mm-dd` string like `dueDate`, for example `"2026-12-14"`.

- Optional. The app sends it on every credit sale that has a first due date: the first date of its instalment plan, or its plain due date (`dueDate` is then sent beside it, with the same value). Without a date the field is absent, and sales made before 25 Dec 2026 have none.
- NOT checked by the server, stored and returned as sent, to every role.
- The app's invoice reads it, so that its "Pay by" date never changes: a later payment or plan changes the debt, not the sale.

## Stock arrived fields
A `stockEvent` of kind `in` can carry three more payload fields (`events/stockEvent.json`, which shows a corrected line, the one record that can have all three). Each is optional, sent by the app, NOT checked by the server, and stored and returned as sent, to every role.

| Field | Type | When the app sends it |
|---|---|---|
| `deliveryId` | string, a UUID made by the phone | on every line of one Stock arrived save, the same id on each: it groups the lines of a delivery. A corrected line keeps the id of the line it replaces |
| `arrivedAt` | epoch milliseconds, a JSON integer | the start of the day the stock arrived, only when the chosen day is not today; `createdAt` stays the time of the save. A corrected line always has it: the old line's `arrivedAt`, or its `createdAt` when it had none |
| `correctionOf` | string, the id of the stock event it replaces | only on the new line that corrects one typed wrong. The old line is undone by its own event with `reversalOf`, which carries none of these fields |

- `correctionOf` is not a reversal field: the server does not look the id up, and it does not change which capability the event needs.
- The time rules (`future_time`, before 2020) do not apply to `arrivedAt`.
- Events sent without them stay as they are: absent is fine.

## Why access was lost
All `403`. The server reads the database at every call, so the phone hears the reason on every later call, not only the first. The body is the code, a plain English `message`, and for `moved_shop` the shop the person belongs to now:
```json
{"error": "moved_shop", "message": "The owner moved you to another shop.", "toShopId": "…b2", "toShopName": "Kumasi Branch"}
```

| Code | Meaning | Sync (push, pull) | Refresh | Sign-in (login, change-pin) |
|---|---|---|---|---|
| `device_revoked` (`auth/errors/device_revoked.json`) | the owner removed or blocked this phone | yes | yes | yes (also recover-owner-pin, register-shop) |
| `removed_from_shop` (`auth/errors/removed_from_shop.json`) | the owner removed the person, who belongs to no shop now | yes | yes | only after a correct PIN; a wrong PIN stays `401 invalid_credentials`, the same as an unknown number |
| `moved_shop` (`auth/errors/moved_shop.json`) | the person now belongs to another shop of the same owner | yes, to the old shop, also with a later token that no longer lists it | no: `200` with the new shop | no: `200` with the new shop |

- Order when several apply: `removed_from_shop`, then `device_revoked`, then `moved_shop`. Removing a salesperson also blocks their own phones; the phone still hears `removed_from_shop`. Removing a viewer blocks none.
- **For a viewer** the first two also say who did it and when: `removedByName` and `removedAt`, `byName` and `at` (see "Owner (view only)"). For everyone else the bodies are exactly as above.
- A refused push stores nothing from the batch.
- A shop that was never the person's stays `403 forbidden`. A refresh token that is only expired, signed out or reused stays `401 invalid_refresh`.
- What the phone does: `removed_from_shop` and `device_revoked` sign out and show the message; `moved_shop` refreshes (or signs in again) and switches to `toShopId`.
- The plan refusals `not_in_plan` and `limit_reached` are unchanged (`{"error": "<code>"}` only).

## Phones not seen for 30 days
`GET /v1/devices` (`auth/devices.json`) leaves out a phone whose `lastSeenAt` is more than 30 days old, blocked ones included. Always listed, however old: the phone making the call, and a phone where someone of the owner's shops still has a live sign-in (a refresh token neither revoked nor expired). The optional query `includeOld` (default `false`) set to `true` lists the old ones too; a removed phone (below) stays off either way. Items have the same shape. Nothing is deleted, and revoke and remove work by id on a phone that is not listed.

## Removing a phone
`POST /v1/devices/{id}/remove`, no body → `204` (`auth/device-remove.json`). Owner only (a salesperson gets `403 {"error": "owner_only"}`), capability `manage_staff`, never refused by a plan. Revoke (`POST /v1/devices/{id}/revoke`) only blocks a phone; remove also takes it off the owner's lists for good:
- The sessions of the owner's shops' users on that phone end at once (refresh `403 device_revoked`; an access token still unexpired gets `403 device_revoked` from sync and `403` from the phone's seller list).
- The phone is blocked for good: any sign-in on it (login, change-pin, recover-owner-pin, register-shop) is `403 device_revoked` (`auth/errors/device_revoked.json`). Adding a removed salesperson back (decision 9) never unblocks a removed phone, even one their removal blocked first.
- It is no longer shared in the owner's shops, and its seller lists are emptied there (sellers flagged on the server, never deleted, so a sale made on it earlier still pulls with its `soldBy`).
- `GET /v1/devices` no longer lists it, now or after a later sign-in attempt. A phone that was only revoked still shows, with `revokedAt` set.
- Calling it again is `204` and changes nothing. A phone no user of the owner's shops ever signed in on (a salesperson the owner removed counts as the owner's) is `404 not_found`.
- When someone outside the owner's shops also signed in on the phone it is `409 {"error": "device_in_other_shops"}` (`auth/errors/device_in_other_shops.json`) and nothing changes, for anyone. The owner may still revoke it, which ends only their own people's sessions there.

Example. Before, `GET /v1/devices` lists two phones, one revoked earlier:
```json
[
  {"id": "…d1", "name": "Tecno Spark 10", "revokedAt": null, "shared": true, "sellerCount": 2, "…": "…"},
  {"id": "…d2", "name": "Itel A70", "revokedAt": 1796025600000, "shared": false, "sellerCount": 0, "…": "…"}
]
```
After `POST /v1/devices/…d1/remove` → `204`, the list is:
```json
[
  {"id": "…d2", "name": "Itel A70", "revokedAt": 1796025600000, "shared": false, "sellerCount": 0, "…": "…"}
]
```
and a sign-in on `…d1` answers `403 {"error": "device_revoked"}`. Each item keeps the shape of `auth/devices.json`.

## Capabilities and plans
`capabilities.json` is the machine-readable copy of this section: the list, the role table, the limit names, the reasons and the record kind mapping. The PWA copies it.

**Capabilities** (33): `sell`, `take_debt_payment`, `view_today`, `view_today_spent`, `view_owed`, `manage_customers`, `delete_records`, `add_manual_debt`, `correct_debts`, `view_items`, `edit_items`, `set_costs`, `receive_stock`, `count_stock`, `record_expenses`, `view_suppliers`, `view_reports`, `view_profit`, `manage_staff`, `manage_shops`, `change_shop_settings`, `acknowledge_attention`, `choose_palette` (change the app's colour look), `choose_export_look` (change the look of exported reports), `invoices` (issue an invoice for a credit sale), `manage_price_levels` (add, rename and archive price levels, set item prices per level), `change_sale_price_level` (switch a sale's price level by hand), `view_all_shops` (see all shops together), `view_changes` (see who changed what), `manage_viewers` (add and remove viewers), `upload_stock` (upload a stock list), `record_returns` (record a return), `undo_returns` (undo a return). An unknown name is a no. Sign in, sign out and Today's selling on this phone are never gated.

**Roles:** an owner has all 33. A salesperson has `sell`, `take_debt_payment`, `view_today`, `view_owed`, `manage_customers`, `view_items`, `receive_stock` (exactly what they could do before capabilities), `invoices` and `record_returns`. A viewer has nine, all to look and none to change: `view_today`, `view_today_spent`, `view_owed`, `view_items`, `view_suppliers`, `view_reports`, `view_profit`, `view_all_shops`, `view_changes` (see "Owner (view only)").

`invoices` is asked by the app only, like the two looks: no record kind needs it, and the server never refuses a sale because it carries an `invoice_no`. Every plan allows it, `free` included.

**Plans** (one per owner account, covering all the owner's shops and salespersons; a salesperson's plan is the plan of the owner of their shop). A plan is data in the `plans` table: `planId`, the capabilities it allows (`"all"` or a list) and its limits (whole numbers; a missing limit is no limit). Effective capabilities = role capabilities AND plan capabilities. `sell`, `take_debt_payment` and `manage_staff` are never removed by a plan. Plans now: `pilot` (everything, no limits; every account has it), `free` (every capability except `view_reports`, `view_profit`, `set_costs`, `choose_palette`, `choose_export_look`, `view_changes` and `manage_viewers`; `max_salespersons` 1, `max_shops` 1; on it the server refuses with `not_in_plan` only a new or changed cost on a product or stock arrival, while a record that re-sends its unchanged cost is accepted and sale cost snapshots are never refused) and `paid` (a placeholder equal to pilot, nobody on it). An owner whose `plan_ends_at` has passed has `free` as the effective plan, at once and without deleting anything. Limits: `max_salespersons` and `max_shops` are enforced; `history_days`, `max_items` and `max_customers` are reserved names, not enforced. A plan change counts on the server at once and reaches the phone at its next sign-in or refresh. Data already made is never deleted by a plan change; only new actions are refused.

**Session reply** (register-shop, login, change-pin, recover-owner-pin, refresh), next to `role` (kept for older phones):
- `capabilities`: list of names the person has now, in the order above.
- `limits`: object of the plan's limits that are set, such as `{"max_shops": 1}`; `{}` for `pilot`.
- `planCapabilities`: list of names the shop owner's plan allows, before the role is applied, in the order above (all 33 for `pilot`). The same for a viewer.
- `planId`: the plan of the owner, such as `"pilot"`.
- `profitSwitchAt`: only for a viewer, absent for everyone else (see "The switch").

`capabilities` and `planCapabilities` answer two questions. `capabilities`: may this person do it (role AND plan)? `planCapabilities`: does the shop's plan allow it at all? It is the same list for the owner and every salesperson of the shop, so a salesperson's phone can tell whether to show the shop's look, although no salesperson has `choose_palette` or `choose_export_look`. Never use it to decide what the person may do.

**Refusals.** The role is checked first, so a salesperson still gets `owner_only` for an owner's record; the plan comes after.
- Push: a record whose capability the plan lacks is rejected with reason `not_in_plan`, in the normal 200 push reply like `owner_only` and `invalid_actor`. A record no capability covers (an unknown transaction type) is owner only and never refused by a plan.
- Add a salesperson and add one again (`POST /v1/shops/{shopId}/staff`): `403 {"error": "limit_reached"}` when the owner already has `max_salespersons` salespersons across all their shops (`auth/errors/limit_reached.json` shows the shape). `manage_staff` is never removed by a plan, so this is never `not_in_plan`.
- Add a shop (`POST /v1/shops`): `403 {"error": "not_in_plan"}` without `manage_shops` (`auth/errors/not_in_plan.json`); `403 {"error": "limit_reached"}` when the owner already owns `max_shops` shops (`auth/errors/limit_reached.json`).
- The shared-phone owner endpoints (see "Shared phone") need `manage_staff`, which a plan never removes, so they are never refused with `not_in_plan`.
- Same status and body as `owner_only` on those endpoints. The other staff and device endpoints (list, remove, move, reset PIN, devices, revoke, remove a phone) are never refused by a plan, so an owner can always take access away. Pull is not gated by capability. With `pilot` nothing is ever refused.

## Shared phone
The phone stays signed in as ONE salesperson account of the shop. The people who sell on it are salespersons of the same shop (the signed-in one included, if the owner lists them) chosen from the phone's seller list. Everything here is per phone (the `deviceId` in the access token) and per shop.

**Owner** (owner of the shop, capability `manage_staff`, which a plan never removes, so never `not_in_plan`). The phone must have a salesperson of the shop signed in on it, else `404 not_found`. Endpoints and fixtures:
- `GET /v1/shops/{shopId}/devices/{deviceId}/sellers` (`auth/shared-phone.json`): `{deviceId, shopId, shared, sellers: [{userId, name, pinSet}]}`, the sellers on the list now. Never a hash.
- `POST .../shared` `{shared}` (`auth/shared-phone-set.json`). Switching it off keeps the sellers and their PINs; the phone stops asking. Sales already tagged keep `soldBy`. Switching on needs `manage_staff`; switching off works on any plan.
- `POST .../sellers` `{userId}` (`auth/seller-add.json`): a salesperson of the same shop, else `404 not_found`. No PIN yet: they cannot be chosen until the owner sets one. Adding a removed seller again puts them back with no PIN.
- `POST .../sellers/{userId}/remove` (`auth/seller-remove.json`), any plan. The seller leaves the list the phone and the owner get, and their seller PIN is cleared (`pinVersion` goes up), so the phone stops offering them. The server keeps that they were on the list: a sale they made before and the phone sends later is still accepted (see `soldBy` below).
- `POST .../sellers/{userId}/pin` `{pin}` (`auth/seller-pin-set.json`): 4 digits (`400 invalid_pin`), set or reset. The server hashes it, never stores or logs the plain PIN, and raises `pinVersion`.
- A salesperson removed from the shop or moved to another shop leaves every seller list of the old shop the same way (added again, they start with no seller PIN).

**The phone itself** (any signed-in user of the shop on that phone; the device is the one in the token):
- `GET /v1/device/sellers?shopId=` (`auth/device-sellers.json`): `shared`, `pinHashing` and, only while shared, the sellers with `userId`, `name`, `pinSet`, `salt`, `hash` (null while no PIN), `pinVersion`, `iterations` (no `updatedAt` any more). Removed sellers are not in it. Read it at every sync: a change by the owner needs a connection and reaches the phone at its next read.
- `POST /v1/device/sellers/{userId}/pin` `{shopId, baseVersion, salt, hash}` (`auth/device-seller-pin.json`) → `200 {userId, pinVersion}`: a PIN the seller changed on the phone, as a NEW salt and hash the phone computed (the plain PIN never leaves the phone), and `baseVersion`, the seller's `pinVersion` the phone last downloaded. Only on a shared phone (`403 not_shared`, `auth/errors/not_shared.json`), for one of its sellers (`404 not_found`) whose first PIN the owner set (`409 seller_pin_not_set`). The PIN version decides, never a clock: when the server's `pinVersion` is not `baseVersion` (the owner set or reset the PIN since, or another change came first) the answer is `409 pin_version_conflict` (`auth/errors/pin_version_conflict.json`) and nothing changes; the phone downloads the list again (the owner's PIN is then the one that works) and the seller may change it again from there. When they match, the new salt and hash are kept and `pinVersion` goes up by one; the reply carries the new version. `400 invalid_baseVersion` when missing or negative. A `updatedAt` an older phone still sends is ignored. Rate limited like sign-in (`429 too_many_attempts`). POST, not PUT: CORS allows GET and POST only.

**Seller PIN hashing** (`shared-phone.json`): PBKDF2-HMAC-SHA256 over the 4 digits as UTF-8, 20 000 iterations, 16-byte random salt, 32-byte hash, salt and hash in standard base64 with padding (`btoa`). The phone checks the PIN itself, so it works offline; use WebCrypto (`deriveBits` with `PBKDF2`, `SHA-256`, 256 bits) or a plain JavaScript PBKDF2 where WebCrypto is missing (http during local testing). Check the code against the vectors in `shared-phone.json`. It is a convenience lock so nobody sells under another name, never an account PIN and not account security: with 10 000 PINs anyone holding the hash can find the PIN. 5 wrong tries = 1 minute wait, and the 5-minute idle lock, are on the phone.

**`soldBy` on records.** An event envelope field next to `actorId`: `{ id, shopId, deviceId, actorId, soldBy, type, ... }`, the seller's user id. `actorId` stays the signed-in account and the `invalid_actor` rule is unchanged. Allowed on transaction `sale`, `installment_sale`, `installment_addon`, `income`, `return`, `return_undo` and on `payment`; on any other record a non-null `soldBy` is `invalid`. Rules, checked against the pushing phone (the device in the token):
- Absent or null is always fine: the signed-in account sold. Old phones keep working.
- Equal to `actorId` is always fine, listed or not.
- Anyone else must be or ever have been on that phone's seller list in this shop. A sale a person really made is never lost: it is accepted after the owner removed them from the list, after they were removed from or moved out of the shop, and after shared was switched off. The phone offers only the sellers on the list now, so a removed seller cannot make new sales on it.
- Only a stranger (never on that phone's list in this shop: an unknown id, a person of another shop, another phone's seller) is rejected with `invalid_soldBy` ("This person was never on this phone's seller list."), in the normal 200 push reply like `invalid_actor`. A repeat of a record already accepted with the same content is accepted again.
- A removed salesperson's own phone stays blocked from sync as before: this rule is about the person named in `soldBy`, not the signed-in account.
- The role and plan checks are unchanged: a salesperson still cannot push owner-only kinds (`owner_only` comes first).
Pull returns `soldBy` on every event (`null` when absent). See `batches/shared-phone-sale.json`.

## Returns
A return (2.5.0) is money and goods going back on one sale. It is a new event, `transaction` with `payload.type` `return`; the sale is never edited. Undoing it is another new event, `payload.type` `return_undo`. See `events/transaction-return.json` and `events/transaction-return-undo.json`.

**Never a reversal.** Neither may carry `reversalOf` (envelope or payload), `reversalOfTransactionId` or `reversalOfCollectionId`: with any of them set the record is `invalid`. The sale is named by `saleId`.

**`return` payload:**

| Field | Rule |
|---|---|
| `saleId` | the id of the sale event, a UUID |
| `lines_json` | a JSON string holding a list of 1 to 200 line objects (below) |
| `offDebtPesewas` | taken off what the customer owes; whole, 0 or more |
| `paidBackPesewas` | money handed back; whole, 0 or more |
| `paidBackMethod` | `cash` or `momo`; required when `paidBackPesewas` is above 0, else absent, null or one of the two |
| `customerId`, `debtId` | UUIDs, required when `offDebtPesewas` is above 0 |
| `amountPesewas` | optional; the app sends `offDebtPesewas + paidBackPesewas`; when present whole, 0 or more, and not compared with the two |
| `signedAmountPesewas` | exactly minus `offDebtPesewas` (0 when nothing comes off a debt), so balances move as everywhere |

**A line** of `lines_json`: `lineIndex` (its position in the sale's `items_json`, whole, 0 or more), `productId` (a UUID, or null for a line without an item, such as "Other amount"), `quantityMilli` (whole, 1 to 1,000,000,000, else `invalid_quantity`), `refundPesewas` (whole, 0 or more) and `destination`, `shelf` or `damaged` (required for an item; may be absent when `productId` is null). The `refundPesewas` of all lines add up to exactly `offDebtPesewas + paidBackPesewas`, else `invalid`.

**No costs.** A key with `cost` in its name, anywhere in a `return` or `return_undo` payload or its lines, is `invalid`. Profit is worked out from the cost on the sale's own line.

**`return_undo` payload:** `type`, `returnId` (the return's event id) and `saleId`, and no other field. It carries no money: the app leaves the undone return out of every figure.

**The server checks shape and rights only, never a business rule.** It does not look at the sale, at earlier returns, at the age of the sale or at any setting, so a return of too many pieces, an old sale or an unknown sale is accepted: the money has been handed back, and a refusal would lose the record of it. The same record is accepted again on a retry, and in a restore in any order, also before its sale. The app enforces the rules.

**Who may push:** `return` needs `record_returns` (owner and salesperson), `return_undo` needs `undo_returns` (owner only; a salesperson gets `owner_only`). `soldBy` is allowed on both. Every role that pulls receives both kinds as they were pushed.

**Settings.** The `shop` thing carries `returnsSalespersonsAllowed` (boolean; the app treats absent as `false`) and `returnsDays` (whole number; absent is 14). The server keeps and returns them like `requireItems`: pushed by the owner only, merged by field clock, not validated and not enforced.

## Rules
- Objects or arrays in known text fields make the sync record `invalid` (decision 27). The fields are customer `name` and `phone`, debt `customerName` and `phone`, product and supplier `name`, transaction `customer_name`, `customer_phone` and `note` (including expense notes), payment `customer_name`, and `name` in each `items_json` line. Null and missing fields keep their existing behavior.
- Money is integer minor units (pesewas). Every field whose name ends in `Pesewas` or `_pesewas`, plus `total_amount` and `installmentAmount`, must be an integer or null, at any depth, including in every line inside `items_json`. Otherwise the record is rejected (`non_integer_money`). Such a field holding more than 10^12 pesewas, or less than minus 10^12, is rejected `invalid` (decision 23). In a transaction of type `sale`, `installment_sale` or `installment_addon`, a line of `items_json` with a negative `total_amount` or `unitPricePesewas` is rejected `invalid` too. An `items_json` that is not a string holding a JSON array of objects is `invalid`. A record with the character U+0000 in any key or text, at any depth and inside the lines of `items_json` (also written `\u0000` there), is `invalid` for that record only (decision 24); a name with it in the sign-in endpoints is `400 invalid_<field>`.
- Item lines (a line in `items_json` whose `productId` is not null) need `quantityMilli`, a JSON integer from 1 to 1,000,000,000 in thousandths of the unit (2.5 kg is `2500`), and `unit`, a non-empty string. Otherwise the record is rejected (`invalid_quantity`). These quantity and unit checks apply only to lines with a `productId`. The app calculates the totals (decision 2 Dec 2026).
- A line may carry `subtitle`, optional free text (for example `"From Sell"` on "Other amount"). The server does not read or check it.
- Times (`createdAt`, `updatedAt`, `deletedAt`, a debt's `planStartedAt`, a thing change's `at`, field-clock `t`, pulled `receivedAt`) are epoch milliseconds in device time, as JSON integers (`1796025600000`). An ISO string, a decimal or a value before 2020 (seconds sent by mistake) is `invalid`. Not more than one day (86 400 000 ms) ahead of the server, else `future_time`. A thing change's `at`, which orders the field-by-field merge, is stored as at most 2 minutes ahead of the server's clock (decision 21): the record is accepted, but a phone with a fast clock cannot make its values beat every later real edit. Event times are stored as sent.
- **Device-only data is never expected.** The customer's Ghana Card number and the drawn signature strokes stay on the device and are not part of any record. If a record arrives carrying a field named like them (a name containing `ghanaCard` or `stroke`, any case or separator, at any depth), the server strips it, counts it in `sync.push.cache.stripped` (field tag `ghanaCardNumber` or `signatureStrokes`) and keeps the record. A `signature` event with strokes is the exception: it is `invalid` (see below).
- Ids are UUIDs (v7) made on the device. JSON is camelCase except the names in decision 2.

## Push: `POST /v1/sync/push` (bearer token)
```json
{ "deviceId": "uuid", "batchId": "uuid", "shopId": "uuid", "events": [], "things": [] }
```
`restore` (optional, `true` or `false`, default `false`) marks the owner's restore push (see "Restore push"); anything but a JSON boolean or `null` is 400. Without it, or with `false`, nothing below changes. At most 200 records and 256 KB per batch, counted on the body after any gzip request encoding is undone, otherwise 413 `batch_too_large`. In production the server also stops reading any request body at 300 KB (`quarkus.http.limits.max-body-size`, decompressed size): a body that far over may be answered with a bare 413 or by closing the connection, so a client treats a network error on a push of that size like any other failed push (the app never sends one: batches are cut at 200 records and 256 KB). A missing or invalid token is 401 `{"error": "unauthorized"}`; a `shopId` not in the token is 403 `{"error": "forbidden"}`. Push and pull also check the database: a removed salesperson gets 403 `removed_from_shop`, a moved one 403 `moved_shop` (for the old shop) and a blocked device 403 `device_revoked`, at once, even with a token that has not expired (see "Why access was lost"). On a 403 `forbidden` the client refreshes its token and reads `shopIds` again. A shop that was never registered (`POST /v1/auth/register-shop` or `POST /v1/shops`) is 404 `{"error": "shop_not_registered"}` for the whole batch: a push never creates a shop. While another push of the same shop is being stored, a push is answered at once with `503 {"error": "busy"}` and the header `Retry-After: 2` (`auth/errors/busy.json`): nothing of the batch is stored, and the client sends the same batch again later, as after any server error. It is never a reason to sign out or to drop a record.

Event: `{ id, shopId, deviceId, actorId, soldBy, type, v, createdAt, reversalOf, payload: {...} }`. `soldBy` is optional (see "Shared phone"). `actorId` must be the signed-in user's id, else the record is rejected (`invalid_actor`), except in the owner's restore push (see "Restore push"); a thing change need not carry one, but if it does the same rule applies. Records made before sign-up pass because the phone's id becomes the user id (decision 6). Immutable. A repeat with identical content is accepted. Different content under an existing id is rejected (`conflict`).

A `signature` payload is `{ targetType, targetId, method, source }`: `targetType` is `transaction` or `debt` and `targetId` is that record's id. It never holds the drawn strokes or any image; a payload with a field named like them (`strokes`, `image…`, `…png`, `…svg`, `dataUrl`, at any depth) or a `data:` URL value is `invalid`. See `events/signature.json`.

Thing change: `{ id, shopId, kind, deviceId, at, changes: { field: value } }`. Merged field by field: the later `(at, deviceId)` wins, and an exact tie goes to the larger JSON value text. `deletedAt` is a field like any other, so a tombstone beats older updates, and only a newer explicit `deletedAt: null` restores a record. `updatedAt` is worked out by the server (the latest `at` over all fields). A debt's plan-start fields (`planStartDueDate`, `planStartCarryPesewas`, `planStartedAt`, `planStartAfterId`) are ordinary fields, merged one by one like the rest. Cache fields are stripped (and counted in a metric), not rejected: customer `totalDebtPesewas`; debt `amountPesewas`, `status`, `installmentsRemaining`, `totalInstallments`, `installmentPaymentCarryPesewas`, `nextDueDate`, `isInstallmentPlan` (and the old `total_owed`); product `onHandMilli`.

A `shop` thing is the shop's own record, and its `id` must be the batch's `shopId`; with any other id it is rejected `invalid` (decision 22), also in a restore push.

A shop thing can carry `address` and `phone`, the shop's details for the receipt (see "Receipt identity"). A transaction can carry `receipt_no` (same section), and a credit sale also `invoice_no` (see "Invoice number").

A shop thing can carry `requireItems`, the optional JSON boolean for “Salespeople must add items” (`things/shop.json`). The app treats an absent value as `false`. Only the owner can push this setting. Both owners and salespeople receive it on pull, and it merges by field clock. The server stores and syncs the setting without enforcing it on sales. An otherwise valid sale without items is accepted even if the shop's current value is `true`.

A shop thing can carry `appPalette` (the app's colour look) and `exportLook` (the look of exported reports), both optional: a short key each, such as `"mint"` or `"plain"`, or null, which clears it. Text of 1 to 32 characters without control characters, stored as sent; anything else makes the shop change `invalid`. Only the owner can push them (a salesperson's push is `owner_only`), and every role receives them on pull. The server does not know the keys and never refuses a look because of the plan (no `not_in_plan` for `choose_palette` or `choose_export_look`): the app hides a look that `planCapabilities` does not allow.

Response:
```json
{ "acceptedIds": ["uuid"], "rejected": [{ "id": "uuid", "reason": "conflict" }], "cursor": 123 }
```
Reasons: `invalid`, `shop_not_allowed`, `shop_mismatch` (record shop is not the batch shop), `unknown_type`, `unknown_kind`, `future_time`, `non_integer_money`, `invalid_quantity`, `invalid_actor`, `invalid_soldBy` (see "Shared phone"), `owner_only` (see "What a salesperson may push"), `not_in_plan` (see "Capabilities and plans"), `conflict`.
`cursor` is the shop's latest seq after the batch. It is for information only: **the client never moves its pull cursor to the push cursor**, or records other devices pushed in between are skipped for good. Only a pull response moves the pull cursor.

### Restore push
After a server wipe (decision 16) the owner's phone holds records of every actor of the shop: salesperson sales, sellers no list knows any more, costs. A normal push would refuse them (`invalid_actor`, `invalid_soldBy`, `not_in_plan`). The phone sends them with `"restore": true` on the same `POST /v1/sync/push`, in ordinary batches. See `batches/restore-push.json`.

- **Owner of that shop only.** A salesperson gets `403 {"error": "owner_only"}` for the whole batch (`auth/errors/owner_only.json`) and nothing is stored. A removed person, a blocked phone, a moved person and a missing token get exactly what a normal push gets (`removed_from_shop`, `device_revoked`, `moved_shop`, `401`).
- **Skipped in a restore only:** `actorId` may be any well-formed UUID, not only the signed-in user's (a thing change's too); `soldBy` is not checked against any seller list; the plan is not checked (`set_costs` included), because the records were made legitimately before the wipe.
- **Unchanged:** batch size and byte limits, times (`future_time`, before 2020), money, `items_json` and quantities, signatures, the record shop, the conflict rule (same id with different content is `conflict` and the stored record stays), per-field merge of things, device-only and cache fields. A repeat with identical content is accepted again, from the same or another phone: each id is stored once, and pull returns each once, in seq order.
- **Records keep their original `actorId`** (and `deviceId`, `soldBy`). The server never rewrites them to the owner.
- **A restore that changes a stored price or cost, or deletes or brings back a stored item or customer, leaves a row** like any other push (see "Price and cost changes"). Records the server does not hold yet leave none. The changes the server had kept before a wipe are gone, and a restore does not bring them back.
- Each restore call that is not refused as a whole writes one row to the server's audit table (`OWNER_RESTORE_PUSH`: shop, owner, the device of the token, time, and how many records were received, accepted and refused). No record contents. A refused call writes none.

### What a salesperson may push
An owner may push everything (within the plan). A viewer may push nothing: the whole batch, a restore push too, is `403 view_only` (see "Owner (view only)"). A salesperson may push only what is in this table; anything else is rejected with `owner_only`. Each record kind needs a capability (`capabilities.json`, `recordKinds`); a salesperson may push a record when the capabilities it needs are theirs. The mapping lives in `RolePermissions.java`.

| Record | Salesperson |
|---|---|
| transaction `sale`, `installment_sale`, `installment_addon` | yes, if no amount is negative |
| transaction `income`, `payment` (debt payments) | yes, if the amount is not negative and `signedAmountPesewas` is not positive |
| `reminder`, `signature` | yes |
| `stockEvent` kind `in` (Stock arrived) | yes, if `signedQuantityMilli` is above 0 and there is no cost |
| thing `customer`, `debt` | yes, except deleting, restoring a tombstone, or changing the `customerId` of a stored debt (decision 26) |
| transaction `expense` (money spent, stock on credit), `supplier_payment` | no |
| transaction `manual_debt`, `debt_adjustment`, `income_reversal` | no |
| transaction `return` (see "Returns") | yes; whether the app offers it is the shop's `returnsSalespersonsAllowed` |
| transaction `return_undo` | no |
| `stockEvent` kind `count`, `adjust` | no |
| `attentionAck` | no |
| thing `product` (prices and everything else), `supplier`, `shop`, `priceLevel`, `itemPrice` | no |
| any event with `reversalOf`, `reversalOfTransactionId` or `reversalOfCollectionId` set | no |
| any owner-only field (listed under Pull) | no. In an event `null` is fine: a salesperson's sale line may carry `cost_at_sale_pesewas: null`. In a thing change even `null` is refused, because it would clear the owner's value |

## Pull: `GET /v1/sync/pull?shopId=&since=0&limit=500`
```json
{
  "events": [{ "id": "", "shopId": "", "deviceId": "", "actorId": "", "soldBy": null, "type": "", "v": 1, "createdAt": 1796025600000, "receivedAt": 1796025601234, "reversalOf": null, "payload": {}, "seq": 1 }],
  "things": [{ "id": "", "shopId": "", "kind": "", "data": {}, "fieldClock": { "name": { "t": 1796025600000, "d": "" } }, "updatedAt": 1796025600000, "deletedAt": null, "seq": 2 }],
  "cursor": 2,
  "hasMore": false,
  "latestSeq": 2,
  "serverEpoch": "d695592c-8110-4848-b799-c4838037ac38"
}
```
`latestSeq` is the highest `seq` stored for the shop, 0 when it has no records (a registered shop always has its base price level). It is on every pull answer, also an empty page, and does not depend on `since`, `limit` or the role (in the middle of a long pull it is above `cursor`). `latestSeq < since` means the phone's cursor is not from this server's data (a server reset): pull again from `since=0`. See `batches/pull-latest-seq.json`.

`serverEpoch` is the database's public UUID. Every pull page returns it, including an empty page. All shops share it. It survives an app restart and changes when a wiped database is initialized again. Save it alongside each shop's cursor. If a pull returns a different epoch from the one saved with that cursor, discard the page and pull the shop again from `since=0`, even when `latestSeq >= since`. Older apps can ignore the field.

Both lists are in `seq` order, and tombstones are included. Store `cursor` per shop and pass it as `since` next time; keep pulling while `hasMore` is true. Never set it from a push response. A successful push or pull updates the device's last seen time (the device in the token), at most once every 5 minutes.

The owner-only names below are compared without case, underscores or dashes, in the push refusal and in the pull hiding alike: `unit_cost_pesewas`, `UnitCostPesewas` and `unitCostPesewas` are one field (decision 25).

A `salesperson` pull hides owner-only data (the list lives in `OwnerOnly.java`): product `cost_price_pesewas` (and `costPricePesewas`); `cost_at_sale_pesewas` in every line of a transaction's `items_json` (the string is parsed, the key removed, and re-serialised; lines without it come back unchanged); stockEvent `unitCostPesewas`; shop `paystackPayoutNumber` and `paystackPayoutNetwork`. Not delivered at all, but the cursor still moves past them: `attentionAck` events, transactions whose `payload.type` is `expense` (money spent, stock on credit) or `supplier_payment`, and `supplier` things (decision 19). A page may therefore come back with no records and a higher `cursor`; keep pulling while `hasMore` is true as usual. The owner's pull, and the owner's restore push, are unchanged. The shop's `momoReceivingNumber` and `momoReceivingNetwork` stay visible. So a salesperson's own sale lines come back without cost; the owner's device estimates profit for such lines from the product's cost.

A `viewer` pull is the owner's pull with one difference: shop `paystackPayoutNumber` and `paystackPayoutNetwork` are left out of `data` and `fieldClock`, in any spelling (decision 34). Costs, `attentionAck`, expenses, supplier payments and suppliers are in it. While the owner's switch for that viewer is off, the cost fields left out for a salesperson are left out for them too, and the line price and line total in an expense's `items_json` (see "The switch").
