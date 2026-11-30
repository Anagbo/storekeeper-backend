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
- Money is integer minor units (pesewas). Any field whose name ends in `Pesewas`, at any depth, must be an integer or null.
- Times are ISO-8601 instants in device time (`2026-11-30T08:00:00Z`). Not more than one day ahead of the server.
- Ids are UUIDs (v7) made on the device. JSON is camelCase.

## Push: `POST /v1/sync/push` (bearer token)
```json
{ "deviceId": "uuid", "batchId": "uuid", "shopId": "uuid", "events": [], "things": [] }
```
At most 200 records and 256 KB (after gzip) per batch, otherwise 413. A `shopId` not in the token is 403.

Event: `{ id, shopId, deviceId, actorId, type, v, createdAt, reversalOf, payload: {...} }`. Immutable. A repeat with identical content is accepted. Different content under an existing id is rejected (`conflict`).

Thing change: `{ id, shopId, kind, deviceId, at, changes: { field: value } }`. Merged field by field: the later `(at, deviceId)` wins, and an exact tie goes to the larger JSON value text. `deletedAt` is a field like any other, so a tombstone beats older updates, and only a newer explicit `deletedAt: null` restores a record. `updatedAt` is worked out by the server (the latest `at` over all fields). Cache fields (`customer.totalDebtPesewas`, `debt.status`, `debt.installmentPaymentCarryPesewas`, `product.onHandMilli`) are stripped, not rejected.

Response:
```json
{ "acceptedIds": ["uuid"], "rejected": [{ "id": "uuid", "reason": "conflict" }], "cursor": 123 }
```
Reasons: `invalid`, `shop_not_allowed`, `shop_mismatch` (record shop is not the batch shop), `unknown_type`, `unknown_kind`, `future_time`, `non_integer_money`, `conflict`.
`cursor` is the shop's latest seq after the batch. It is for information only: do not move the pull cursor to it, or records from other devices may be skipped.

## Pull: `GET /v1/sync/pull?shopId=&since=0&limit=500`
```json
{
  "events": [{ "id": "", "shopId": "", "deviceId": "", "actorId": "", "type": "", "v": 1, "createdAt": "", "receivedAt": "", "reversalOf": null, "payload": {}, "seq": 1 }],
  "things": [{ "id": "", "shopId": "", "kind": "", "data": {}, "fieldClock": { "name": { "t": "", "d": "" } }, "updatedAt": "", "deletedAt": null, "seq": 2 }],
  "cursor": 2,
  "hasMore": false
}
```
Both lists are in `seq` order, and tombstones are included. Store `cursor` per shop and pass it as `since` next time. A salesperson never receives owner-only fields (product cost price).
