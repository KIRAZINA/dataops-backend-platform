# Data Airlock k6 Load-Testing Suite

Reproducible performance baseline for **Data Airlock v1.0.0**. The suite is
plain [k6](https://k6.io/) (no external JS libraries) and is meant to be run
against a local Docker Compose stack before and after the v1.1.0 optimizations
(JDBC `IDENTITY` → `SEQUENCE` batching, export streaming, outbox tuning, …).

| Script | Purpose |
|---|---|
| `ingest-mix.js` | 70% valid `201`, 15% idempotent replay `200`, 15% schema violation `422` |
| `csv-batch.js` | CSV batch uploads (1000–5000 rows), upload duration and rows/second |
| `export-stream.js` | JSON/CSV/binary export streaming, TTFB and total transfer time |
| `outbox-recovery.js` | Background ingest + outbox backlog gauges while Kafka is paused/unpaused |

## Prerequisites

### k6

```bash
# Windows (choose one)
winget install k6.k6
choco install k6

# macOS
brew install k6

# Linux
sudo snap install k6
# or follow https://grafana.com/docs/k6/latest/set-up/install-k6/

# Docker (no local install)
docker pull grafana/k6
```

Verify: `k6 version`. The scripts use `http.setResponseCallback(http.expectedStatuses(...))`,
so k6 **v0.50 or newer** is recommended.

### Stack

DB-only (Kafka disabled, outbox gauges stay at zero by design):

```bash
docker compose up -d
```

Kafka-enabled (required for `outbox-recovery.js`):

```bash
APP_KAFKA_ENABLED=true docker compose --profile kafka up -d
```

The compose file defaults `API_KEY` to `dataops-secure-api-key-2026`, which is
also the default in the scripts. Verify the stack is up:

```bash
curl -H "X-API-Key: dataops-secure-api-key-2026" http://localhost:8080/actuator/health
```

To exercise least-privilege RBAC under load, start the stack with explicit
keys and pass the same values to k6:

```bash
API_KEY=admin-key WRITER_API_KEY=writer-key READER_API_KEY=reader-key \
  docker compose up -d

k6 run \
  -e API_KEY=admin-key \
  -e WRITER_API_KEY=writer-key \
  -e READER_API_KEY=reader-key \
  load-tests/ingest-mix.js
```

> The compose service currently forwards only `API_KEY`. If you set
> `WRITER_API_KEY` / `READER_API_KEY` in the container environment, add them to
> the `dataops-monolith` service's `environment:` block first.

## Rate limiting (important for baseline throughput)

`RateLimitConfig` enforces **100 requests/minute per client IP** for every
`/api/**` route. This applies to load tests too: once exceeded, the API returns
`429 Too Many Requests` and the scripts report it as `unexpected_status`, which
fails the thresholds on purpose.

Pick one of these approaches:

### A. Recommended: give each VU its own bucket (trusted `X-Forwarded-For`)

The server can derive the rate-limit key from `X-Forwarded-For` when
`app.api.rate-limit.trust-forwarded-for=true`. Only do this on a trusted local
network. The scripts send a stable, unique IPv4 per VU when
`TRUST_FORWARDED_FOR=true`.

For a local Maven run against the compose Postgres:

```bash
# Linux / macOS / Git Bash
APP_API_RATE_LIMIT_TRUST_FORWARDED_FOR=true \
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/dataops \
  ./mvnw -pl dataops-platform-monolith spring-boot:run
```

```powershell
# Windows PowerShell
$env:APP_API_RATE_LIMIT_TRUST_FORWARDED_FOR = "true"
$env:SPRING_DATASOURCE_URL = "jdbc:postgresql://localhost:5432/dataops"
.\mvnw.cmd -pl dataops-platform-monolith spring-boot:run
```

Then run k6 with the matching flag:

```bash
k6 run -e TRUST_FORWARDED_FOR=true -e VUS=20 -e DURATION=1m load-tests/ingest-mix.js
```

Each VU gets `10.0.<n>.<m>` and therefore its own 100 req/min bucket. Keep each
VU below 100 req/min (for example `SLEEP_MS=1000` ≈ 60 req/min per VU).

If you run the app in Docker instead, add
`APP_API_RATE_LIMIT_TRUST_FORWARDED_FOR: "true"` to the `dataops-monolith`
service (or use an override file) and restart it before running the scripts.

### B. Keep server defaults and stay under 100 req/min total

With the default server config, every VU shares the localhost bucket. Size the
run so aggregate throughput is **< 1.67 requests/second** (100/min):

```bash
# ~1 request/second total, safe with the default limiter
k6 run -e VUS=1 -e SLEEP_MS=1000 -e DURATION=60s load-tests/ingest-mix.js
```

This is useful for correctness and latency smoke runs, not for saturating the
service. For real throughput numbers use approach A.

### C. Raise the constant (code change, out of scope for this step)

The 100/min ceiling is currently hard-coded in `RateLimitConfig`. Raising it
should be an explicit, reviewed change (for example a
`app.api.rate-limit.requests-per-minute` property) and is a candidate for the
v1.1.0 hardening work. Do not patch it just to make a baseline run pass.

## Running the scenarios

Run from the repository root.

### 1. Mixed ingestion

```bash
k6 run load-tests/ingest-mix.js

# Higher concurrency with per-VU rate-limit buckets
k6 run -e TRUST_FORWARDED_FOR=true -e VUS=20 -e DURATION=1m load-tests/ingest-mix.js

# Custom mix: 80% valid / 10% replay / 10% invalid
k6 run -e VALID_PCT=80 -e REPLAY_PCT=10 load-tests/ingest-mix.js
```

`setup()` registers `{"amount": number, "orderId": string}` for
`("loadtest", "JSON")` and seeds the replay key pool, so re-runs are
deterministic. Custom metrics: `ingested_201`, `replayed_200`,
`quarantined_422`, `unexpected_status`, `ingest_latency_ms`,
`ingest_outcome_ok`.

### 2. CSV batches

```bash
# Baseline: 5 uploads of 1000 rows each
k6 run -e ROWS_PER_UPLOAD=1000 -e ITERATIONS=5 load-tests/csv-batch.js

# Larger batches (the v1.1.0 IDENTITY -> SEQUENCE comparison point)
k6 run -e ROWS_PER_UPLOAD=5000 -e ITERATIONS=10 -e VUS=2 load-tests/csv-batch.js

# Also assert the response contains every row (small batches only)
k6 run -e ROWS_PER_UPLOAD=100 -e ITERATIONS=3 -e CHECK_BODY=true load-tests/csv-batch.js
```

Custom metrics: `csv_upload_duration`, `rows_per_second`, `csv_rows_ingested`,
`csv_upload_bytes`, `csv_upload_ok`.

### 3. Export streaming

```bash
k6 run load-tests/export-stream.js

# Only JSON + CSV, longer run
k6 run -e FORMATS=json,csv -e VUS=4 -e DURATION=1m load-tests/export-stream.js

# Validate bodies too (use only with a small dataset)
k6 run -e CHECK_BODY=true load-tests/export-stream.js
```

By default responses are discarded (`responseType: none`,
`discardResponseBodies: true`) so k6 does not buffer the export in RAM.
`export_ttfb` is k6's `timings.waiting`; `export_duration` is the full transfer
time; `export_bytes` records `Content-Length` when the server sends it.

### 4. Outbox backlog / drain rate

```bash
# Terminal 1: Kafka-enabled stack
APP_KAFKA_ENABLED=true docker compose --profile kafka up -d

# Terminal 2: start the observation run
k6 run -e DURATION=5m -e INGEST_VUS=10 -e POLL_INTERVAL_MS=500 load-tests/outbox-recovery.js

# Terminal 3: build up the queue, then let it drain
docker compose pause kafka
# ... observe outbox_pending rising while outbox_published stalls ...
docker compose unpause kafka
# ... observe pending fall and published rise ...
```

Gauges: `outbox_pending`, `outbox_published`, `outbox_failed`. Also
`outbox_stats_ok`, `outbox_poll_duration`, `outbox_ingest_requests`,
`outbox_ingest_201`. Without Kafka enabled no outbox rows are written, so the
gauges correctly stay at zero.

## Saving results

Use `--summary-export` for a compact JSON summary and `--out json=` for a full
per-request NDJSON stream:

```bash
mkdir -p load-tests/results

k6 run --summary-export=load-tests/results/ingest-mix-v1.0.0.json \
  load-tests/ingest-mix.js

k6 run --summary-export=load-tests/results/csv-batch-1000-v1.0.0.json \
  --out json=load-tests/results/csv-batch-1000-v1.0.0.ndjson \
  -e ROWS_PER_UPLOAD=1000 -e ITERATIONS=5 load-tests/csv-batch.js

k6 run --summary-export=load-tests/results/export-stream-v1.0.0.json \
  load-tests/export-stream.js

k6 run --summary-export=load-tests/results/outbox-recovery-v1.0.0.json \
  -e DURATION=5m load-tests/outbox-recovery.js
```

`load-tests/results/` is git-ignored; attach the JSON files to the release
notes or copy the key numbers into the table below.

### Running k6 from Docker

Mount the suite so the relative `./lib/common.js` import resolves, and point
`BASE_URL` at the host:

```bash
# Linux
docker run --rm -v "$PWD/load-tests:/scripts" --network host \
  -e BASE_URL=http://localhost:8080 grafana/k6 run /scripts/ingest-mix.js

# Windows PowerShell (Docker Desktop)
docker run --rm -v "${PWD}/load-tests:/scripts" \
  -e BASE_URL=http://host.docker.internal:8080 \
  grafana/k6 run /scripts/ingest-mix.js
```

## Baseline results template

Copy this table into the release notes (or a new Markdown file) and fill it in
for each scenario. Record **both** v1.0.0 and v1.1.0 on the same machine and
dataset for a fair comparison. Peak heap can be read from
`docker stats dataops-monolith` or a JVM `-Xlog:gc` / `jcmd GC.heap_info`
capture taken during the run.

| Date | Git SHA / Tag | Scenario | VUs / Duration | RPS | p50 (ms) | p95 (ms) | p99 (ms) | Notes / Peak Heap |
|---|---|---|---|---|---|---|---|---|
|  | `v1.0.0` | ingest-mix (70/15/15) |  |  |  |  |  |  |
|  | `v1.0.0` | csv-batch (1000 rows) |  |  |  |  |  |  |
|  | `v1.0.0` | csv-batch (5000 rows) |  |  |  |  |  |  |
|  | `v1.0.0` | export-stream (json/csv/binary) |  |  |  |  |  |  |
|  | `v1.0.0` | outbox-recovery (pause/unpause) |  |  |  |  |  |  |
|  | `v1.1.0` | ingest-mix (70/15/15) |  |  |  |  |  |  |
|  | `v1.1.0` | csv-batch (1000 rows) |  |  |  |  |  |  |
|  | `v1.1.0` | csv-batch (5000 rows) |  |  |  |  |  |  |
|  | `v1.1.0` | export-stream (json/csv/binary) |  |  |  |  |  |  |
|  | `v1.1.0` | outbox-recovery (pause/unpause) |  |  |  |  |  |  |

### Reading the numbers

- `http_req_failed` uses `http.expectedStatuses(...)`, so the intentional `422`s
  in `ingest-mix.js` are not failures. A `429` **is** a failure — it means the
  rate limiter was hit (see above).
- `unexpected_status` in `ingest-mix.js` must stay at `0` for a valid baseline.
- `rows_per_second` in `csv-batch.js` is the number to compare before/after the
  v1.1.0 JDBC batching change.
- `export_ttfb` isolates server time-to-first-byte from client-side transfer
  time, which matters for the chunked streaming export.
- Outbox gauges are sampled once per poll; use `POLL_INTERVAL_MS=500` for a
  finer drain curve during pause/unpause experiments.
