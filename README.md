# Data Airlock — Data Ingestion & Quality Gateway

![Version 1.1.0](https://img.shields.io/badge/version-1.1.0-blue.svg)
![Java 17+](https://img.shields.io/badge/Java-17%2B-blue.svg)
![Spring Boot 3.3.4](https://img.shields.io/badge/Spring%20Boot-3.3.4-brightgreen.svg)
![Docker Ready](https://img.shields.io/badge/Docker-ready-blue.svg)
![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)

Production-ready multi-module Spring Boot platform that acts as a **data
airlock**: it ingests JSON, CSV, XML, and uploaded files, validates payloads
against registered JSON Schemas, quarantines bad data instead of persisting it,
writes every accepted record to PostgreSQL and a transactional outbox, and
exposes analytics, chunked export, quarantine replay, outbox dead-letter
management, retention cleanup, and Prometheus metrics.

## What's New in v1.1.0

- **Sequence-backed IDs (`V5`).** `persisted_record` and `outbox_event` switched from
  `IDENTITY` to `SEQUENCE` generators (`allocationSize = 50`), enabling real
  Hibernate 6 JDBC batch inserts and batched ID allocation.
- **Lock-free outbox relays (`SKIP LOCKED`).** `OutboxRepository` selects due
  PENDING rows with `FOR UPDATE SKIP LOCKED`, so multiple relay instances can
  poll and publish in parallel without contending on the same rows.
- **PostgreSQL JSONB filtering (`V6`).** Flyway V6 converts
  `persisted_record.payload` to `JSONB` and adds the `idx_record_payload_gin`
  GIN index on PostgreSQL. `GET /api/v1/records` now supports paired
  `payloadKey` / `payloadValue` top-level payload filtering; PostgreSQL uses
  `payload @> jsonb_build_object(...)` so the GIN index applies, while H2 keeps
  `TEXT` and uses a deterministic in-memory fallback.
- **Load and chaos tooling.** Added the k6 load-testing suite under
  `load-tests/` and the standalone chaos data producer CLI at
  `tools/data-producer/producer.py`.
- **Lean core module.** `module-01-core` now contains only the actively used
  `Sorter` algorithms; the unused collection classes and their tests were
  removed.

## What It Does

- Ingests JSON, CSV, XML, and uploaded files through `/api/v1/ingest/*`
- **Validates** payloads against a JSON Schema registry; rejected records land in
  **quarantine** (`422`) and never reach the database, outbox, or in-memory mirror
- Persists every accepted record to **PostgreSQL via JPA + Flyway** (the primary
  source of truth)
- Mirrors recent records into a **bounded in-memory store**
  (`app.inmemory.max-records`, FIFO eviction) for low-latency reads
- Writes each ingest to a **transactional outbox** and, when Kafka is enabled,
  publishes to the `dataops-raw-ingest` topic
- Supports **managed record deletion** with a `RECORD_DELETED` outbox event and
  immediate cache/in-memory invalidation
- Supports **time-based retention** (`APP_RETENTION_DAYS`) with a scheduled purge
- Exposes **RBAC** via three API keys (admin / writer / reader)
- Runs **analytics against the database** with Caffeine caching
- Exports records in **chunks** as JSON, CSV, or a custom binary stream
- Operates quarantine replay/discard and the outbox dead-letter queue
- Ships with Swagger/OpenAPI, actuator health, **Prometheus metrics**, and Docker
  Compose support

## Stack

- Java 17+
- Spring Boot 3.3.4 (Spring Web, Spring Data JPA, Spring Security)
- PostgreSQL + Flyway (primary source of truth); H2 for dev and tests
- Caffeine (analytics and schema caches)
- Jackson / Jackson XML
- springdoc OpenAPI
- Micrometer + Actuator + Prometheus
- Apache Kafka (optional, KRaft, disabled by default)
- networknt JSON Schema Validator
- Testcontainers (Docker-gated integration tests)
- Docker / Docker Compose
- Aspect-Oriented Programming (AOP)

## Architecture Overview

**Ingestion and the quality gate.** `IngestionService` validates each payload
against the JSON Schema registered for its `(source, type)` pair before any
write. Pairs without an active schema are pass-through, so existing sources keep
working unchanged. A rejected payload is stored in `quarantined_record` in its
own transaction and the caller receives `422 Unprocessable Entity` with the
quarantine id and validation issues — nothing reaches `persisted_record`, the
outbox, or the in-memory mirror.

**Storage.** `PersistenceService` writes records to PostgreSQL through
`JpaRecordRepository`. Flyway owns the schema (migrations `V1`–`V6`, including
`outbox_event`, lineage/idempotency columns, `data_schema`, `quarantined_record`,
sequence-backed IDs, and PostgreSQL JSONB/GIN payload indexing) and Hibernate
runs in `validate` mode so it never mutates the schema. `InMemoryStorageService`
is a bounded real-time mirror of recent writes and is never the system of record.

**Analytics.** `AnalyticsService` queries the database for `countBySource`,
`countGroupedBySource`, `countGroupedByType`, and recent records. Results are
cached with Caffeine under `analytics-stats` and `analytics-sorted`;
`PersistenceService` evicts those caches on every save and delete so analytics
stay consistent with the database.

**Export.** `FileExportService` streams `/json`, `/csv`, and `/binary` exports in
chunks of `app.export.chunk-size` so large result sets never buffer in memory.

**Outbox and Kafka (optional).** When `APP_KAFKA_ENABLED=true`,
`KafkaDataProducer` publishes each outbox event to `dataops-raw-ingest` and
`OutboxRelayService` polls PENDING rows, awaits broker acknowledgement, and flips
them to `PUBLISHED`/`FAILED`. A background job purges old PUBLISHED rows. When
Kafka is disabled (the default), `NoOpKafkaProducer` handles the path and no
broker traffic is produced, but the outbox table is not written for ingestions.

**Lineage and idempotency.** `CorrelationIdFilter` reads `X-Request-ID` (or
generates one), puts it in the SLF4J MDC as `correlationId`, echoes it in the
response, and persists it with the record so the same id rides along to the
Kafka record header. Send `Idempotency-Key` on `POST
/api/v1/ingest/json|xml|file` to make a retry safe: the first call returns
`201`, a replay with the same `(X-Source, Idempotency-Key)` returns `200` plus
`X-Idempotent-Replay: true`, with no duplicate row or outbox event. `X-Source`
overrides the default source (`api`, or `file-upload` for multipart). CSV/file
batches share one generated `batch_id`, and every record carries a deterministic
`content_hash` (SHA-256 over `source + type + canonical JSON`).

**Managed deletion.** `DELETE /api/v1/records/{id}` removes the row and, in the
same transaction, stages a `RECORD_DELETED` outbox event when Kafka is enabled.
It then evicts the record/analytics caches and removes the record from the
in-memory mirror on a best-effort basis. A missing or non-numeric id returns
`404`; success returns `204`.

**Retention.** `RetentionCleanupService` deletes records whose `ingestedAt` is
older than the configured window. Retention is disabled by default
(`app.retention.days <= 0` is a no-op), runs hourly, evicts read caches only when
rows were actually deleted, logs the count, and increments the
`dataops.records.retention.purged` counter.

## RBAC

Three API keys are supported; each is sent **only** in the `X-API-Key` header
(query-parameter keys are rejected) and compared in constant time.

| Key property | Environment variable | Role | Access |
|---|---|---|---|
| `app.security.api-key` | `API_KEY` | `ROLE_PLATFORM_ADMIN` | Everything: ingest, read, delete, schemas, quarantine, outbox |
| `app.security.writer-api-key` | `WRITER_API_KEY` | `ROLE_INGEST_WRITER` | `POST /api/v1/ingest/**` only |
| `app.security.reader-api-key` | `READER_API_KEY` | `ROLE_DATA_READER` | `GET` on records, analytics, exports, schemas |

Rules enforced by `SecurityConfig`:

- Unauthenticated: `/actuator/health`, `/actuator/info`, `/actuator/prometheus`,
  `/swagger-ui/**`, `/swagger-ui.html`, `/v3/api-docs/**`
- `POST /api/v1/ingest/**`: `INGEST_WRITER` or `PLATFORM_ADMIN`
- `GET /api/v1/records/**`, `GET /api/v1/analytics/**`,
  `GET /api/v1/storage/export/**`, `GET /api/v1/schemas/**`: `DATA_READER` or
  `PLATFORM_ADMIN`
- Everything else under `/api/**` (record deletion, quarantine, schema writes,
  outbox): `PLATFORM_ADMIN`

A missing/unknown/blank key, or the placeholder `change-me`, returns `401`. A
valid key with an insufficient role returns `403` with the platform JSON error
envelope. The app refuses to boot in non-`dev`/`local`/`test` profiles without
`API_KEY`.

## Quick Start

### Local

A non-empty admin key is **required** at startup outside of the
`dev`/`local`/`test` profiles:

Windows:

```powershell
$env:API_KEY = "your-secret-key"; .\run.bat
```

Linux / macOS / Git Bash:

```bash
export API_KEY="your-secret-key"
./run.sh
```

Maven Wrapper:

```bash
export API_KEY="your-secret-key"   # Windows PowerShell: $env:API_KEY = "your-secret-key"
./mvnw -pl dataops-platform-monolith spring-boot:run
```

Example calls:

```bash
# Admin key: ingest (the writer key could also be used here)
curl -H "X-API-Key: your-secret-key" \
     -H "Content-Type: application/json" \
     -H "X-Source: demo" \
     http://localhost:8080/api/v1/ingest/json \
     -d '{"value":42}'

# Admin key: read
curl -H "X-API-Key: your-secret-key" http://localhost:8080/api/v1/records
```

For local-only experimentation you can start the app with the `dev` profile and
skip the admin key (writer/reader keys remain optional):

```bash
SPRING_PROFILES_ACTIVE=dev ./mvnw -pl dataops-platform-monolith spring-boot:run
```

### Docker Compose

Standard startup (PostgreSQL-backed, Kafka disabled):

```bash
export API_KEY="your-secret-key"
docker compose up -d
```

Kafka-enabled startup (KRaft broker, no Zookeeper):

```bash
APP_KAFKA_ENABLED=true docker compose --profile kafka up -d
```

The compose file adds a `pg_isready` healthcheck to `postgres` and starts
`dataops-monolith` only after Postgres is healthy. The `kafka` service runs under
the `kafka` profile on port `9092`, and the monolith wires
`SPRING_KAFKA_BOOTSTRAP_SERVERS` to `kafka:9092` by default.

Or with plain Docker (H2-backed, for local experimentation):

```bash
docker build -t dataops-platform .
docker run --rm -p 8080:8080 -e API_KEY="your-secret-key" \
  -e SPRING_DATASOURCE_URL=jdbc:h2:file:/app/data/dataops dataops-platform
```

## Configuration

| Property | Environment variable | Default | Purpose |
|---|---|---|---|
| `app.security.api-key` | `API_KEY` | — | Admin key (`ROLE_PLATFORM_ADMIN`); required outside dev profiles |
| `app.security.writer-api-key` | `WRITER_API_KEY` | blank | Ingest-only key (`ROLE_INGEST_WRITER`) |
| `app.security.reader-api-key` | `READER_API_KEY` | blank | Read-only key (`ROLE_DATA_READER`) |
| `app.kafka.enabled` | `APP_KAFKA_ENABLED` | `false` | Enable the Kafka producer/relay and outbox writes |
| `app.retention.days` | `APP_RETENTION_DAYS` | `0` | Days of records to keep; `<= 0` disables retention |
| `app.retention.cron` | `APP_RETENTION_CRON` | `0 0 * * * *` | Purge schedule (6-field Spring cron) |
| `app.inmemory.max-records` | `APP_INMEMORY_MAX_RECORDS` | `10000` | In-memory mirror capacity |
| `app.export.chunk-size` | `APP_EXPORT_CHUNK_SIZE` | `500` | Rows per export chunk |
| `app.kafka.outbox.max-retries` | `APP_KAFKA_OUTBOX_MAX_RETRIES` | `3` | Relay attempts before `FAILED` |
| `app.kafka.outbox.publish-timeout-ms` | `APP_KAFKA_OUTBOX_PUBLISH_TIMEOUT_MS` | `5000` | Broker ack timeout |

## API Reference

All `/api/**` routes require `X-API-Key` as noted in the role column.

| Method | Path | Role | Description |
|---|---|---|---|
| POST | `/api/v1/ingest/json` | writer/admin | Ingest one JSON object |
| POST | `/api/v1/ingest/csv` | writer/admin | Ingest a CSV body (one record per row) |
| POST | `/api/v1/ingest/xml` | writer/admin | Ingest an XML body |
| POST | `/api/v1/ingest/file` | writer/admin | Ingest an uploaded file (multipart) |
| GET | `/api/v1/records` | reader/admin | Paginated, filterable record browse |
| GET | `/api/v1/records/by-source` | reader/admin | Paginated records for one source |
| GET | `/api/v1/records/{id}` | reader/admin | Fetch one record (`404` if absent) |
| DELETE | `/api/v1/records/{id}` | admin | Delete one record (`204`/`404`) |
| GET | `/api/v1/analytics/stats` | reader/admin | Counts by source and type |
| GET | `/api/v1/analytics/sorted` | reader/admin | Recent records ordered by time |
| GET | `/api/v1/storage/export/json` | reader/admin | Chunked JSON export |
| GET | `/api/v1/storage/export/csv` | reader/admin | Chunked CSV export |
| GET | `/api/v1/storage/export/binary` | reader/admin | Chunked binary export |
| PUT | `/api/v1/schemas/{source}/{type}` | admin | Create/update the schema (activates the quality gate) |
| GET | `/api/v1/schemas` | reader/admin | List registered schemas |
| GET | `/api/v1/schemas/{source}/{type}` | reader/admin | Fetch one schema (`404` if absent) |
| DELETE | `/api/v1/schemas/{source}/{type}` | admin | Deactivate a schema |
| GET | `/api/v1/quarantine` | admin | Paginated list of quarantined records |
| GET | `/api/v1/quarantine/stats` | admin | Counts by quarantine status |
| POST | `/api/v1/quarantine/{id}/replay` | admin | Replay against the current schema |
| DELETE | `/api/v1/quarantine/{id}` | admin | Discard a quarantined record |
| GET | `/api/v1/outbox/stats` | admin | Counts per outbox state |
| GET | `/api/v1/outbox/failed` | admin | Paginated dead-letter view (oldest first) |
| POST | `/api/v1/outbox/{id}/retry` | admin | Requeue one failed event |
| POST | `/api/v1/outbox/failed/retry` | admin | Requeue every failed event |

Operational endpoints:

- Swagger UI: `http://localhost:8080/swagger-ui.html`
- OpenAPI JSON: `http://localhost:8080/v3/api-docs`
- Health: `http://localhost:8080/actuator/health`
- Prometheus: `http://localhost:8080/actuator/prometheus`

### Ingest semantics

- `201 Created` with the persisted `DataRecord` for a new record
- `200 OK` with `X-Idempotent-Replay: true` when an `Idempotency-Key` replay hits
  an existing `(X-Source, Idempotency-Key)`
- `422 Unprocessable Entity` with `quarantineId` and `errors` when the payload
  violates the active schema; the record is quarantined, not persisted
- Batch endpoints report per-record results, including quarantined entries

### Quarantine workflow

1. Ingest a payload that violates the registered schema → `422` + `quarantineId`.
2. Inspect rows with `GET /api/v1/quarantine?source=...`.
3. Fix the payload/schema and `POST /api/v1/quarantine/{id}/replay`. A pass
   produces a normal persisted record and marks the row `REPLAYED`; a failure
   returns `422` and refreshes the stored issues.
4. `DELETE /api/v1/quarantine/{id}` marks a row `DISCARDED` (kept for audit).

## Records Query Contract (`GET /api/v1/records`)

Paginated, filterable browse of the persisted record set. Backed by
`JpaRecordRepository.findAll(Specification, Pageable)` — skip/limit and filter
predicates are all pushed down to SQL.

| Query param | Type | Required | Default | Notes |
|-------------|------|----------|---------|-------|
| `source`    | string | no | — | Exact match. Max 255 chars. |
| `type`      | string | no | — | Exact match. Max 50 chars. |
| `from`      | ISO-8601 instant | no | — | Inclusive lower bound on `ingestedAt`. Accepts any offset (`Z`, `+02:00`, etc.); normalised to UTC at the persistence boundary. |
| `to`        | ISO-8601 instant | no | — | Inclusive upper bound on `ingestedAt`. |
| `payloadKey` | string | no | — | Top-level JSON payload key for exact-match filtering. Must be paired with `payloadValue`. Allowed: letters, digits, `_`, `.`, `-`; 1..128 chars. Invalid/blank → 400. |
| `payloadValue` | string | no | — | Exact top-level JSON string value to match. Must be paired with `payloadKey`; max 255 chars. Invalid/over-length → 400. |
| `sortBy`    | string | no | `ingestedAt` | One of `ingestedAt`, `id`. Anything else → 400. |
| `sortDir`   | string | no | `desc` | One of `asc`, `desc`. Anything else → 400. |
| `page`      | int | no | `0` | Zero-indexed. Negative → 400. |
| `pageSize`  | int | no | `20` | 1..500. Out of range → 400. |

**Payload filtering (`payloadKey` + `payloadValue`).** Both parameters must be
supplied together; providing only one returns `400`. The match is exact and
top-level only: the key at the root of the JSON payload must hold a string
value equal to `payloadValue` (nested objects/arrays are not searched, and
non-string values such as numbers or booleans do not match). The filter combines
with `source`, `type`, `from`, and `to`; a non-match returns `200` with an empty
page.

- **PostgreSQL:** Flyway V6 (`V6__AddJsonbPayloadAndGinIndex`) converts
  `persisted_record.payload` from `TEXT` to `JSONB` and creates
  `idx_record_payload_gin` (`USING GIN (payload)`). When payload parameters are
  present, `PersistenceService` delegates to the native
  `JpaRecordRepositoryCustom` query using
  `payload @> jsonb_build_object(CAST(:payloadKey AS text), CAST(:payloadValue AS text))`,
  which PostgreSQL can satisfy with the GIN index. Sorting is pushed to SQL with
  an `id` tiebreaker and paging is done by the database.
- **H2 / non-PostgreSQL fallback:** V6 is a no-op and `payload` stays `TEXT`.
  Matching records are loaded in deterministic order (with an `id` tiebreaker),
  filtered in memory against top-level string fields, then sliced to the
  requested page so `total_elements` and paging stay correct.
- When both payload parameters are omitted, the existing
  `Specification`-based SQL path is used unchanged.

**Deterministic paging.** `id` is always appended as a secondary sort in the
same direction as the primary. Without it, two records sharing an `ingestedAt`
timestamp could shuffle between pages.

**Empty result is 200, not 404.** A filter that matches zero records returns
`200` with `content: []` and `total_elements: 0`. The `total_elements` field
reflects the *filtered* count, never the whole table.

**Errors.** All 4xx responses share the envelope produced by
`GlobalExceptionHandler`:

```json
{
  "timestamp": "2026-09-06T21:08:40.7906647Z",
  "status": 400,
  "error": "Bad Request",
  "message": "Invalid sortBy 'bogus'. Allowed values: [ingestedAt, id]"
}
```

Validation failures (`@Max`, `@Min`, `@Size`, unknown `sortBy`/`sortDir`,
`from > to`, malformed `Instant`) all produce this envelope via
`ConstraintViolationException` / `IllegalArgumentException` /
`MethodArgumentTypeMismatchException` handlers. Schema violations use the same
envelope plus `quarantineId` and `errors`.

## Record Deletion

`DELETE /api/v1/records/{id}` is a managed operation, not a raw repository call:

- the `persisted_record` row and the `RECORD_DELETED` outbox row (only when
  `app.kafka.enabled=true`) are written in one transaction;
- `records-by-source`, `analytics-stats`, and `analytics-sorted` caches are
  evicted;
- the in-memory mirror removes the record on a best-effort basis (it is a cache,
  not the source of truth);
- a missing id or non-numeric id returns `404`, success returns `204`.

## Retention

Set `APP_RETENTION_DAYS` (or `app.retention.days`) to a positive number to keep
only the last *N* days of records. The purge:

- runs on the `app.retention.cron` schedule (hourly by default);
- deletes rows whose `ingestedAt` is strictly older than `now(UTC) - days`;
- evicts read caches only when at least one row was deleted;
- logs the number of purged rows;
- increments `dataops.records.retention.purged`.

With the default of `0` (or any negative value) retention is disabled and the
scheduled job is a no-op.

## Prometheus Metrics

`/actuator/prometheus` is public and exposes the Airlock metrics:

| Metric | Type | Tags | Meaning |
|---|---|---|---|
| `dataops_records_ingested_total` | counter | `source`, `type` | Records accepted and persisted |
| `dataops_records_deduplicated_total` | counter | `source` | Idempotent replays that returned an existing record |
| `dataops_records_quarantined_total` | counter | `source`, `type` | Records rejected by the quality gate |
| `dataops_outbox_pending` | gauge | — | Outbox rows in `PENDING` (live query, exception-safe) |
| `dataops_records_retention_purged_total` | counter | — | Records removed by retention |

## Build

Run tests:

```bash
./mvnw test
```

Docker-gated integration tests (Testcontainers-backed, including
`OutboxKafkaEndToEndIT`) are skipped by default; enable them with:

```bash
./mvnw test -DrunDockerIT=true
```

Create the packaged jar:

```bash
./mvnw clean package
```

Artifact:

```text
dataops-platform-monolith/target/dataops-platform-monolith-0.0.1-SNAPSHOT.jar
```

## Project Layout

```text
dataops-backend-platform
├── module-00-common-models
├── module-01-core
├── module-02-in-memory-engine
├── module-03-persistence
├── module-04-file-storage
├── module-05-analytics
├── module-06-streaming-kafka
├── module-07-api
├── module-08-aop-logging
├── common-test
└── dataops-platform-monolith
```

## Notes

- **Kafka** is disabled by default. When `app.kafka.enabled=false`,
  `NoOpKafkaProducer` is loaded, `publish()` calls are logged but produce no
  broker traffic, and no outbox rows are written. Set `APP_KAFKA_ENABLED=true`
  to switch to the real producer. The end-to-end outbox-to-Kafka path is
  exercised by `OutboxKafkaEndToEndIT` (gated by `-DrunDockerIT=true`).
- **PostgreSQL via JPA + Flyway** is the primary source of truth. The monolith's
  default datasource is PostgreSQL (`SPRING_DATASOURCE_URL`, default
  `jdbc:postgresql://localhost:5432/dataops`); H2 backs module slice tests and
  can be selected explicitly for local experimentation. Flyway V6 converts
  `persisted_record.payload` to `JSONB` and creates `idx_record_payload_gin`
  on PostgreSQL only; on H2 the migration is a no-op and the column stays `TEXT`.
- `InMemoryStorageService` is a bounded real-time mirror
  (`app.inmemory.max-records`), not the system of record.
- `/api/v1/storage/export/binary` returns a custom binary stream produced by
  `BinaryRecordSerializer` (length-prefixed record frames), round-trippable via
  `BinaryRecordSerializer.readRecord()`.
- Schema deactivation is a soft delete: ingestion stops gating immediately, the
  row is retained for audit, and a later `PUT` re-activates it.

## License

MIT. See [LICENSE](LICENSE).
