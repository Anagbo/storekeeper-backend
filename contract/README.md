# contract/

Shared JSON fixtures for sync. This folder is the source of truth. The backend tests
read it from the test classpath as `contract/...` (mapped in `pom.xml`), and the PWA
(`storekeeper-light`) copies the files into its own tests, so both sides agree on the
wire format and the merge rules.

- `events/` – one file per event type (`transaction`, `payment`, `reminder`, `signature`, `stockEvent`, `attentionAck`).
- `things/` – one file per thing kind (`product`, `customer`, `supplier`, `debt`, `shop`).
- `batches/` – scenarios: a merge of two devices, a tombstone against an older update, cache fields that get stripped.

Payload fields are examples. The server stores payloads as JSON and only checks money
fields. Ids are fixed, so tests replace them (and `shopId`) with fresh ones before
pushing.

## Rules
- Money is integer minor units (pesewas). Every field whose name ends in `Pesewas` or `_pesewas`, plus `total_amount` and `installmentAmount`, must be an integer or null, at any depth, including in every line inside `items_json`. Otherwise the record is rejected (`non_integer_money`). An `items_json` that is not a string holding a JSON array of objects is `invalid`.
- Times (`createdAt`, `updatedAt`, `deletedAt`, a thing change's `at`, field-clock `t`, pulled `receivedAt`) are epoch milliseconds in device time, as JSON integers (`1796025600000`). An ISO string, a decimal or a value before 2020 (seconds sent by mistake) is `invalid`. Not more than one day (86 400 000 ms) ahead of the server, else `future_time`.
- Ids are UUIDs (v7) made on the device. JSON is camelCase.

## Push: `POST /v1/sync/push` (bearer token)
```json
{ "deviceId": "uuid", "batchId": "uuid", "shopId": "uuid", "events": [], "things": [] }
```
At most 200 records and 256 KB (after gzip) per batch, otherwise 413. A `shopId` not in the token is 403.

Event: `{ id, shopId, deviceId, actorId, type, v, createdAt, reversalOf, payload: {...} }`. Immutable. A repeat with identical content is accepted. Different content under an existing id is rejected (`conflict`).

Thing change: `{ id, shopId, kind, deviceId, at, changes: { field: value } }`. Merged field by field: the later `(at, deviceId)` wins, and an exact tie goes to the larger JSON value text. `deletedAt` is a field like any other, so a tombstone beats older updates, and only a newer explicit `deletedAt: null` restores a record. `updatedAt` is worked out by the server (the latest `at` over all fields). Cache fields are stripped (and counted in a metric), not rejected: customer `totalDebtPesewas`; debt `amountPesewas`, `status`, `installmentsRemaining`, `totalInstallments`, `installmentPaymentCarryPesewas`, `nextDueDate` (and the old `total_owed`); product `onHandMilli`.

Response:
```json
{ "acceptedIds": ["uuid"], "rejected": [{ "id": "uuid", "reason": "conflict" }], "cursor": 123 }
```
Reasons: `invalid`, `shop_not_allowed`, `shop_mismatch` (record shop is not the batch shop), `unknown_type`, `unknown_kind`, `future_time`, `non_integer_money`, `conflict`.
`cursor` is the shop's latest seq after the batch. It is for information only: do not move the pull cursor to it, or records from other devices may be skipped.

## Pull: `GET /v1/sync/pull?shopId=&since=0&limit=500`
```json
{
  "events": [{ "id": "", "shopId": "", "deviceId": "", "actorId": "", "type": "", "v": 1, "createdAt": 1796025600000, "receivedAt": 1796025601234, "reversalOf": null, "payload": {}, "seq": 1 }],
  "things": [{ "id": "", "shopId": "", "kind": "", "data": {}, "fieldClock": { "name": { "t": 1796025600000, "d": "" } }, "updatedAt": 1796025600000, "deletedAt": null, "seq": 2 }],
  "cursor": 2,
  "hasMore": false
}
```
Both lists are in `seq` order, and tombstones are included. Store `cursor` per shop and pass it as `since` next time.

A `salesperson` pull hides owner-only data (the list lives in `OwnerOnly.java`): product `cost_price_pesewas` (and `costPricePesewas`); `cost_at_sale_pesewas` in every line of a transaction's `items_json` (the string is parsed, the key removed, and re-serialised; lines without it come back unchanged); stockEvent `unitCostPesewas`; shop `paystackPayoutNumber` and `paystackPayoutNetwork`. `attentionAck` events are not delivered at all, but the cursor still moves past them. The shop's `momoReceivingNumber` and `momoReceivingNetwork` stay visible. So a salesperson's own sale lines come back without cost; the owner's device estimates profit for such lines from the product's cost.
