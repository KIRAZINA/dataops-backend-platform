# DataOps Backend Platform

![Java 17+](https://img.shields.io/badge/Java-17%2B-blue.svg)
![Spring Boot 3.3.4](https://img.shields.io/badge/Spring%20Boot-3.3.4-brightgreen.svg)
![Docker Ready](https://img.shields.io/badge/Docker-ready-blue.svg)
![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)

Production-ready multi-module Spring Boot platform for data ingestion, durable storage, analytics, chunked export, and operational monitoring.

## What It Does

- Ingests JSON, CSV, XML, and uploaded files through `/api/v1/ingest/*` (authenticated with `X-API-Key`)
- Persists every record to **PostgreSQL via JPA + Flyway**, which is the primary source of truth (H2 backs module slice tests and can be selected with `SPRING_DATASOURCE_URL` for local experimentation)
- Mirrors recent records into a **bounded in-memory store** (`app.inmemory.max-records`, FIFO eviction when full) for low-latency reads
- Runs **analytics against the database** with Caffeine caching (`analytics-stats`, `analytics-sorted`)
- Exports records in **chunks** as JSON, CSV, or a custom binary stream (`app.export.chunk-size`)
- Writes each ingest to a **transactional outbox** table and, when Kafka is enabled, publishes to the `dataops-raw-ingest` topic
- Operates the outbox and its dead-letter queue through dedicated management endpoints
- Ships with Swagger/OpenAPI, actuator health, Prometheus metrics, and Docker Compose support
- Provides AOP-based logging for operational monitoring

## Stack

- Java 17+
- Spring Boot 3.3.4
- Spring Web + Spring Data JPA
- PostgreSQL + Flyway (primary source of truth); H2 for local/dev and tests
- Caffeine (analytics response caching)
- Jackson / Jackson XML
- springdoc OpenAPI
- Micrometer + Actuator + Prometheus
- Apache Kafka (optional, KRaft, disabled by default)
- Testcontainers (Docker-gated integration tests)
- Docker / Docker Compose
- Aspect-Oriented Programming (AOP)

## Architecture Overview

**Storage.** `PersistenceService` writes records to PostgreSQL through `JpaRecordRepository`. Flyway owns the schema (migrations `V1`/`V2`, including the `outbox_event` table) and Hibernate runs in `validate` mode so it never mutates the schema. `InMemoryStorageService` is a bounded, real-time mirror: it caps records at `app.inmemory.max-records` and evicts the oldest entry (FIFO) when the cap is exceeded.

**Analytics.** `AnalyticsService` queries the database (not the in-memory mirror) for `countBySource`, `countGroupedBySource`, `countGroupedByType`, and recent records. Results are cached with Caffeine under `analytics-stats` and `analytics-sorted`; `PersistenceService` evicts those caches on every save so analytics stay consistent with the database.

**Export.** `FileExportService` streams `/json`, `/csv`, and `/binary` exports in chunks of `app.export.chunk-size` so large result sets don't buffer in memory.

**Authentication.** All `/api/**` endpoints require the `X-API-Key` header. The key is compared in constant time and is accepted **only via the header** — query-parameter keys (e.g. `?apiKey=`) are rejected with `401` to avoid leaking credentials into access logs, proxy logs, and browser history. The app refuses to boot in non-`dev`/`local`/`test` profiles without a configured key (`API_KEY` env var or `app.security.api-key`).

**Kafka (optional).** When `APP_KAFKA_ENABLED=true`, `KafkaDataProducer` publishes each outbox event to the `dataops-raw-ingest` topic and `OutboxRelayService` polls PENDING outbox rows, awaits broker acknowledgement, and flips rows to `PUBLISHED`/`FAILED`. When disabled (default), `NoOpKafkaProducer` handles the path and no broker traffic is produced.

**Lineage & idempotency.** `CorrelationIdFilter` reads `X-Request-ID` (or generates one), puts it in the SLF4J MDC as `correlationId`, echoes it in the response, and persists it with the record so the same id rides along to the Kafka record header `X-Request-ID`. Send `Idempotency-Key` on `POST /api/v1/ingest/json|xml|file` to make a retry safe: the first call returns `201`, a replay with the same `(X-Source, Idempotency-Key)` returns `200` plus `X-Idempotent-Replay: true` and the original record, with no duplicate row or outbox event. `X-Source` overrides the default source (`api`, or `file-upload` for multipart). CSV/file batches share one generated `batch_id`, and every record carries a deterministic `content_hash` (SHA-256 over `source + type + canonical JSON`).

## Quick Start

### Local

A non-empty API key is **required** at startup (the app refuses to boot without one outside of `dev`/`local`/`test` profiles). The key must be supplied via the `API_KEY` environment variable.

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

Once the app is up, authenticated calls must send the same key:

```bash
curl -H "X-API-Key: your-secret-key" http://localhost:8080/api/v1/ingest/json -d '{"value":42}' -H 'Content-Type: application/json'
```

The key is accepted **only** via the `X-API-Key` header; `?apiKey=...` query parameters are rejected with `401`.

For local-only experimentation you can start the app with the `dev` profile and skip the key:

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

The compose file adds a `pg_isready` healthcheck to `postgres` and starts `dataops-monolith` only after Postgres is healthy (`depends_on: postgres: condition: service_healthy`). The `kafka` service runs under the `kafka` profile on port `9092`, and the monolith wires `SPRING_KAFKA_BOOTSTRAP_SERVERS` to `kafka:9092` by default.

Or with plain Docker (H2-backed, for local experimentation):

```bash
docker build -t dataops-platform .
docker run --rm -p 8080:8080 -e API_KEY="your-secret-key" -e SPRING_DATASOURCE_URL=jdbc:h2:file:/app/data/dataops dataops-platform
```

## Build

Run tests:

```bash
./mvnw test
```

Docker-gated integration tests (Testcontainers-backed, including `OutboxKafkaEndToEndIT`) are skipped by default; enable them with:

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

## Main Endpoints

- Swagger UI: `http://localhost:8080/swagger-ui.html`
- Health: `http://localhost:8080/actuator/health`
- Prometheus: `http://localhost:8080/actuator/prometheus`

API highlights:

- `POST /api/v1/ingest/json`
- `POST /api/v1/ingest/csv`
- `POST /api/v1/ingest/xml`
- `POST /api/v1/ingest/file`
- `GET /api/v1/records`
- `GET /api/v1/analytics/stats`
- `GET /api/v1/analytics/sorted`
- `GET /api/v1/storage/export/json`
- `GET /api/v1/storage/export/csv`
- `GET /api/v1/storage/export/binary`

### Outbox & Dead-Letter Queue (all under `/api/v1/outbox`, require `X-API-Key`)

- `GET /api/v1/outbox/stats` — counts per lifecycle state (`PENDING`, `PUBLISHED`, `FAILED`)
- `GET /api/v1/outbox/failed` — paginated, oldest-first view of dead-lettered events
- `POST /api/v1/outbox/{id}/retry` — requeue a single failed event back to `PENDING`
- `POST /api/v1/outbox/failed/retry` — requeue every failed event in one action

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

## Records Query Contract (`GET /api/v1/records`)

Paginated, filterable browse of the persisted record set. Backed by
`JpaRecordRepository.findAll(Specification, Pageable)` — skip/limit and
filter predicates are all pushed down to SQL.

| Query param | Type | Required | Default | Notes |
|-------------|------|----------|---------|-------|
| `source`    | string | no  | —    | Exact match. Max 255 chars. |
| `type`      | string | no  | —    | Exact match. Max 50 chars. |
| `from`      | ISO-8601 instant | no | — | Inclusive lower bound on `ingestedAt`. Accepts any offset (`Z`, `+02:00`, etc.); normalised to UTC at the persistence boundary. |
| `to`        | ISO-8601 instant | no | — | Inclusive upper bound on `ingestedAt`. |
| `sortBy`    | string | no  | `ingestedAt` | One of `ingestedAt`, `id`. Anything else → 400. |
| `sortDir`   | string | no  | `desc` | One of `asc`, `desc`. Anything else → 400. |
| `page`      | int    | no  | `0`   | Zero-indexed. Negative → 400. |
| `pageSize`  | int    | no  | `20`  | 1..500. Out of range → 400. |

**Deterministic paging.** `id` is always appended as a secondary sort in the
same direction as the primary. Without it, two records sharing an
`ingestedAt` timestamp could shuffle between pages; ingestion timestamps are
at sub-millisecond density, so collisions are not hypothetical.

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
`MethodArgumentTypeMismatchException` handlers.

## Notes

- **Kafka** is disabled by default. When `app.kafka.enabled=false` (the default), a `NoOpKafkaProducer` bean is loaded and `publish()` calls are logged but produce no broker traffic — proven by `NoOpKafkaProducerIT`. Set `APP_KAFKA_ENABLED=true` (or `app.kafka.enabled: true`) to switch to the real `KafkaDataProducer`, which sends ingested records to the `dataops-raw-ingest` topic. The end-to-end outbox-to-Kafka path is exercised by `OutboxKafkaEndToEndIT` (Testcontainers-backed, gated by `-DrunDockerIT=true`).
- **PostgreSQL via JPA + Flyway** is the primary source of truth. The monolith's default datasource is PostgreSQL (`SPRING_DATASOURCE_URL`, default `jdbc:postgresql://localhost:5432/dataops`); H2 backs module slice tests and can be selected explicitly for local experimentation.
- `InMemoryStorageService` is a bounded real-time mirror (`app.inmemory.max-records`), not the system of record.
- `/api/v1/storage/export/binary` returns a custom binary stream produced by `BinaryRecordSerializer` (length-prefixed record frames). Round-trippable via `BinaryRecordSerializer.readRecord()`.

## License

MIT. See [LICENSE](LICENSE).
