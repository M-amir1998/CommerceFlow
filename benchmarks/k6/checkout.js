// CommerceFlow checkout workloads for k6, run by benchmarks/run_benchmarks.py inside the Compose
// network (gateway at api-gateway:8080, Keycloak at keycloak:8080). Synthetic data only; the
// payment provider is simulated. Never point this at anything but the local stack.
//
// MODE (env):
//   accept       closed model: VUS clients place orders back to back for DURATION (no waiting
//                for the outcome; completion is measured from the database afterwards)
//   limited      ATTEMPTS purchases of one unit, shared by VUS clients (limited-stock study)
//   idempotency  VUS clients share KEYS idempotency keys (several clients per key at the same
//                time); each sends its key REPEAT times, then once with a different body
//
// Secrets come from the environment (KC_CI_CUSTOMER_SECRET) and are never printed.
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

const GW = __ENV.GATEWAY || 'http://api-gateway:8080';
const KC = __ENV.KEYCLOAK || 'http://keycloak:8080';
const MODE = __ENV.MODE || 'accept';
const SKU = __ENV.SKU;
const VUS = parseInt(__ENV.VUS || '10', 10);

const accepted = new Counter('orders_accepted');
const rejected4xx = new Counter('orders_rejected_4xx');
const rateLimited = new Counter('orders_rate_limited');
const failed5xx = new Counter('orders_failed_5xx');
const transportErrors = new Counter('orders_transport_errors');
const sameOrder = new Counter('idempotent_same_order');
const otherOrder = new Counter('idempotent_other_order');
const conflicts = new Counter('idempotent_conflict_409');
const placeLatency = new Trend('place_latency', true);
// Every answer by status code, so refusals and failures can be told apart in the results.
const STATUSES = [400, 401, 403, 404, 409, 413, 422, 429, 500, 502, 503, 504];
const byStatus = {};
for (const st of STATUSES) {
  byStatus[st] = new Counter(`status_${st}`);
}
const otherStatus = new Counter('status_other');

function scenarios() {
  if (MODE === 'limited') {
    return {
      limited: {
        executor: 'shared-iterations',
        vus: VUS,
        iterations: parseInt(__ENV.ATTEMPTS || '500', 10),
        maxDuration: '5m',
      },
    };
  }
  if (MODE === 'idempotency') {
    return {
      idempotency: {
        executor: 'per-vu-iterations',
        vus: VUS,
        iterations: 1,
        maxDuration: '3m',
      },
    };
  }
  return {
    accept: { executor: 'constant-vus', vus: VUS, duration: __ENV.DURATION || '60s' },
  };
}

export const options = {
  scenarios: scenarios(),
  // Resource guard on the client side: stop early when most requests fail at the transport level.
  thresholds: {
    orders_transport_errors: [{ threshold: 'count<200', abortOnFail: true }],
  },
  summaryTrendStats: ['count', 'min', 'med', 'avg', 'p(90)', 'p(95)', 'p(99)', 'max'],
  discardResponseBodies: false,
};

// One token for the whole run (client credentials, 300 s lifetime). Runs are kept shorter than
// that; a longer run would need a refresh.
export function setup() {
  const r = http.post(
    `${KC}/realms/commerceflow/protocol/openid-connect/token`,
    {
      grant_type: 'client_credentials',
      client_id: 'commerceflow-ci-customer',
      client_secret: __ENV.KC_CI_CUSTOMER_SECRET,
    },
    { tags: { name: 'token' } },
  );
  if (r.status !== 200) {
    throw new Error(`token request failed with HTTP ${r.status}`);
  }
  return { token: r.json('access_token') };
}

function place(token, key, body) {
  const r = http.post(`${GW}/api/v1/orders`, body, {
    headers: {
      Authorization: `Bearer ${token}`,
      'Content-Type': 'application/json',
      'Idempotency-Key': key,
    },
    tags: { name: 'place_order' },
  });
  if (r.status !== 202 && r.status !== 0) {
    (byStatus[r.status] || otherStatus).add(1);
  }
  if (r.status === 0) {
    transportErrors.add(1);
  } else if (r.status === 202) {
    accepted.add(1);
    placeLatency.add(r.timings.duration);
  } else if (r.status === 429) {
    rateLimited.add(1);
  } else if (r.status >= 500) {
    failed5xx.add(1);
  } else {
    rejected4xx.add(1);
  }
  return r;
}

const ORDER = JSON.stringify({ items: [{ sku: SKU, quantity: 1 }] });

export default function (data) {
  const vu = exec.vu.idInTest;
  const it = exec.scenario.iterationInTest;
  if (MODE === 'idempotency') {
    const keys = parseInt(__ENV.KEYS || '5', 10);
    const key = `bench-idem-${__ENV.RUN_ID}-${__ENV.STUDY}-${vu % keys}`;
    const repeat = parseInt(__ENV.REPEAT || '10', 10);
    let first = null;
    for (let i = 0; i < repeat; i++) {
      const r = place(data.token, key, ORDER);
      if (r.status === 202) {
        const id = r.json('id');
        if (first === null) {
          first = id;
        } else if (id === first) {
          sameOrder.add(1);
        } else {
          otherOrder.add(1);
        }
      }
    }
    // Same key, different body: must be refused, not create a second order.
    const mismatch = place(
      data.token,
      key,
      JSON.stringify({ items: [{ sku: SKU, quantity: 2 }] }),
    );
    if (mismatch.status === 409) {
      conflicts.add(1);
    }
    check(mismatch, { 'mismatching body is a conflict': (r) => r.status === 409 });
    return;
  }
  // The study name keeps keys unique across the k6 runs of one benchmark run.
  place(data.token, `bench-${__ENV.RUN_ID}-${__ENV.STUDY}-${vu}-${it}`, ORDER);
}

export function handleSummary(data) {
  return { '/results/k6-summary.json': JSON.stringify(data, null, 2) };
}
