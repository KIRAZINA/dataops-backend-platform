// CSV batch ingestion baseline.
//
// Builds a CSV document in memory and uploads it through
// POST /api/v1/ingest/csv. The CSV is generated with unique order IDs so the
// workload stays representative of a fresh feed. No schema is registered for
// ("loadtest-csv", "CSV"), so the quality gate is pass-through and the expected
// response is 201 Created with one persisted record per row.
//
// Metrics:
//   csv_upload_duration  - end-to-end upload time (Trend, ms)
//   rows_per_second      - rows / upload seconds (Trend)
//   csv_rows_ingested    - total rows accepted (Counter)
//   csv_upload_bytes     - request body size (Trend)
//   csv_upload_ok        - upload success rate (Rate)
//
// Usage:
//   k6 run load-tests/csv-batch.js
//   k6 run -e ROWS_PER_UPLOAD=5000 -e ITERATIONS=10 load-tests/csv-batch.js

import http from 'k6/http';
import { check } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import {
  BASE_URL,
  WRITER_API_KEY,
  authHeaders,
  randomInt,
  uniqueId,
} from './lib/common.js';

const VUS = Number(__ENV.VUS || 1);
const ITERATIONS = Number(__ENV.ITERATIONS || 5);
const ROWS_PER_UPLOAD = Number(__ENV.ROWS_PER_UPLOAD || 1000);
const SOURCE = __ENV.SOURCE || 'loadtest-csv';
const TIMEOUT = __ENV.TIMEOUT || '180s';
const CHECK_BODY = String(__ENV.CHECK_BODY || 'false').toLowerCase() === 'true';

// A clean batch is 201. 422 is only expected if the CSV itself is malformed;
// treat it as a failure so a bad generator or a schema regression is visible.
http.setResponseCallback(http.expectedStatuses(201));

const csvUploadDuration = new Trend('csv_upload_duration', true);
const rowsPerSecond = new Trend('rows_per_second', true);
const csvRowsIngested = new Counter('csv_rows_ingested');
const csvUploadBytes = new Trend('csv_upload_bytes', true);
const csvUploadOk = new Rate('csv_upload_ok');

export const options = {
  vus: VUS,
  iterations: ITERATIONS,
  thresholds: {
    http_req_failed: ['rate<0.01'],
    csv_upload_ok: ['rate>0.99'],
    // Generous ceiling: this is a baseline, not a pass/fail SLA. The trend is
    // what matters when comparing IDENTITY vs SEQUENCE batching in v1.1.0.
    csv_upload_duration: ['p(95)<60000'],
  },
};

function buildCsv(rows) {
  const lines = ['orderId,amount,note'];
  for (let i = 0; i < rows; i++) {
    lines.push(uniqueId('csv') + ',' + randomInt(1, 100000) + ',loadtest');
  }
  return lines.join('\n');
}

export default function () {
  const csv = buildCsv(ROWS_PER_UPLOAD);
  const res = http.post(BASE_URL + '/api/v1/ingest/csv', csv, {
    headers: authHeaders(WRITER_API_KEY, __VU, {
      'Content-Type': 'text/csv',
      'X-Source': SOURCE,
    }),
    tags: { name: 'csv_ingest' },
    timeout: TIMEOUT,
  });

  const ok = res.status === 201;
  csvUploadOk.add(ok);
  csvUploadDuration.add(res.timings.duration);
  csvUploadBytes.add(csv.length);

  if (ok) {
    csvRowsIngested.add(ROWS_PER_UPLOAD);
    const seconds = Math.max(res.timings.duration / 1000, 0.001);
    rowsPerSecond.add(ROWS_PER_UPLOAD / seconds);
  }

  check(res, {
    'csv upload -> 201': function (r) {
      return r.status === 201;
    },
  });

  if (ok && CHECK_BODY) {
    // Optional: parsing the full response allocates one object per row. Only
    // enable this on a small ROWS_PER_UPLOAD value.
    check(res, {
      'csv response contains every row': function (r) {
        try {
          return Array.isArray(r.json()) && r.json().length === ROWS_PER_UPLOAD;
        } catch (e) {
          return false;
        }
      },
    });
  }
}
