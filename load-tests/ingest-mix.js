// Mixed JSON ingestion workload for the Data Airlock baseline.
//
// Traffic mix (configurable via VALID_PCT / REPLAY_PCT, default 70/15/15):
//   * valid      -> POST /api/v1/ingest/json, expect 201 Created
//   * replay     -> same (source, Idempotency-Key) as a seeded record,
//                   expect 200 OK + X-Idempotent-Replay: true
//   * invalid    -> payload violates the registered schema,
//                   expect 422 Unprocessable Entity + quarantineId
//
// The schema is registered once in setup() using the admin key. A small pool of
// replay keys is seeded there as well, so the replay branch is deterministic:
// every replay request hits an existing row and returns 200.
//
// Usage:
//   k6 run load-tests/ingest-mix.js
//   k6 run -e VUS=20 -e DURATION=1m -e TRUST_FORWARDED_FOR=true load-tests/ingest-mix.js

import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import {
  API_KEY,
  BASE_URL,
  WRITER_API_KEY,
  authHeaders,
  randomInt,
  uniqueId,
} from './lib/common.js';

const VUS = Number(__ENV.VUS || 10);
const DURATION = __ENV.DURATION || '30s';
const SLEEP_MS = Number(__ENV.SLEEP_MS || 250);
const SOURCE = __ENV.SOURCE || 'loadtest';
const REPLAY_POOL = Number(__ENV.REPLAY_POOL || 5);
const VALID_PCT = Number(__ENV.VALID_PCT || 70);
const REPLAY_PCT = Number(__ENV.REPLAY_PCT || 15);

// Intentional 422s are a normal outcome for this scenario and must not count
// towards http_req_failed. Anything else (429, 500, ...) does.
http.setResponseCallback(http.expectedStatuses(200, 201, 422));

const ingested201 = new Counter('ingested_201');
const replayed200 = new Counter('replayed_200');
const quarantined422 = new Counter('quarantined_422');
const unexpectedStatus = new Counter('unexpected_status');
const ingestLatency = new Trend('ingest_latency_ms', true);
const ingestOutcomeOk = new Rate('ingest_outcome_ok');

export const options = {
  vus: VUS,
  duration: DURATION,
  // Bodies are small; keep them so the 422 quarantineId can be asserted.
  discardResponseBodies: false,
  thresholds: {
    http_req_failed: ['rate<0.01'],
    http_req_duration: ['p(95)<500', 'p(99)<1000'],
    // Any unexpected status (notably 429 from the rate limiter) fails the run
    // loudly instead of silently polluting the baseline.
    unexpected_status: ['count==0'],
    ingest_outcome_ok: ['rate>0.99'],
    ingested_201: ['count>0'],
  },
};

const SCHEMA = {
  type: 'object',
  properties: {
    amount: { type: 'number' },
    orderId: { type: 'string' },
    note: { type: 'string' },
  },
  required: ['amount', 'orderId'],
  additionalProperties: true,
};

export function setup() {
  const schemaRes = http.put(
    BASE_URL + '/api/v1/schemas/' + SOURCE + '/JSON',
    JSON.stringify(SCHEMA),
    {
      headers: authHeaders(API_KEY, 0, { 'Content-Type': 'application/json' }),
      tags: { name: 'schema_upsert' },
    }
  );
  if (schemaRes.status !== 200) {
    throw new Error('Schema registration failed: ' + schemaRes.status + ' ' + schemaRes.body);
  }

  // Seed the replay pool. Each key produces one 201 now and 200 on every
  // subsequent reuse, which is exactly what the replay branch relies on.
  for (let i = 0; i < REPLAY_POOL; i++) {
    const key = SOURCE + '-replay-' + i;
    const seedRes = http.post(
      BASE_URL + '/api/v1/ingest/json',
      JSON.stringify({ amount: i + 1, orderId: 'seed-' + i, note: 'replay-seed' }),
      {
        headers: authHeaders(WRITER_API_KEY, 0, {
          'Content-Type': 'application/json',
          'X-Source': SOURCE,
          'Idempotency-Key': key,
        }),
        tags: { name: 'replay_seed' },
      }
    );
    if (seedRes.status !== 201) {
      throw new Error('Replay seed ' + key + ' failed: ' + seedRes.status + ' ' + seedRes.body);
    }
  }

  let version = null;
  try {
    version = schemaRes.json('version');
  } catch (e) {
    // Version is informational only; never fail setup because of it.
  }
  return { schemaVersion: version };
}

export default function () {
  const roll = Math.random() * 100;
  let outcome;
  let expectedStatus;
  let res;

  if (roll < VALID_PCT) {
    outcome = 'valid';
    expectedStatus = 201;
    res = http.post(
      BASE_URL + '/api/v1/ingest/json',
      JSON.stringify({
        amount: randomInt(1, 100000),
        orderId: uniqueId('ord'),
        note: 'loadtest-valid',
      }),
      {
        headers: authHeaders(WRITER_API_KEY, __VU, {
          'Content-Type': 'application/json',
          'X-Source': SOURCE,
        }),
        tags: { name: 'ingest_valid' },
      }
    );
  } else if (roll < VALID_PCT + REPLAY_PCT) {
    outcome = 'replay';
    expectedStatus = 200;
    const key = SOURCE + '-replay-' + randomInt(0, REPLAY_POOL - 1);
    res = http.post(
      BASE_URL + '/api/v1/ingest/json',
      JSON.stringify({
        amount: randomInt(1, 100000),
        orderId: uniqueId('replay'),
        note: 'loadtest-replay',
      }),
      {
        headers: authHeaders(WRITER_API_KEY, __VU, {
          'Content-Type': 'application/json',
          'X-Source': SOURCE,
          'Idempotency-Key': key,
        }),
        tags: { name: 'ingest_replay' },
      }
    );
  } else {
    outcome = 'invalid';
    expectedStatus = 422;
    res = http.post(
      BASE_URL + '/api/v1/ingest/json',
      // amount is a string, which violates { "amount": { "type": "number" } }.
      JSON.stringify({ amount: 'not-a-number', orderId: uniqueId('bad') }),
      {
        headers: authHeaders(WRITER_API_KEY, __VU, {
          'Content-Type': 'application/json',
          'X-Source': SOURCE,
        }),
        tags: { name: 'ingest_invalid' },
      }
    );
  }

  const statusMatches = res.status === expectedStatus;
  ingestOutcomeOk.add(statusMatches, { outcome: outcome });
  ingestLatency.add(res.timings.duration, { outcome: outcome });

  if (res.status === 201) {
    ingested201.add(1);
  } else if (res.status === 200) {
    replayed200.add(1);
  } else if (res.status === 422) {
    quarantined422.add(1);
  } else {
    unexpectedStatus.add(1, { outcome: outcome, status: String(res.status) });
  }

  check(res, {
    ['outcome ' + outcome + ' -> ' + expectedStatus]: function (r) {
      return r.status === expectedStatus;
    },
  });

  if (outcome === 'replay') {
    check(res, {
      'replay response carries X-Idempotent-Replay': function (r) {
        return r.headers['X-Idempotent-Replay'] === 'true';
      },
    });
  }

  if (outcome === 'invalid') {
    check(res, {
      '422 body carries quarantineId': function (r) {
        try {
          return r.json('quarantineId') !== null && r.json('quarantineId') !== undefined;
        } catch (e) {
          return false;
        }
      },
    });
  }

  sleep(SLEEP_MS / 1000);
}
