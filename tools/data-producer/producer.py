#!/usr/bin/env python3
"""Standalone chaos data producer for Data Airlock v1.0.0.

Simulates a messy external data provider against a running Data Airlock
instance. It exercises every RBAC role, the happy path, idempotent replays,
schema violations, malformed payloads, CSV/XML ingestion and the operator
endpoints, then prints a pass/fail summary.

The script is deliberately dependency-free: only the Python 3.9+ standard
library is used, so it runs anywhere with:

    python3 tools/data-producer/producer.py

Exit codes:
    0  no anomalies (no 5xx, no 429, no connection errors, no contract breaks)
    1  at least one anomaly was observed
    2  bootstrap failed (schema registration), so the run was aborted

See tools/data-producer/README.md for usage examples.
"""

from __future__ import annotations

import argparse
import json
import os
import random
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from collections import Counter, defaultdict, deque
from dataclasses import dataclass
from typing import Any, Deque, Dict, List, Optional, Sequence, Tuple
from xml.sax.saxutils import escape

CATEGORIES: Tuple[str, ...] = ("order", "refund", "payout")
DEFAULT_SOURCE = "chaos-producer"
READER_INTERVAL_SECONDS = 10.0
RECENT_POOL_SIZE = 50
MAX_UNEXPECTED_DETAILS = 100

# One schema, registered for both the JSON and CSV type pairs, so the CSV
# batch scenario can also exercise partial quarantine (a 422 with a non-empty
# "quarantined" array). XML deliberately has no schema: the valid-XML scenario
# must stay on the pass-through path and return 201.
JSON_SCHEMA: Dict[str, Any] = {
    "$schema": "https://json-schema.org/draft/2020-12/schema",
    "type": "object",
    "properties": {
        "eventId": {"type": "string", "minLength": 1},
        "amount": {"type": "number"},
        "category": {"type": "string", "enum": list(CATEGORIES)},
        "note": {"type": "string"},
    },
    "required": ["eventId", "amount", "category"],
    "additionalProperties": True,
}


# ---------------------------------------------------------------------------
# HTTP client
# ---------------------------------------------------------------------------


@dataclass
class Response:
    """Result of a single HTTP call, including failures (status 0)."""

    status: int
    headers: Dict[str, str]
    body: str
    latency_ms: float
    error: Optional[str] = None

    @property
    def ok(self) -> bool:
        return self.error is None


class HttpClient:
    """Minimal urllib-based client that never raises for HTTP failures."""

    def __init__(self, base_url: str, timeout: float = 30.0) -> None:
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout

    def request(
        self,
        method: str,
        path: str,
        api_key: str,
        body: Optional[str] = None,
        content_type: Optional[str] = None,
        headers: Optional[Dict[str, str]] = None,
    ) -> Response:
        url = self.base_url + path
        data = body.encode("utf-8") if isinstance(body, str) else body
        request = urllib.request.Request(url, data=data, method=method)
        request.add_header("X-API-Key", api_key)
        request.add_header("Accept", "application/json")
        if content_type:
            request.add_header("Content-Type", content_type)
        for name, value in (headers or {}).items():
            request.add_header(name, value)

        started = time.perf_counter()
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as raw_response:
                payload = raw_response.read()
                latency = (time.perf_counter() - started) * 1000.0
                return Response(
                    status=raw_response.status,
                    headers=dict(raw_response.headers),
                    body=payload.decode("utf-8", "replace"),
                    latency_ms=latency,
                )
        except urllib.error.HTTPError as exc:
            # 4xx/5xx responses are still valid observations.
            try:
                payload = exc.read()
            except Exception:  # pragma: no cover - defensive
                payload = b""
            latency = (time.perf_counter() - started) * 1000.0
            return Response(
                status=exc.code,
                headers=dict(exc.headers) if exc.headers else {},
                body=payload.decode("utf-8", "replace"),
                latency_ms=latency,
            )
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            latency = (time.perf_counter() - started) * 1000.0
            reason = getattr(exc, "reason", exc)
            return Response(
                status=0,
                headers={},
                body="",
                latency_ms=latency,
                error=str(reason),
            )


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------


