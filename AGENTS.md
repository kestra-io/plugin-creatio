# Kestra Creatio Plugin

## What

- Reads and writes Creatio CRM records over the Creatio OData 4 API, or OData 3 with `odataVersion: V3`, under `io.kestra.plugin.creatio`.
- Tasks: `Query`, `Upsert`, `Create`, `Update`, `Delete`. Trigger: `Trigger` (polling).

## Why

- Lets a scheduled flow push warehouse rows into Creatio (reverse ETL) or read records, without a separate sync tool or hand-written HTTP calls.

## How

### Architecture

Single-module plugin, package `io.kestra.plugin.creatio`. No infrastructure dependency: tests use WireMock.

- `AbstractCreatioTask` holds the connection properties (`baseUrl`, `odataVersion`, `odataPath`, OAuth or forms credentials, HTTP `options`); `AbstractEntityTask` adds `entity`; `AbstractWriteTask` adds `errorMode` and `chunkSize`.
- `CreatioConnection` (package-private) authenticates (OAuth client credentials, or forms login with the `CRT_CSRF`/`BPMCSRF` header), sends requests with one re-auth on 401 and bounded retries on 429/503, and redacts secrets from errors. It is created per run and never kept. Protocol specifics are delegated to an `ODataDialect`.
- `ODataDialect` (package-private, picked by the `ODataVersion` enum) owns what differs between the two services: default `odataPath`, collection naming, record key syntax, Accept/Content-Type headers, response parsing (rows and next-page link), error messages, `$filter` literals and the write strategy. `ODataV4Dialect` is the original behavior (`/0/odata`, JSON, `$batch`). `ODataV3Dialect` uses `/0/ServiceModel/EntityDataService.svc`, appends `Collection` to the entity, keys as `Collection(guid'...')`, `guid''`/`datetime''`/`M`/`L` literals, and sends one request per row instead of a `$batch` (`errorMode` applies per row). `AtomFeed` parses its Atom XML into the same Java types as the JSON read (XXE-safe).
- `ODataPager` pages with `$top`/`$skip`, sorted by `Id` last, and follows the next-page link (`@odata.nextLink`, or `link rel="next"` in OData 3) only when present, on the same origin as `baseUrl`.
- `BatchRequestBuilder` builds and parses JSON `$batch` payloads (at most 100 sub-requests), used by the V4 dialect; `WriteSession` tallies results and writes the failed-rows ION file for both dialects.
- `EdmMetadata` reads column types from `$metadata`; `ODataFilter` builds `$filter` literals from them (guessing from the value only as a fallback) and normalizes key values; `RowSink` implements the fetch types.
- `Trigger` keeps its watermark in the namespace KV Store (key `creatio_watermark_<flowId length>_<flowId>_<triggerId>`).

### Key Plugin Classes

- `io.kestra.plugin.creatio.Query`
- `io.kestra.plugin.creatio.Upsert`
- `io.kestra.plugin.creatio.Create`
- `io.kestra.plugin.creatio.Update`
- `io.kestra.plugin.creatio.Delete`
- `io.kestra.plugin.creatio.Trigger`

### Project Structure

```
plugin-creatio/
├── src/main/java/io/kestra/plugin/creatio/
├── src/test/java/io/kestra/plugin/creatio/   (WireMock tests; CreatioIT and CreatioODataV3IT need CREATIO_* env vars)
├── build.gradle
└── README.md
```

## Local rules

- Base the wording on the implemented packages and classes, not on template README text.
- Behaviors the Creatio docs do not confirm (GUID/date-time `$filter` literals, failed `$batch` sub-response shape, and for OData 3 the Atom shapes, literals, per-row write answers, `$metadata` and OAuth) are marked `unverified against Creatio docs` in tests and covered by `CreatioIT` (OData 4) and `CreatioODataV3IT` (OData 3, also needs `CREATIO_ODATA3=true`).

## References

- https://kestra.io/docs/plugin-developer-guide
- https://kestra.io/docs/plugin-developer-guide/contribution-guidelines
- https://academy.creatio.com/docs/developer/integrations_and_api/data_services/odata/overview
