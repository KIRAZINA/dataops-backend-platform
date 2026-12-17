# Chaos Data Producer

A standalone, dependency-free Python CLI that simulates a realistic **messy
external data provider** against a running Data Airlock instance. It exercises
every RBAC role, the happy path, idempotent replays, schema violations,
malformed payloads, CSV/XML ingestion, quarantine replay and the operator
endpoints, then prints a pass/fail summary.

Use it to smoke-test a deployment or a local Docker Compose stack after a
change, and to generate realistic traffic for dashboards, metrics and the
outbox relay.

> **No build impact.** `tools/data-producer/` is not part of the Maven reactor.
> It contains no Java code and does not touch database migrations.

## Prerequisites

- **Python 3.9+** — standard library only, no `pip install` required.
- A running Data Airlock instance (default `http://localhost:8080`).
- The API key(s) for that instance.

Check Python:

```bash
python3 --version     # Linux / macOS / Git Bash
python --version      # Windows
```

## Quick start

### 1. Start the stack

```bash
docker compose up -d
```

Wait for the monolith to be healthy:

```bash
curl -H "X-API-Key: dataops-secure-api-key-2026" \
  http://localhost:8080/actuator/health
```

### 2. Run the producer

Linux / macOS / Git Bash:

```bash
python3 tools/data-producer/producer.py
```

Windows PowerShell:

```powershell
python tools/data-producer/producer.py
```

The defaults match `docker-compose.yml`: `BASE_URL=http://localhost:8080` and
`API_KEY=dataops-secure-api-key-2026`. The writer and reader keys fall back to
the admin key, so the default run uses a single key with full access.

A 30-second run at ~1.5 req/s produces roughly 45 requests and exits `0` when
no anomalies are detected.

### 3. Save a machine-readable report

```bash
python3 tools/data-producer/producer.py --json-report load-tests/results/chaos-v1.0.0.json
```

The report contains per-scenario request counts, status breakdowns, latency
percentiles, replay accuracy, quarantine/outbox stats and every anomaly.

## Running with separate RBAC keys

The compose file currently forwards only `API_KEY`. To exercise least-privilege
writer/reader keys, add a small override file next to `docker-compose.yml`:

```yaml
# docker-compose.rbac.yml
services:
  dataops-monolith:
    environment:
      WRITER_API_KEY: ${WRITER_API_KEY}
      READER_API_KEY: ${READER_API_KEY}
```

Start the stack with the override and the three keys:

```bash
export API_KEY=admin-key WRITER_API_KEY=writer-key READER_API_KEY=reader-key
docker compose -f docker-compose.yml -f docker-compose.rbac.yml up -d
```

```powershell
$env:API_KEY="admin-key"; $env:WRITER_API_KEY="writer-key"; $env:READER_API_KEY="reader-key"
docker compose -f docker-compose.yml -f docker-compose.rbac.yml up -d
```

Then run the producer. It reads the same environment variables:

```bash
python3 tools/data-producer/producer.py
```

Or pass them explicitly (they override the environment):

```bash
python3 tools/data-producer/producer.py \
  --admin-key admin-key \
  --writer-key writer-key \
  --reader-key reader-key
```

With distinct keys the producer adds two RBAC checks during bootstrap:

- writer `GET /api/v1/records` must return `403`;
- reader `POST /api/v1/ingest/json` must return `403`.

If the keys are equal to the admin key, those checks are skipped and noted in
the summary.

### Alternative: run the app from Maven

Useful when you want to change environment variables without rebuilding the
Docker image:

```bash
docker compose up -d postgres
API_KEY=admin-key WRITER_API_KEY=writer-key READER_API_KEY=reader-key \
  ./mvnw -pl dataops-platform-monolith spring-boot:run
```

```powershell
docker compose up -d postgres
$env:API_KEY="admin-key"; $env:WRITER_API_KEY="writer-key"; $env:READER_API_KEY="reader-key"
.\mvnw.cmd -pl dataops-platform-monolith spring-boot:run
```

## What the producer does

### Bootstrap (admin key)

1. Registers the same JSON Schema for `(source, JSON)` **and** `(source, CSV)`:
   `eventId` (string, required), `amount` (number, required), `category`
   (string enum `order`/`refund`/`payout`, required). Registering it for CSV
   lets CSV batches exercise partial quarantine (`422` with a non-empty
   `quarantined[]` array).
2. Runs the RBAC sanity checks described above (only when keys differ).
3. Seeds the replay pool with one valid idempotent ingest, so duplicate
   replays are deterministic.

`XML` deliberately has no schema, so the valid-XML scenario stays on the
pass-through path and returns `201`.

### Traffic mix (writer key)