def parse_json(response: Response) -> Any:
    """Return the parsed JSON body, or None when the body is not JSON."""
    if not response.body:
        return None
    try:
        return json.loads(response.body)
    except (ValueError, TypeError):
        return None


def header_value(response: Response, name: str) -> Optional[str]:
    """Case-insensitive header lookup."""
    target = name.lower()
    for key, value in response.headers.items():
        if key.lower() == target:
            return value
    return None


def snippet(text: str, limit: int = 200) -> str:
    compact = " ".join((text or "").split())
    return compact[:limit]


def percentile(values: Sequence[float], pct: float) -> Optional[float]:
    """Linear-interpolation percentile (pct in 0..100)."""
    if not values:
        return None
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    rank = (len(ordered) - 1) * (pct / 100.0)
    lower = int(rank)
    upper = min(lower + 1, len(ordered) - 1)
    weight = rank - lower
    return ordered[lower] * (1.0 - weight) + ordered[upper] * weight


def latency_block(values: Sequence[float]) -> Dict[str, Optional[float]]:
    return {
        "p50": round(percentile(values, 50), 2) if values else None,
        "p95": round(percentile(values, 95), 2) if values else None,
        "p99": round(percentile(values, 99), 2) if values else None,
        "max": round(max(values), 2) if values else None,
    }


def status_label(status: int) -> str:
    return "ERR" if status == 0 else str(status)


def env(name: str, default: Optional[str] = None) -> Optional[str]:
    value = os.environ.get(name)
    return value if value not in (None, "") else default


# ---------------------------------------------------------------------------
# Result recorder
# ---------------------------------------------------------------------------


class Recorder:
    """Collects per-scenario status counts, latencies and anomalies."""

    def __init__(self) -> None:
        self.scenario_counts: Counter = Counter()
        self.status_counts: Dict[str, Counter] = defaultdict(Counter)
        self.latencies: Dict[str, List[float]] = defaultdict(list)
        self.all_latencies: List[float] = []
        self.unexpected: List[Dict[str, Any]] = []
        self.unexpected_total = 0
        self.replay_attempts = 0
        self.replay_correct = 0

    def record(
        self,
        scenario: str,
        response: Response,
        expected: Sequence[int],
        endpoint: str,
        contract_ok: bool = True,
        contract_note: Optional[str] = None,
    ) -> None:
        expected_tuple = tuple(expected)
        self.scenario_counts[scenario] += 1
        self.status_counts[scenario][response.status] += 1
        self.latencies[scenario].append(response.latency_ms)
        self.all_latencies.append(response.latency_ms)

        if response.error is not None:
            self._add_unexpected(
                scenario, endpoint, response, expected_tuple,
                "connection error: " + response.error,
            )
            return
        if response.status not in expected_tuple:
            self._add_unexpected(
                scenario, endpoint, response, expected_tuple,
                "unexpected status (expected {})".format(
                    ", ".join(str(code) for code in expected_tuple)),
            )
            return
        if not contract_ok:
            self._add_unexpected(
                scenario, endpoint, response, expected_tuple,
                contract_note or "response contract mismatch",
            )

    def _add_unexpected(
        self,
        scenario: str,
        endpoint: str,
        response: Response,
        expected: Sequence[int],
        reason: str,
    ) -> None:
        self.unexpected_total += 1
        if len(self.unexpected) >= MAX_UNEXPECTED_DETAILS:
            return
        self.unexpected.append({
            "scenario": scenario,
            "endpoint": endpoint,
            "status": response.status,
            "expected": list(expected),
            "reason": reason,
            "body": snippet(response.body),
        })


# ---------------------------------------------------------------------------
# Producer
# ---------------------------------------------------------------------------


