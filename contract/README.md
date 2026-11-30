# contract/

Shared JSON fixtures for sync: example push requests and responses, pull responses,
and merge cases (input records plus the expected merged result).

This folder is the source of truth. The backend tests read the fixtures from here, and
the PWA (`storekeeper-light`) copies them into its own tests, so both sides agree on the
wire format and the merge rules. Money in every fixture is integer pesewas.

Empty for now; fixtures arrive with the sync endpoints.