| Weight | Scenario | Endpoint | Expected |
|---|---|---|---|
| 45% | valid JSON, unique `Idempotency-Key` | `POST /api/v1/ingest/json` | `201` |
| 15% | duplicate replay of a recent key + payload | `POST /api/v1/ingest/json` | `200` + `X-Idempotent-Replay: true` |
| 15% | schema-invalid JSON (missing field, wrong `amount` type, bad `category`) | `POST /api/v1/ingest/json` | `422` + `quarantineId` + `errors[]` |
| 10% | malformed syntax (broken JSON or unclosed XML) | `/ingest/json` or `/ingest/xml` | `400` envelope |
| 10% | CSV batch, 5–20 rows, ~35% of batches contain 1–2 invalid rows | `POST /api/v1/ingest/csv` | `201`, or `422` with `quarantined[]` |
| 5% | valid XML | `POST /api/v1/ingest/xml` | `201` |

### Periodic reader checks (reader key, every ~10 s)

- `GET /api/v1/records?source={source}&page=0&pageSize=10`
- `GET /api/v1/analytics/stats?source={source}`

Both must return `200` with a `content[]` array.

### Final operator checks (admin key)

- `GET /api/v1/quarantine/stats` — must expose `QUARANTINED`, `REPLAYED`,
  `DISCARDED`.
- `GET /api/v1/outbox/stats` — must expose `PENDING`, `PUBLISHED`, `FAILED`.
- Pick one quarantined row for `{source}` and replay it via
  `POST /api/v1/quarantine/{id}/replay`. While the schema is still strict the
  replay must return `422` with `quarantineId` and a non-empty `errors[]`.
  If no quarantined row exists, the check is skipped and noted.

## CLI reference

| Flag | Env var | Default | Description |
|---|---|---|---|
| `--base-url` | `BASE_URL` | `http://localhost:8080` | Data Airlock base URL |
| `--admin-key` | `API_KEY` | `dataops-secure-api-key-2026` | Platform admin key |
| `--writer-key` | `WRITER_API_KEY` | falls back to admin key | Ingest writer key |
| `--reader-key` | `READER_API_KEY` | falls back to admin key | Data reader key |
| `--duration` | — | `30` | Traffic duration in seconds |
| `--rate` | — | `1.5` | Target requests/second (all requests, including reader checks) |
| `--source` | — | `chaos-producer` | `X-Source` value and schema source |
| `--seed` | — | random | RNG seed for reproducible scenario selection |
| `--skip-schema-setup` | — | off | Skip schema registration (JSON and CSV schemas must already exist) |
| `--json-report` | — | off | Write the summary JSON to this path |
| `--timeout` | — | `30` | Per-request timeout in seconds |

`python3 tools/data-producer/producer.py --help` prints the same reference.

## Rate limiting (important)

`RateLimitConfig` allows **100 requests/minute per client IP**. The producer
paces every request — traffic plus periodic reader checks — to `--rate`, so the
default `1.5 req/s` is ~90 requests/minute and stays under the limit.

If you raise `--rate` above ~1.5, expect `429 Too Many Requests`. A `429` is
recorded as an anomaly and makes the run fail, because a load test that trips
the limiter is no longer measuring the application. The producer runs from a
single source IP, so per-VU `X-Forwarded-For` bucketing (used by the k6 suite)
does not apply here.

Options for higher throughput:

- keep `--rate` at or below ~1.5 for a single IP;
- run the application with a higher/reconfigured limit (a reviewed code change,
  out of scope for this tool);
- run several producer processes from different source IPs.

## Passing run vs anomalies

A clean run prints `Result: PASS` and exits `0`. Check for:

- **No unexpected errors** — the `Unexpected errors` section is `0`.
- **Replay accuracy 100%** — every duplicate replay returned `200` with
  `X-Idempotent-Replay: true`.
- **Quarantine replay check** — `envelope_ok=True` and status `422`.
- **Quarantine stats present** — invalid JSON and invalid CSV rows produced
  `QUARANTINED` rows.
- **RBAC checks** — with distinct keys, both writer-read and reader-ingest
  returned `403`.

Anomalies worth investigating:

| Observation | Likely cause |
|---|---|
| `401` on any request | wrong/missing API key, or key set to `change-me` |
| `403` on writer ingest | writer key lacks `ROLE_INGEST_WRITER` |
| `403` on reader checks | reader key lacks `ROLE_DATA_READER` |
| `429` | rate limiter hit — lower `--rate` |
| `5xx` | server-side bug; the body snippet is included in the summary |
| valid JSON/XML returns non-`201` | ingestion or persistence regression |
| replay returns non-`200` or no replay header | idempotency regression |
| invalid JSON returns non-`422` | schema gate not active or validation regression |
| malformed payload returns non-`400` | error-envelope or parser regression |
| CSV with invalid rows returns `201` | partial quarantine regression |
| connection error (`ERR`) | instance not running, wrong `--base-url`, or startup still in progress |

### Expected zeros

- **Outbox stats** are all `0` unless the stack runs with Kafka enabled
  (`APP_KAFKA_ENABLED=true docker compose --profile kafka up -d`). That is not
  an anomaly.
- **Quarantine stats** can include rows from earlier runs. Counts are global,
  not filtered by source; only the replay check is source-scoped.

## Cleanup

The producer writes real records, quarantine rows and outbox events to the
target database. Use a local stack, or delete the generated data with
`DELETE /api/v1/records/{id}` and `DELETE /api/v1/quarantine/{id}` (admin key).