class ChaosProducer:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.client = HttpClient(args.base_url, timeout=args.timeout)
        self.recorder = Recorder()
        self.rng = random.Random(args.seed)
        self.recent: Deque[Tuple[str, Dict[str, Any]]] = deque(maxlen=RECENT_POOL_SIZE)
        self.notes: List[str] = []
        self.quarantine_stats: Optional[Dict[str, Any]] = None
        self.outbox_stats: Optional[Dict[str, Any]] = None
        self.quarantine_replay: Optional[Dict[str, Any]] = None
        self.malformed_toggle = 0
        self.started_monotonic = 0.0

    # -- payload builders ---------------------------------------------------

    def valid_payload(self) -> Dict[str, Any]:
        return {
            "eventId": "evt-" + uuid.uuid4().hex,
            "amount": round(self.rng.uniform(1.0, 25000.0), 2),
            "category": self.rng.choice(CATEGORIES),
            "note": "chaos-producer",
        }

    def build_csv(self, rows: int, invalid_rows: int) -> str:
        lines = ["eventId,amount,category"]
        invalid_positions = set()
        if invalid_rows:
            invalid_positions = set(self.rng.sample(range(rows), invalid_rows))

        for index in range(rows):
            event_id = "csv-" + uuid.uuid4().hex
            # Integers only: the CSV parser coerces "42" to Long but leaves
            # "42.5" as a String, which would fail the number schema.
            amount = str(self.rng.randint(1, 25000))
            category = self.rng.choice(CATEGORIES)

            if index in invalid_positions:
                kind = self.rng.choice(("amount", "category", "missing_event"))
                if kind == "amount":
                    amount = "not-a-number"
                elif kind == "category":
                    category = "mystery"
                else:
                    event_id = ""

            lines.append("{},{},{}".format(event_id, amount, category))

        return "\n".join(lines)

    # -- request helpers ----------------------------------------------------

    def _ingest_headers(self, extra: Optional[Dict[str, str]] = None) -> Dict[str, str]:
        headers = {"X-Source": self.args.source}
        if extra:
            headers.update(extra)
        return headers

    # -- bootstrap ----------------------------------------------------------

    def bootstrap(self) -> bool:
        """Register the schema(s) and verify RBAC, then seed the replay pool."""
        if self.args.skip_schema_setup:
            print("[bootstrap] schema setup skipped (--skip-schema-setup)")
        else:
            for data_type in ("JSON", "CSV"):
                path = "/api/v1/schemas/{}/{}".format(
                    urllib.parse.quote(self.args.source, safe=""), data_type)
                response = self.client.request(
                    "PUT", path, self.args.admin_key,
                    body=json.dumps(JSON_SCHEMA),
                    content_type="application/json",
                )
                body = parse_json(response)
                contract_ok = (
                    isinstance(body, dict)
                    and body.get("source") == self.args.source
                    and body.get("type") == data_type
                )
                self.recorder.record(
                    "bootstrap.schema", response, (200,), path,
                    contract_ok, "schema response missing source/type",
                )
                if response.status != 200:
                    print("[bootstrap] schema registration for {} failed: {} {}".format(
                        data_type, status_label(response.status), snippet(response.body)))
                    return False
                print("[bootstrap] registered JSON Schema for ({}, {}) version={}".format(
                    self.args.source, data_type, (body or {}).get("version")))

        self._rbac_checks()
        self._seed_replay_pool()
        return True

    def _rbac_checks(self) -> None:
        """Prove least-privilege separation when distinct keys are supplied."""
        if self.args.writer_key != self.args.admin_key:
            path = "/api/v1/records?page=0&pageSize=1"
            response = self.client.request("GET", path, self.args.writer_key)
            body = parse_json(response)
            contract_ok = isinstance(body, dict) and body.get("status") == 403
            self.recorder.record(
                "rbac.writer_read_forbidden", response, (403,), path,
                contract_ok, "403 envelope missing status=403",
            )
            print("[rbac] writer GET /api/v1/records -> {}".format(
                status_label(response.status)))
        else:
            self.notes.append(
                "RBAC writer check skipped: writer key equals admin key")

        if self.args.reader_key != self.args.admin_key:
            path = "/api/v1/ingest/json"
            response = self.client.request(
                "POST", path, self.args.reader_key,
                body=json.dumps(self.valid_payload()),
                content_type="application/json",
                headers={"X-Source": self.args.source},
            )
            body = parse_json(response)
            contract_ok = isinstance(body, dict) and body.get("status") == 403
            self.recorder.record(
                "rbac.reader_ingest_forbidden", response, (403,), path,
                contract_ok, "403 envelope missing status=403",
            )
            print("[rbac] reader POST /api/v1/ingest/json -> {}".format(
                status_label(response.status)))
        else:
            self.notes.append(
                "RBAC reader check skipped: reader key equals admin key")

    def _seed_replay_pool(self) -> None:
        """Ingest one known (key, payload) pair so replays are deterministic."""
        payload = self.valid_payload()
        key = "chaos-seed-" + uuid.uuid4().hex
        path = "/api/v1/ingest/json"
        response = self.client.request(
            "POST", path, self.args.writer_key,
            body=json.dumps(payload),
            content_type="application/json",
            headers=self._ingest_headers({"Idempotency-Key": key}),
        )
        self.recorder.record("bootstrap.seed", response, (201,), path)
        if response.status == 201:
            self.recent.append((key, payload))
            print("[bootstrap] seeded replay pool with idempotency key")
        else:
            self.notes.append(
                "Replay pool seed failed with status {}".format(
                    status_label(response.status)))

    # -- traffic mix --------------------------------------------------------

    def traffic_tick(self) -> None:
        roll = self.rng.random() * 100.0
        if roll < 45.0:
            self.scenario_valid_json()
        elif roll < 60.0:
            self.scenario_replay()
        elif roll < 75.0:
            self.scenario_invalid_json()
        elif roll < 85.0:
            self.scenario_malformed()
        elif roll < 95.0:
            self.scenario_csv()
        else:
            self.scenario_xml()

    def scenario_valid_json(self) -> None:
        payload = self.valid_payload()
        key = "chaos-" + uuid.uuid4().hex
        path = "/api/v1/ingest/json"
        response = self.client.request(
            "POST", path, self.args.writer_key,
            body=json.dumps(payload),
            content_type="application/json",
            headers=self._ingest_headers({"Idempotency-Key": key}),
        )
        self.recorder.record("ingest.valid_json", response, (201,), path)
        if response.status == 201:
            self.recent.append((key, payload))

    def scenario_replay(self) -> None:
        if not self.recent:
            # Only possible when seeding failed; keep the run useful.
            self.scenario_valid_json()
            return

        key, payload = self.rng.choice(list(self.recent))
        path = "/api/v1/ingest/json"
        response = self.client.request(
            "POST", path, self.args.writer_key,
            body=json.dumps(payload),
            content_type="application/json",
            headers=self._ingest_headers({"Idempotency-Key": key}),
        )

        replay_header = header_value(response, "X-Idempotent-Replay")
        contract_ok = replay_header is not None and replay_header.lower() == "true"
        self.recorder.replay_attempts += 1
        if response.status == 200 and contract_ok:
            self.recorder.replay_correct += 1
        self.recorder.record(
            "ingest.replay", response, (200,), path,
            contract_ok, "missing X-Idempotent-Replay: true header",
        )

    def scenario_invalid_json(self) -> None:
        variant = self.rng.choice(("missing_required", "wrong_type", "bad_category"))
        event_id = "evt-bad-" + uuid.uuid4().hex
        if variant == "missing_required":
            payload = {"eventId": event_id, "amount": 12.5}
        elif variant == "wrong_type":
            payload = {"eventId": event_id, "amount": "not-a-number",
                       "category": "order"}
        else:
            payload = {"eventId": event_id, "amount": 12.5,
                       "category": "mystery"}

        path = "/api/v1/ingest/json"
        response = self.client.request(
            "POST", path, self.args.writer_key,
            body=json.dumps(payload),
            content_type="application/json",
            headers=self._ingest_headers({"Idempotency-Key": "chaos-bad-" + uuid.uuid4().hex}),
        )
        body = parse_json(response)
        contract_ok = (
            isinstance(body, dict)
            and body.get("quarantineId") is not None
            and isinstance(body.get("errors"), list)
            and len(body["errors"]) > 0
        )
        self.recorder.record(
            "ingest.invalid_json", response, (422,), path,
            contract_ok, "422 body missing quarantineId/errors",
        )

    def scenario_malformed(self) -> None:
        self.malformed_toggle += 1
        if self.malformed_toggle % 2 == 1:
            path = "/api/v1/ingest/json"
            body = '{"eventId": "broken", "amount": '
            content_type = "application/json"
        else:
            path = "/api/v1/ingest/xml"
            body = "<record><eventId>broken</eventId><amount>42</amount>"
            content_type = "application/xml"

        response = self.client.request(
            "POST", path, self.args.writer_key,
            body=body, content_type=content_type,
            headers={"X-Source": self.args.source},
        )
        envelope = parse_json(response)
        contract_ok = isinstance(envelope, dict) and envelope.get("status") == 400
        self.recorder.record(
            "ingest.malformed", response, (400,), path,
            contract_ok, "400 envelope missing status=400",
        )

    def scenario_csv(self) -> None:
        rows = self.rng.randint(5, 20)
        invalid_rows = 0
        if self.rng.random() < 0.35:
            invalid_rows = self.rng.randint(1, 2)

        csv_body = self.build_csv(rows, invalid_rows)
        path = "/api/v1/ingest/csv"
        response = self.client.request(
            "POST", path, self.args.writer_key,
            body=csv_body, content_type="text/csv",
            headers={"X-Source": self.args.source},
        )

        if response.status == 422:
            body = parse_json(response)
            contract_ok = (
                isinstance(body, dict)
                and isinstance(body.get("quarantined"), list)
                and len(body["quarantined"]) > 0
            )
            note = "422 body missing non-empty quarantined[]"
        elif response.status == 201:
            # Sending invalid rows but getting 201 means the gate let them
            # through, which is a contract violation.
            contract_ok = invalid_rows == 0
            note = "CSV with invalid rows returned 201 (partial quarantine missing)"
        else:
            contract_ok = False
            note = "unexpected CSV status"

        self.recorder.record(
            "ingest.csv", response, (201, 422), path, contract_ok, note,
        )

    def scenario_xml(self) -> None:
        payload = self.valid_payload()
        xml_body = (
            "<record>"
            "<eventId>{}</eventId>"
            "<amount>{}</amount>"
            "<category>{}</category>"
            "</record>"
        ).format(
            escape(str(payload["eventId"])),
            int(payload["amount"]),
            escape(str(payload["category"])),
        )
        path = "/api/v1/ingest/xml"
        response = self.client.request(
            "POST", path, self.args.writer_key,
            body=xml_body, content_type="application/xml",
            headers={"X-Source": self.args.source},
        )
        self.recorder.record("ingest.valid_xml", response, (201,), path)

    # -- periodic reader checks --------------------------------------------

    def periodic_reader(self) -> None:
        query = urllib.parse.urlencode({
            "source": self.args.source, "page": 0, "pageSize": 10,
        })
        path = "/api/v1/records?" + query
        response = self.client.request("GET", path, self.args.reader_key)
        body = parse_json(response)
        contract_ok = isinstance(body, dict) and isinstance(body.get("content"), list)
        self.recorder.record(
            "read.records", response, (200,), path,
            contract_ok, "records response missing content[]",
        )

        path = "/api/v1/analytics/stats?" + urllib.parse.urlencode({
            "source": self.args.source,
        })
        response = self.client.request("GET", path, self.args.reader_key)
        body = parse_json(response)
        contract_ok = (
            isinstance(body, dict)
            and isinstance(body.get("content"), list)
            and len(body["content"]) == 1
        )
        self.recorder.record(
            "read.analytics", response, (200,), path,
            contract_ok, "analytics response missing content[1]",
        )

        elapsed = int(time.monotonic() - self.started_monotonic)
        print("[t+{}s] requests={} anomalies={}".format(
            elapsed, sum(self.recorder.scenario_counts.values()),
            self.recorder.unexpected_total))

    # -- final operator checks ---------------------------------------------

    def final_checks(self) -> None:
        path = "/api/v1/quarantine/stats"
        response = self.client.request("GET", path, self.args.admin_key)
        body = parse_json(response)
        contract_ok = isinstance(body, dict) and all(
            key in body for key in ("QUARANTINED", "REPLAYED", "DISCARDED"))
        self.recorder.record(
            "admin.quarantine_stats", response, (200,), path,
            contract_ok, "quarantine stats missing status keys",
        )
        if contract_ok:
            self.quarantine_stats = body

        path = "/api/v1/outbox/stats"
        response = self.client.request("GET", path, self.args.admin_key)
        body = parse_json(response)
        contract_ok = isinstance(body, dict) and all(
            key in body for key in ("PENDING", "PUBLISHED", "FAILED"))
        self.recorder.record(
            "admin.outbox_stats", response, (200,), path,
            contract_ok, "outbox stats missing status keys",
        )
        if contract_ok:
            self.outbox_stats = body

        path = "/api/v1/quarantine?" + urllib.parse.urlencode({
            "source": self.args.source, "page": 0, "pageSize": 1,
        })
        response = self.client.request("GET", path, self.args.admin_key)
        body = parse_json(response)
        contract_ok = isinstance(body, dict) and isinstance(body.get("content"), list)
        self.recorder.record(
            "admin.quarantine_list", response, (200,), path,
            contract_ok, "quarantine list missing content[]",
        )

        quarantine_id = None
        if contract_ok and body["content"]:
            first = body["content"][0]
            if isinstance(first, dict):
                quarantine_id = first.get("id")

        if quarantine_id is None:
            self.notes.append(
                "No QUARANTINED row found for source={}; replay check skipped".format(
                    self.args.source))
            return

        path = "/api/v1/quarantine/{}/replay".format(quarantine_id)
        response = self.client.request("POST", path, self.args.admin_key)
        body = parse_json(response)
        contract_ok = (
            isinstance(body, dict)
            and body.get("status") == 422
            and body.get("quarantineId") == quarantine_id
            and isinstance(body.get("errors"), list)
            and len(body["errors"]) > 0
        )
        self.recorder.record(
            "admin.quarantine_replay", response, (422,), path,
            contract_ok, "replay 422 envelope missing quarantineId/errors",
        )
        self.quarantine_replay = {
            "id": quarantine_id,
            "status": response.status,
            "envelope_ok": contract_ok,
        }

    # -- main loop ----------------------------------------------------------

    def run_traffic(self) -> None:
        interval = 1.0 / self.args.rate
        self.started_monotonic = time.monotonic()
        deadline = self.started_monotonic + self.args.duration
        next_tick = time.monotonic()
        next_reader = next_tick + READER_INTERVAL_SECONDS

        print("[traffic] running for {}s at ~{} req/s against {}".format(
            self.args.duration, self.args.rate, self.args.base_url))

        while True:
            now = time.monotonic()
            if now >= deadline:
                break
            if now < next_tick:
                time.sleep(min(next_tick - now, deadline - now))
                continue

            if time.monotonic() >= next_reader:
                self.periodic_reader()
                next_reader = time.monotonic() + READER_INTERVAL_SECONDS
                # Two reader requests consume two pacing slots.
                next_tick = time.monotonic() + interval * 2.0
            else:
                self.traffic_tick()
                next_tick = time.monotonic() + interval

    # -- reporting ----------------------------------------------------------

    def build_summary(self, started_wall: float, finished_wall: float) -> Dict[str, Any]:
        status_totals: Counter = Counter()
        for counts in self.recorder.status_counts.values():
            status_totals.update(counts)

        by_scenario: Dict[str, Any] = {}
        for scenario in sorted(self.recorder.scenario_counts):
            by_scenario[scenario] = {
                "count": self.recorder.scenario_counts[scenario],
                "statuses": {
                    status_label(code): count
                    for code, count in sorted(
                        self.recorder.status_counts[scenario].items())
                },
                "latency_ms": latency_block(self.recorder.latencies[scenario]),
            }

        attempts = self.recorder.replay_attempts
        correct = self.recorder.replay_correct
        replay = {
            "attempts": attempts,
            "correct": correct,
            "accuracy": round(correct / attempts, 4) if attempts else None,
        }

        result = "PASS" if self.recorder.unexpected_total == 0 else "FAIL"
        return {
            "base_url": self.args.base_url,
            "source": self.args.source,
            "started_at": time.strftime(
                "%Y-%m-%dT%H:%M:%SZ", time.gmtime(started_wall)),
            "finished_at": time.strftime(
                "%Y-%m-%dT%H:%M:%SZ", time.gmtime(finished_wall)),
            "duration_seconds": round(finished_wall - started_wall, 2),
            "target_rate_per_second": self.args.rate,
            "total_requests": sum(self.recorder.scenario_counts.values()),
            "http_status_totals": {
                status_label(code): count
                for code, count in sorted(status_totals.items())
            },
            "requests_by_scenario": by_scenario,
            "latency_ms": {
                "overall": latency_block(self.recorder.all_latencies),
                "by_scenario": {
                    scenario: latency_block(self.recorder.latencies[scenario])
                    for scenario in sorted(self.recorder.latencies)
                },
            },
            "duplicate_replay": replay,
            "quarantine_stats": self.quarantine_stats,
            "outbox_stats": self.outbox_stats,
            "quarantine_replay_check": self.quarantine_replay,
            "unexpected_error_count": self.recorder.unexpected_total,
            "unexpected_errors": self.recorder.unexpected,
            "notes": self.notes,
            "result": result,
        }

    def print_summary(self, summary: Dict[str, Any]) -> None:
        line = "=" * 74
        print("")
        print(line)
        print(" Data Airlock chaos producer - run summary")
        print(line)
        print("Target        : {}".format(summary["base_url"]))
        print("Source        : {}".format(summary["source"]))
        print("Window        : {} -> {} ({:.2f}s)".format(
            summary["started_at"], summary["finished_at"],
            summary["duration_seconds"]))
        print("Requests      : {}".format(summary["total_requests"]))

        overall = summary["latency_ms"]["overall"]
        print("Latency (ms)  : p50={} p95={} p99={} max={}".format(
            overall["p50"], overall["p95"], overall["p99"], overall["max"]))
        print("")

        print("Requests by scenario")
        for scenario, data in summary["requests_by_scenario"].items():
            statuses = " ".join(
                "{}:{}".format(code, count)
                for code, count in data["statuses"].items())
            print("  {:<32} {:>4}  p95={:>8}  {}".format(
                scenario, data["count"], str(data["latency_ms"]["p95"]), statuses))

        print("")
        print("HTTP status totals: {}".format(
            " ".join("{}:{}".format(code, count)
                     for code, count in summary["http_status_totals"].items())))

        replay = summary["duplicate_replay"]
        accuracy = ("n/a" if replay["accuracy"] is None
                    else "{:.1f}%".format(replay["accuracy"] * 100.0))
        print("Duplicate replay accuracy : {}/{} ({})".format(
            replay["correct"], replay["attempts"], accuracy))

        if summary["quarantine_stats"]:
            stats = summary["quarantine_stats"]
            print("Quarantine stats          : QUARANTINED={} REPLAYED={} DISCARDED={}".format(
                stats.get("QUARANTINED"), stats.get("REPLAYED"),
                stats.get("DISCARDED")))
        else:
            print("Quarantine stats          : unavailable")

        if summary["outbox_stats"]:
            stats = summary["outbox_stats"]
            print("Outbox stats              : PENDING={} PUBLISHED={} FAILED={}".format(
                stats.get("PENDING"), stats.get("PUBLISHED"), stats.get("FAILED")))
        else:
            print("Outbox stats              : unavailable")

        check = summary["quarantine_replay_check"]
        if check:
            print("Quarantine replay check   : id={} -> {} envelope_ok={}".format(
                check["id"], check["status"], check["envelope_ok"]))

        if summary["notes"]:
            print("")
            print("Notes")
            for note in summary["notes"]:
                print("  - {}".format(note))

        print("")
        if summary["unexpected_error_count"]:
            shown = summary["unexpected_errors"][:20]
            print("Unexpected errors         : {} (showing first {})".format(
                summary["unexpected_error_count"], len(shown)))
            for item in shown:
                print("  - [{}] {} -> {} (expected {}): {}".format(
                    item["scenario"], item["endpoint"],
                    status_label(item["status"]),
                    ",".join(str(code) for code in item["expected"]),
                    item["reason"]))
                if item["body"]:
                    print("      body: {}".format(item["body"]))
        else:
            print("Unexpected errors         : 0")

        print("")
        print("Result: {}".format(summary["result"]))
        print(line)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        prog="producer.py",
        description=(
            "Chaos data producer for Data Airlock: exercises RBAC, ingestion, "
            "idempotency, quarantine and operator endpoints against a running "
            "instance. Standard library only (Python 3.9+)."
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "Examples:\n"
            "  python3 tools/data-producer/producer.py\n"
            "  python3 tools/data-producer/producer.py --duration 60 --rate 1.5\n"
            "  python3 tools/data-producer/producer.py \\\n"
            "      --admin-key admin-key --writer-key writer-key --reader-key reader-key\n"
            "  python3 tools/data-producer/producer.py --json-report report.json\n"
        ),
    )
    parser.add_argument(
        "--base-url", default=env("BASE_URL", "http://localhost:8080"),
        help="Data Airlock base URL (env BASE_URL, default http://localhost:8080)")
    parser.add_argument(
        "--admin-key", default=env("API_KEY", "dataops-secure-api-key-2026"),
        help="Platform admin key (env API_KEY)")
    parser.add_argument(
        "--writer-key", default=env("WRITER_API_KEY"),
        help="Ingest writer key (env WRITER_API_KEY; falls back to --admin-key)")
    parser.add_argument(
        "--reader-key", default=env("READER_API_KEY"),
        help="Data reader key (env READER_API_KEY; falls back to --admin-key)")
    parser.add_argument(
        "--duration", type=float, default=30.0,
        help="Traffic duration in seconds (default 30)")
    parser.add_argument(
        "--rate", type=float, default=1.5,
        help="Target requests/second including periodic reader checks (default 1.5)")
    parser.add_argument(
        "--source", default=DEFAULT_SOURCE,
        help="X-Source value and schema source (default chaos-producer)")
    parser.add_argument(
        "--seed", type=int, default=None,
        help="Optional RNG seed for reproducible scenario selection")
    parser.add_argument(
        "--skip-schema-setup", action="store_true",
        help="Skip schema registration (use when the schema already exists)")
    parser.add_argument(
        "--json-report", default=None,
        help="Write the final summary as JSON to this path")
    parser.add_argument(
        "--timeout", type=float, default=30.0,
        help="Per-request timeout in seconds (default 30)")

    args = parser.parse_args(argv)

    if not args.writer_key:
        args.writer_key = args.admin_key
    if not args.reader_key:
        args.reader_key = args.admin_key

    if args.duration <= 0:
        parser.error("--duration must be > 0")
    if args.rate <= 0:
        parser.error("--rate must be > 0")
    if not args.source or len(args.source) > 255:
        parser.error("--source must be 1..255 characters")

    return args


def write_json_report(path: str, summary: Dict[str, Any]) -> None:
    directory = os.path.dirname(os.path.abspath(path))
    if directory:
        os.makedirs(directory, exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        json.dump(summary, handle, indent=2)
        handle.write("\n")


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)

    if args.rate > 1.5:
        print("[warn] --rate {} is above ~1.5 req/s; the default 100 req/min "
              "per-IP rate limiter may return 429 (counted as an anomaly).".format(
                  args.rate))

    producer = ChaosProducer(args)
    started_wall = time.time()

    try:
        if not producer.bootstrap():
            finished_wall = time.time()
            summary = producer.build_summary(started_wall, finished_wall)
            producer.print_summary(summary)
            if args.json_report:
                write_json_report(args.json_report, summary)
            return 2
        producer.run_traffic()
        producer.final_checks()
    except KeyboardInterrupt:
        print("\n[main] interrupted - generating a partial summary")

    finished_wall = time.time()
    summary = producer.build_summary(started_wall, finished_wall)
    producer.print_summary(summary)

    if args.json_report:
        write_json_report(args.json_report, summary)
        print("JSON report written to {}".format(args.json_report))

    return 0 if summary["result"] == "PASS" else 1


if __name__ == "__main__":
    sys.exit(main())
