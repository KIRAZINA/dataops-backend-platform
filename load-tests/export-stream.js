// Export streaming baseline for /api/v1/storage/export/{json,csv,binary}.
//
// By default responses are not buffered in k6 (responseType "none" plus
// discardResponseBodies), so a multi-megabyte export does not consume the load
// generator's RAM. Status, Content-Type, TTFB and total transfer time are still
// measured. Set CHECK_BODY=true against a small dataset to additionally assert
// that the body is non-empty and starts with a plausible prefix.
//
// Metrics:
//   export_ttfb      - time to first byte, i.e. k6 timings.waiting (Trend, ms)
//   export_duration  - total request duration (Trend, ms)
//   export_bytes     - Content-Length when the server advertises it (Trend)
//   export_ok        - 200 rate (Rate)
//   export_requests  - request count, tagged by format (Counter)
//
// Usage:
//   k6 run load-tests/export-stream.js
//   k6 run -e VUS=4 -e DURATION=1m -e FORMATS=json,csv load-tests/export-stream.js
//   k6 run -e CHECK_BODY=true load-tests/export-stream.js   # small dataset only

import http from 'k6/http';
import { check } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import { BASE_URL, READER_API_KEY, authHeaders } from './lib/common.js';

const VUS = Number(__ENV.VUS || 2);
const DURATION = __ENV.DURATION || '30s';
const TIMEOUT = __ENV.TIMEOUT || '180s';
const CHECK_BODY = String(__ENV.CHECK_BODY || 'false').toLowerCase() === 'true';
const FORMATS = String(__ENV.FORMATS || 'json,csv,binary')
  .split(',')
  .map(function (value) { return value.trim(); })
  .filter(function (value) { return value.length > 0; });

http.setResponseCallback(http.expectedStatuses(200));

const exportTtfb = new Trend('export_ttfb', true);
const exportDuration = new Trend('export_duration', true);
const exportBytes = new Trend('export_bytes', true);
const exportOk = new Rate('export_ok');
const exportRequests = new Counter('export_requests');

export const options = {
  vus: VUS,
  duration: DURATION,
  discardResponseBodies: !CHECK_BODY,
  thresholds: {
    http_req_failed: ['rate<0.01'],
    export_ok: ['rate>0.99'],
    export_ttfb: ['p(95)<2000'],
    export_duration: ['p(95)<15000'],
  },
};

function bodyPrefixLooksValid(format, body) {
  if (typeof body !== 'string' || body.length === 0) {
    return false;
  }
  const trimmed = body.replace(/^\s+/, '');
  if (format === 'json') {
    return trimmed.charAt(0) === '[' || trimmed.charAt(0) === '{';
  }
  if (format === 'csv') {
    return body.indexOf(',') !== -1 || body.indexOf('\n') !== -1;
  }
  // Binary: any non-empty payload is sufficient here; the format is validated
  // by BinaryRecordSerializer's own round-trip tests, not by k6.
  return true;
}

export default function () {
  const format = FORMATS[__ITER % FORMATS.length];
  const res = http.get(BASE_URL + '/api/v1/storage/export/' + format, {
    headers: authHeaders(READER_API_KEY, __VU),
    tags: { name: 'export_' + format },
    responseType: CHECK_BODY ? 'text' : 'none',
    timeout: TIMEOUT,
  });

  const ok = res.status === 200;
  exportOk.add(ok, { format: format });
  exportRequests.add(1, { format: format });
  exportTtfb.add(res.timings.waiting, { format: format });
  exportDuration.add(res.timings.duration, { format: format });

  const contentLength = Number(res.headers['Content-Length']);
  if (isFinite(contentLength) && contentLength > 0) {
    exportBytes.add(contentLength, { format: format });
  }

  check(res, {
    ['export ' + format + ' -> 200']: function (r) {
      return r.status === 200;
    },
    'content type is present': function (r) {
      return typeof r.headers['Content-Type'] === 'string'
        && r.headers['Content-Type'].length > 0;
    },
  });

  if (CHECK_BODY) {
    check(res, {
      'body is non-empty': function (r) {
        return typeof r.body === 'string' && r.body.length > 0;
      },
      'body prefix looks valid': function (r) {
        return bodyPrefixLooksValid(format, r.body);
      },
    });
  } else {
    check(res, {
      'body was discarded to protect k6 RAM': function (r) {
        return r.body === null || r.body === '';
      },
    });
  }
}
