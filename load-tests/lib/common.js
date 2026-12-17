// Shared configuration and helpers for the Data Airlock k6 load-testing suite.
//
// Every value can be overridden with a k6 environment variable, for example:
//   k6 run -e BASE_URL=http://localhost:8080 -e WRITER_API_KEY=writer-key \
//          load-tests/ingest-mix.js
//
// Defaults intentionally mirror docker-compose.yml so a fresh local stack can
// be exercised without any extra flags.

export const BASE_URL = String(__ENV.BASE_URL || 'http://localhost:8080').replace(/\/+$/, '');

// PLATFORM_ADMIN key. docker-compose.yml defaults API_KEY to this value.
export const API_KEY = __ENV.API_KEY || 'dataops-secure-api-key-2026';

// Least-privilege keys fall back to the admin key, which is allowed to perform
// every operation. Set WRITER_API_KEY / READER_API_KEY to exercise RBAC under
// load exactly as a real deployment would.
export const WRITER_API_KEY = __ENV.WRITER_API_KEY || API_KEY;
export const READER_API_KEY = __ENV.READER_API_KEY || API_KEY;

// The server's RateLimitConfig allows 100 requests/minute per client IP.
// When the application is started with
//   APP_API_RATE_LIMIT_TRUST_FORWARDED_FOR=true
// set TRUST_FORWARDED_FOR=true here: each VU then presents a stable, unique
// X-Forwarded-For value and receives its own 100 req/min bucket. Leave it
// false (the server default) and keep the aggregate request rate below
// 100/min, or every VU will start receiving 429s.
export const TRUST_FORWARDED_FOR =
  String(__ENV.TRUST_FORWARDED_FOR || 'false').toLowerCase() === 'true';

// Build a valid IPv4 address that is stable for a given VU. The server only
// trusts X-Forwarded-For when explicitly configured to do so.
export function forwardedFor(vu) {
  const v = Math.max(0, Number(vu) || 0);
  const third = Math.floor(v / 250) % 250;
  const fourth = (v % 250) + 1;
  return '10.0.' + third + '.' + fourth;
}

// Auth + optional rate-limit-bucket headers for one request.
export function authHeaders(apiKey, vu, extra) {
  const headers = Object.assign({ 'X-API-Key': apiKey }, extra || {});
  if (TRUST_FORWARDED_FOR) {
    headers['X-Forwarded-For'] = forwardedFor(vu);
  }
  return headers;
}

// Inclusive random integer in [min, max].
export function randomInt(min, max) {
  return Math.floor(Math.random() * (max - min + 1)) + min;
}

// Short, collision-resistant identifier for payloads and idempotency keys.
export function uniqueId(prefix) {
  return String(prefix || 'id') + '-' + Date.now() + '-'
    + Math.random().toString(36).slice(2, 10);
}
