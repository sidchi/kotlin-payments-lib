// k6 load test for payments-sample-service. Run it through loadtest/run.sh.
//
// The load is open-model (constant arrival rate): new work starts on schedule whether or not earlier requests have
// finished. A closed model (N users looping) slows its own offered load when the server slows down, which hides
// exactly the latency a load test is meant to find (coordinated omission).
import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';
import { Counter, Rate, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const RATE = Number(__ENV.RATE || 500); // new charges per second
const DURATION_S = Number(__ENV.DURATION_S || 60);
const WARMUP_S = Number(__ENV.WARMUP_S || 20);
const STRICT = __ENV.STRICT !== 'false'; // false for runs that are meant to saturate
const LABEL = __ENV.LABEL || 'run';

const REPLAY_SHARE = 0.1; // re-send a finished charge with the same key
const DUPLICATE_SHARE = 0.05; // two identical requests at once (a double click)

const newChargeMs = new Trend('new_charge_ms', true);
const replayMs = new Trend('replay_ms', true);
const completed = new Counter('completed_in_window');
const unavailable = new Rate('unavailable_status');
const unexpected = new Rate('unexpected_status');

// 202 (unknown outcome), 409 (duplicate in flight) and 503 (no processor could take it) are correct answers.
const EXPECTED = [200, 202, 409, 503];
http.setResponseCallback(http.expectedStatuses(...EXPECTED));

const arrivals = (duration, startTime) => ({
  executor: 'constant-arrival-rate',
  rate: RATE,
  timeUnit: '1s',
  duration: `${duration}s`,
  startTime: `${startTime}s`,
  preAllocatedVUs: 300,
  maxVUs: 1500,
});

// Listing a tagged sub-metric in the thresholds is what makes k6 report it; the loose ones are there for that.
const thresholds = {
  checks: ['rate==1'], // correctness holds at any load
  'new_charge_ms{scenario:steady}': [STRICT ? 'p(99)<1000' : 'max>=0'],
  'replay_ms{scenario:steady}': ['max>=0'],
  'completed_in_window{scenario:steady}': ['count>0'],
  // Only GBP lacks a fallback (see below), so about a third of the primary's 1% of 503s reach the client.
  'unavailable_status{scenario:steady}': [STRICT ? 'rate<0.006' : 'rate>=0'],
  'unexpected_status{scenario:steady}': ['rate==0'],
  'dropped_iterations{scenario:steady}': [STRICT ? 'count==0' : 'count>=0'],
};

export const options = {
  discardResponseBodies: false,
  summaryTrendStats: ['p(50)', 'p(95)', 'p(99)', 'max'],
  thresholds,
  scenarios: {
    // Same traffic as the measured run, reported separately, so JIT compilation doesn't count against p99.
    warmup: arrivals(WARMUP_S, 0),
    steady: arrivals(DURATION_S, WARMUP_S),
  },
};

export function setup() {
  return { run: `${Date.now()}` }; // keys are unique per run, so a re-run doesn't just replay the last one
}

function chargeRequest(key) {
  const currencies = ['USD', 'EUR', 'GBP'];
  const n = exec.scenario.iterationInTest;
  const currency = currencies[n % currencies.length];
  return {
    currency,
    method: 'POST',
    url: `${BASE_URL}/v1/charges`,
    body: JSON.stringify({
      amountMinor: 500 + (n % 5000),
      currency,
      customerId: `cus_synthetic_${n % 10000}`,
      card: { token: `tok_synthetic_${n % 10000}`, brand: n % 2 ? 'visa' : 'mastercard', last4: '4242', expiry: '12/29' },
    }),
    params: { headers: { 'Content-Type': 'application/json', 'Idempotency-Key': key } },
  };
}

function record(response, currency) {
  unavailable.add(response.status === 503);
  unexpected.add(!EXPECTED.includes(response.status));
  // Tessera doesn't settle in GBP, so only a GBP charge has nowhere to go when the primary answers 503.
  check(response, { 'a 503 only happens where there is no fallback': (r) => r.status !== 503 || currency === 'GBP' });
  if (Date.now() - exec.scenario.startTime <= (exec.scenario.name === 'steady' ? DURATION_S : WARMUP_S) * 1000) {
    completed.add(1);
  }
}

const send = (r) => http.post(r.url, r.body, r.params);

const chargeId = (response) => response.json('chargeId');

export default function (data) {
  const request = chargeRequest(`${data.run}:${exec.scenario.name}:${exec.scenario.iterationInTest}`);
  const roll = Math.random();

  if (roll < DUPLICATE_SHARE) {
    const [a, b] = http.batch([request, request]);
    [a, b].forEach((response) => record(response, request.currency));
    check([a, b], {
      'concurrent duplicates never create two charges': ([x, y]) =>
        x.status !== 200 || y.status !== 200 || chargeId(x) === chargeId(y),
    });
    return;
  }

  const first = send(request);
  record(first, request.currency);
  newChargeMs.add(first.timings.duration);

  if (roll < DUPLICATE_SHARE + REPLAY_SHARE && first.status === 200) {
    const again = send(request);
    record(again, request.currency);
    replayMs.add(again.timings.duration);
    check(again, {
      'a replay is marked as one': (r) => r.headers['Idempotent-Replayed'] === 'true',
      'a replay returns the original charge': (r) => chargeId(r) === chargeId(first),
    });
  }
}

export function handleSummary(data) {
  const values = (name) => (data.metrics[`${name}{scenario:steady}`] || { values: {} }).values;
  const ms = (v) => (v === undefined ? '-' : `${v.toFixed(0)} ms`);
  const latency = values('new_charge_ms');
  const percent = (name) => `${((values(name).rate || 0) * 100).toFixed(2)}%`;
  const row = [
    LABEL,
    `${RATE}/s`,
    `${((values('completed_in_window').count || 0) / DURATION_S).toFixed(0)}/s`,
    ms(latency['p(50)']),
    ms(latency['p(95)']),
    ms(latency['p(99)']),
    ms(latency.max),
    ms(values('replay_ms')['p(99)']),
    percent('unavailable_status'),
    percent('unexpected_status'),
    `${values('dropped_iterations').count || 0}`,
  ];
  const checks = data.metrics.checks.values;
  const out = {
    stdout: `\n${LABEL}: ${checks.passes} checks passed, ${checks.fails} failed\n| ${row.join(' | ')} |\n`,
  };
  if (__ENV.ROW_FILE) out[__ENV.ROW_FILE] = `| ${row.join(' | ')} |\n`;
  return out;
}
