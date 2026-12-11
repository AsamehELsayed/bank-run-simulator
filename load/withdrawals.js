// k6 load script: VUS concurrent users withdraw 1.00 EGP each from random customers of one fresh bank.
import http from 'k6/http';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://host.docker.internal:8181';
const CUSTOMERS = 1000;
const BALANCE = 10000000;

const settled = new Counter('settled');
const busy = new Counter('busy_503');
const unexpected = new Counter('unexpected');
const noResponse = new Counter('no_response');
const settledDuration = new Trend('settled_duration', true);

export const options = {
  scenarios: {
    withdrawals: { executor: 'constant-vus', vus: Number(__ENV.VUS || 5000), duration: __ENV.DURATION || '60s' },
  },
  summaryTrendStats: ['p(50)', 'p(99)', 'max'],
  setupTimeout: '120s',
};

export function setup() {
  const run = `${Date.now()}`;
  const body = {
    name: `load ${run}`,
    currency: 'EGP',
    assets: { cashMinor: CUSTOMERS * BALANCE + 100000, hqlaL1Minor: 0, hqlaL2aMinor: 0, loansMinor: 0 },
    deposits: Array.from({ length: CUSTOMERS }, () => ({ balanceMinor: BALANCE })),
  };
  const res = http.post(`${BASE}/api/banks`, JSON.stringify(body), {
    headers: { 'Content-Type': 'application/json', 'Idempotency-Key': `bank-${run}` },
    timeout: '120s',
  });
  if (res.status !== 201) {
    throw new Error(`bank creation failed: ${res.status} ${res.body}`);
  }
  return { run, accounts: res.json('depositAccountIds') };
}

export default function (data) {
  const account = data.accounts[Math.floor(Math.random() * data.accounts.length)];
  const res = http.post(`${BASE}/api/accounts/${account}/withdrawals`,
    JSON.stringify({ amountMinor: 100, currency: 'EGP' }), {
      headers: {
        'Content-Type': 'application/json',
        'Idempotency-Key': `${data.run}-${exec.vu.idInTest}-${exec.vu.iterationInScenario}`,
      },
      tags: { name: 'withdrawal' },
    });
  if (res.status === 201) {
    settled.add(1);
    settledDuration.add(res.timings.duration);
  } else if (res.status === 503) {
    busy.add(1);
  } else if (res.status === 0) {
    noResponse.add(1); // refused or timed out before any HTTP answer
  } else {
    unexpected.add(1, { status: String(res.status) });
  }
}

export function handleSummary(data) {
  const v = (name, key) => (data.metrics[name] ? data.metrics[name].values[key] : 0);
  const line = JSON.stringify({
    settled: v('settled', 'count'),
    rps: Math.round(v('settled', 'rate')),
    p50ms: Math.round(v('settled_duration', 'p(50)')),
    p99ms: Math.round(v('settled_duration', 'p(99)')),
    busy503: v('busy_503', 'count'),
    noResponse: v('no_response', 'count'),
    unexpected: v('unexpected', 'count'),
  });
  return { stdout: `RESULT ${line}\n` };
}
