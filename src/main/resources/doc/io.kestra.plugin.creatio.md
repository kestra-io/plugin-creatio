# How to use the Creatio plugin

Read and write [Creatio](https://www.creatio.com) CRM records from a flow through the [Creatio OData 4 API](https://academy.creatio.com/docs/developer/integrations_and_api/data_services/odata/overview). A typical use is reverse ETL: take rows produced by a warehouse query (`fetchType: STORE`) and upsert them into Creatio.

## Authentication

Every task and trigger needs `baseUrl`, the URL of the Creatio instance. Keep credentials in [secrets](https://kestra.io/docs/concepts/secret), and share the connection properties across tasks with [plugin defaults](https://kestra.io/docs/workflow-components/plugin-defaults).

- **OAuth 2.0 client credentials** (default): set `identityServiceUrl`, `clientId` and `clientSecret` (secret). `identityServiceUrl` is the value of the `OAuth20IdentityServerUrl` system setting in Creatio; create the OAuth client in Creatio too. Requests run as the technical user linked to that client, so its permissions limit what the tasks can read and write. No refresh token is issued: a new token is requested after a `401`.
- **Forms authentication**: set `username` and `password` (secret), without `clientId`. Mostly useful for on-site installations where the Identity Service is not deployed. The plugin sends the CSRF header named after the cookie Creatio returns (`CRT_CSRF`, or `BPMCSRF` on Creatio 8.3.1 and earlier). A `403` usually means an invalid CSRF value.

`odataPath` defaults to `/0/odata`, used by .NET Framework instances; instances on .NET usually serve `/odata`.

## OData version

`odataVersion` is `V4` by default. Set `V3` to use the legacy OData 3 service, on every task and on the trigger, with the same authentication:

- `odataPath` then defaults to `/0/ServiceModel/EntityDataService.svc`; set it only if your instance serves the service elsewhere.
- `entity` stays the plain name (`Contact`); the plugin requests `ContactCollection`. A name that already ends with `Collection` is used as is.
- Responses are Atom XML. Values are converted to the same types as with `V4` (numbers, booleans, `null`; `Edm.DateTime` values come back as ISO-8601 UTC strings such as `2026-01-01T10:00:00Z`). Entities fetched with `expand` are not part of the returned rows.
- There is no `$batch`: `Create`, `Update`, `Delete` and `Upsert` send one request per row. `chunkSize` only groups the rows of the `Upsert` lookup and of `errorMode`, and `errorMode` applies per row (`CONTINUE` records the failed row, goes on and ends the task in `WARNING`, `FAIL` stops at the first failed row of the chunk and fails the task).
- Write your own `filter` and `orderBy` in OData 3 syntax: `substringof('Acme', Name)` instead of `contains(Name, 'Acme')`, `Id eq guid'...'`, `ModifiedOn ge datetime'2026-01-01T00:00:00'`. The plugin generates these literals itself for `Upsert` lookups and for the trigger watermark.
- Creatio does not document `$batch`, XML shapes, literals or OAuth for the OData 3 service. The plugin follows standard OData 3 behavior; these points are checked against a real instance by `CreatioODataV3IT` and may need adjusting. Lookup columns keep the names you pass (for example `AccountId`); the OData 3 naming is unverified.

## Tasks

All entity tasks take `entity`, the OData collection name (standard like `Contact`, or custom like `UsrMyObject`).

- `Query`: reads records with `filter`, `select`, `expand`, `orderBy` and `top`. Paging uses `$top`/`$skip` (`pageSize` up to 20,000, Creatio's limit per response) and always sorts by `Id` last. `fetchType` is `FETCH`, `FETCH_ONE`, `STORE` or `NONE`; prefer `STORE` for large results.
- `Upsert`: takes `from` (inline rows or a `kestra://` ION file), `keyFields` and an optional `mapping` (source column to Creatio column). OData has no upsert by key, so each chunk does one `$filter` lookup, then a `$batch` with `PATCH` for existing records and `POST` for new ones. The column types are read once per run from `$metadata`, so text keys are quoted and GUID, date-time and numeric keys are not (without `$metadata`, the type is guessed from the value). Rows with a missing key, an ambiguous key or a duplicate key in the same chunk are reported as failed, never written.
- `Create`, `Update`, `Delete`: write rows (`from`, with an `Id` per row for `Update`) or `ids` (`Delete`) through `$batch` (one request per row with `V3`).

Write tasks share `errorMode` (`FAIL` stops at the first chunk with an error, `CONTINUE` processes everything and records the rows of a chunk whose request failed as failed, except for authentication errors; the task then ends in `WARNING` instead of `SUCCESS`) and `chunkSize` (at most 100, the `$batch` limit). They output the counts and `failedRows`, an ION file with each failed row, its HTTP status and its error message.

## Triggers

- `Trigger`: polls an entity every `interval` (default `PT5M`) for records whose `watermarkField` (default `ModifiedOn`) moved past the watermark stored in the namespace KV Store. The first poll only records the current time. A poll delivers at most `maxRecords` (default 1,000); the rest comes with the next poll. Outputs: `rows` or `uri`, and `size`.
