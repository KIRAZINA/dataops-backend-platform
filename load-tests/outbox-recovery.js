// Outbox backlog / drain-rate observation scenario.
//
// Runs two k6 scenarios in parallel:
//   * ingest  - steady POST /api/v1/ingest/json traffic (writer key)
//   * poll    - GET /api/v1/outbox/stats once per POLL_INTERVAL_MS (admin key)
//
// While this runs, pause and unpause the Kafka broker to watch the queue build
// up and drain:
//   docker compose pause kafka
//   docker compose unpause kafka
//
// Requires the stack to be started with Kafka enabled
// (APP_KAFKA_ENABLED=true and --profile kafka); otherwise no outbox rows are
// written and the gauges stay at zero by design.
//
// Gauges: outbox_pending, outbox_published, outbox_failed
// Other:  outbox_stats_ok (Rate), outbox_poll_duration (Trend),
//         outbox_ingest_requests / outbox_ingest_201 (Counters)
//
// Usage:
//   k6 run load-tests/outbox-recovery.js
//   k6 run -e DURATION=5m -e INGEST_VUS=10 -e POLL_INTERVAL_MS=500 \
//          load-tests/outbox-recovery.js

import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Gauge, Rate, Trend } from 'k6/metrics';
import {
  API_KEY,
  BASE_URL,
  WRITER_API_KEY,
  authHeaders,
  randomInt,
  uniqueId,
} from './lib/common.js';

const DURATION = __ENV.DURATION || '2m';
const INGEST_VUS = Number(__ENV.INGEST_VUS || 5);
const POLL_VUS = Number(__ENV.POLL_VUS || 1);
const POLL_INTERVAL_MS = Number(__ENV.POLL_INTERVAL_MS || 1000);
const INGEST_SLEEP_MS = Number(__ENV.INGEST_SLEEP_MS || 250);
const SOURCE = __ENV.SOURCE || 'loadtest-outbox';

http.setResponseCallback(http.expectedStatuses(200, 201));

const outboxPending = new Gauge('outbox_pending');
const outboxPublished = new Gauge('outbox_published');
const outboxFailed = new Gauge('outbox_failed');
const outboxStatsOk = new Rate('outbox_stats_ok');
const outboxPollDuration = new Trend('outbox_poll_duration', true);
const outboxIngestRequests = new Counter('outbox_ingest_requests');
const outboxIngest201 = new Counter('outbox_ingest_201');

export const options = {
  scenarios: {
    ingest: {
      executor: 'constant-vus',
      exec: 'ingest',
      vus: INGEST_VUS,
      duration: DURATION,
    },
    poll: {
      executor: 'constant-vus',
      exec: 'pollOutbox',
      vus: POLL_VUS,
      duration: DURATION,
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    outbox_stats_ok: ['rate>0.99'],
    outbox_poll_duration: ['p(95)<1000'],
  },
};

export function ingest() {
  const res = http.post(
    BASE_URL + '/api/v1/ingest/json',
    JSON.stringify({
      amount: randomInt(1, 100000),
      orderId: uniqueId('outbox'),
      note: 'outbox-loadtest',
    }),
    {
      headers: authHeaders(WRITER_API_KEY, __VU, {
        'Content-Type': 'application/json',
        'X-Source': SOURCE,
      }),
      tags: { name: 'outbox_ingest' },
    }
  );

  outboxIngestRequests.add(1);
  if (res.status === 201) {
    outboxIngest201.add(1);
  }

  check(res, {
    'background ingest -> 201': function (r) {
      return r.status === 201;
    },
  });

  sleep(INGEST_SLEEP_MS / 1000);
}

export function pollOutbox() {
  const res = http.get(BASE_URL + '/api/v1/outbox/stats', {
    headers: authHeaders(API_KEY, __VU),
    tags: { name: 'outbox_stats' },
  });

  let ok = res.status === 200;
  if (ok) {
    try {
      const body = res.json();
      outboxPending.add(Number(body.PENDING || 0));
      outboxPublished.add(Number(body.PUBLISHED || 0));
      outboxFailed.add(Number(body.FAILED || 0));
    } catch (e) {
      ok = false;
    }
  }
  outboxStatsOk.add(ok);
  outboxPollDuration.add(res.timings.duration);

  check(res, {
    'outbox stats -> 200': function (r) {
      return r.status === 200;
    },
  });

  sleep(POLL_INTERVAL_MS / 1000);
}
