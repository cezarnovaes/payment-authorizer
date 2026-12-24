// Open-loop load on the authorizer: payments arrive at a fixed rate whether or not the service keeps up.
// run.sh starts it inside the cluster and gives the settings below. The last line of output is the result as JSON.
import http from 'k6/http';
import exec from 'k6/execution';
import encoding from 'k6/encoding';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const number = (name, otherwise) => Number(__ENV[name] || otherwise);
const RUN = __ENV.RUN || 'local';
const BASE_URL = __ENV.BASE_URL || 'http://authorizer:8080';
const RATE = number('RATE', 50); // payments started per second
const WARMUP = number('WARMUP', 20); // seconds at full rate, checked like the rest but left out of latency and throughput
const DURATION = number('DURATION', 60); // seconds measured
const MAX_VUS = number('MAX_VUS', 300);
const ACCOUNTS = number('ACCOUNTS', 200);
const HOT_ACCOUNTS = number('HOT_ACCOUNTS', 5); // they take 20% of the payments, so they fight for the same rows
const TIMEOUT = number('TIMEOUT', 5); // seconds before one attempt is given up
const TRACE = __ENV.TRACE === 'yes'; // also record when each operation started and ended
const DEADLINE = number('DEADLINE', 180); // seconds before an operation is given up: longer than an RDS failover

if (WARMUP + DURATION > 3000) throw new Error('Tokens last one hour and are not renewed: keep WARMUP + DURATION under 3000 s');

export const options = {
  scenarios: {
    payments: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: `${WARMUP + DURATION}s`,
      preAllocatedVUs: MAX_VUS, // k6 drops the payment while it creates a user, just when the service is slow
      maxVUs: MAX_VUS,
      // A payment is up to three operations, and each one deserves its whole deadline
      gracefulStop: `${3 * (DEADLINE + TIMEOUT)}s`,
    },
  },
  setupTimeout: '10m',
  summaryTrendStats: ['count', 'avg', 'med', 'p(95)', 'p(99)', 'p(99.9)', 'max'],
};

// First attempt: what one HTTP call took, whatever came back. Operation: from the first attempt to the final answer,
// with every retry and every wait in between. Both are wall-clock time as the client saw it.
const latency = {
  authorize: { first: new Trend('authorize_first_attempt', true), operation: new Trend('authorize_operation', true) },
  other: { first: new Trend('other_first_attempt', true), operation: new Trend('other_operation', true) },
};
const COUNTERS = [
  'operations_started', // minus confirmed = never confirmed, which also catches an iteration k6 cut short
  'operations_confirmed',
  'operations_given_up', // no answer before the deadline
  'operations_refused', // an answer that is neither a success nor "try again"
  'operations_wrong', // a success with the wrong numbers in it
  'operations_retried',
  'retries',
  // After a connection error or a timeout, when nobody knows if the operation happened. A lower bound: when a reused
  // connection dies, Go's HTTP client inside k6 sees the Idempotency-Key and resends once by itself, without telling
  'retries_network',
  'retries_503',
  'replays', // answers the service gave from memory: an earlier attempt had worked and its answer was lost
  'approved', 'declined', 'voided', 'captured_cents', 'refunded_cents', // what the client was told, for the audit
  'measured_authorizations', 'measured_operations', 'measured_requests',
];
const count = Object.fromEntries(COUNTERS.map((name) => [name, new Counter(name)]));

const now = () => exec.instance.currentTestRunDuration;
let loadStart; // of this VU's copy of the clock, set from setup()
const measuring = (at) => at >= loadStart + WARMUP * 1000 && at < loadStart + (WARMUP + DURATION) * 1000;

function token(client, scope) {
  const basic = encoding.b64encode(`${__ENV[`${client}_CLIENT_ID`]}:${__ENV[`${client}_CLIENT_SECRET`]}`);
  for (let attempt = 0; attempt < 10; attempt++) {
    const answer = http.post(__ENV.TOKEN_URL, { grant_type: 'client_credentials', scope },
      { headers: { Authorization: `Basic ${basic}` } });
    if (answer.status === 200) return answer.json('access_token');
    console.error(`token for ${client}: ${answer.status} ${answer.error}`);
    sleep(2);
  }
  return exec.test.abort(`No token for ${client}`);
}

// One attempt after another with the same key until there is an answer or the deadline passes.
function send(path, body, key, bearer, onAttempt) {
  const start = now();
  const params = {
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${bearer}`, 'Idempotency-Key': key },
    timeout: `${TIMEOUT}s`,
  };
  for (let attempt = 0; ; attempt++) {
    const answer = http.post(BASE_URL + path, body === null ? null : JSON.stringify(body), params);
    onAttempt(attempt, now() - start, answer);
    if (answer.status !== 0 && answer.status !== 503) return answer;
    // Exponential backoff with full jitter, never sooner than the service asked for
    const pause = Number(answer.headers['Retry-After'] || 0) + Math.random() * Math.min(2, 0.05 * 2 ** attempt);
    if (now() - start + pause * 1000 > DEADLINE * 1000) return null;
    sleep(pause);
    count.retries.add(1);
    (answer.status === 0 ? count.retries_network : count.retries_503).add(1);
  }
}

// A logical operation. Returns the answer's body when it is confirmed and right, null otherwise.
function operate(kind, path, body, key, bearer, status, isRight) {
  const start = now();
  const startedAt = Date.now();
  let attempts = 0;
  count.operations_started.add(1);
  const answer = send(path, body, key, bearer, (attempt, elapsed) => {
    attempts++;
    if (attempt === 0 && measuring(start)) latency[kind].first.add(elapsed);
    if (measuring(now())) count.measured_requests.add(1);
  });
  if (attempts > 1) count.operations_retried.add(1);
  if (answer === null) {
    count.operations_given_up.add(1);
    console.error(`GIVEN UP ${path} ${key}`);
    return null;
  }
  if (answer.headers['Idempotency-Replayed']) count.replays.add(1);
  if (answer.status !== status) {
    count.operations_refused.add(1);
    console.error(`REFUSED ${path} ${key}: ${answer.status} ${answer.body}`);
    return null;
  }
  const end = now();
  if (TRACE) trace.push(`${path.split('/').pop()},${startedAt},${Date.now()},${attempts},${answer.headers['Idempotency-Replayed'] ? 1 : 0}`);
  // Started in the window: a slow one counts even if it ends outside, or the worst cases would vanish
  if (measuring(start)) latency[kind].operation.add(end - start);
  if (measuring(end)) {
    count.measured_operations.add(1);
    if (kind === 'authorize') count.measured_authorizations.add(1);
  }
  const result = answer.json();
  count.operations_confirmed.add(1);
  if (!isRight(result)) {
    count.operations_wrong.add(1);
    console.error(`WRONG ${path} ${key}: ${answer.body}`);
    return null;
  }
  return result;
}

export function setup() {
  const issuer = token('ISSUER', 'authorizer/accounts');
  const merchant = token('MERCHANT', 'authorizer/payments');
  const open = (kind, i, openingBalance) => {
    const answer = send('/v1/accounts', { currency: 'USD', openingBalance }, `${RUN}-${kind}-${i}`, issuer, () => {});
    if (answer === null || answer.status !== 201) exec.test.abort(`Account not created: ${answer && answer.status} ${answer && answer.body}`);
    return answer.json('id');
  };
  const some = (kind, n, balance) => Array.from({ length: n }, (_, i) => open(kind, i, balance));
  const accounts = {
    normal: some('normal', ACCOUNTS, 1e11),
    hot: some('hot', HOT_ACCOUNTS, 1e12),
    // Enough for a few payments: most of what comes after is declined
    small: some('small', Math.max(1, Math.ceil(ACCOUNTS / 10)), 20000),
  };
  console.log('LOAD STARTED'); // run.sh waits for this line before it kills anything
  return { merchant, accounts, loadStart: now() };
}

// One line per payment, because the container's log is cut at 10 MB: what, start, end, attempts, 1 if replayed
let trace = [];

const pick = (list) => list[Math.floor(Math.random() * list.length)];

export default function (data) {
  trace = [];
  pay(data);
  if (trace.length > 0) console.log(`TRACE ${trace.join(' ')}`);
}

function pay(data) {
  loadStart = data.loadStart;
  const id = `${RUN}-${exec.scenario.iterationInTest}`;
  const dice = Math.random();
  const accountId = pick(dice < 0.2 ? data.accounts.hot : dice < 0.3 ? data.accounts.small : data.accounts.normal);
  const amount = 100 + Math.floor(Math.random() * 9900);

  const payment = operate('authorize', '/v1/authorizations', { accountId, amount, currency: 'USD', reference: id },
    `${id}-authorize`, data.merchant, 201, (a) => a.reference === id && a.amount === amount && a.accountId === accountId
      && (a.status === 'AUTHORIZED' ? a.held === amount : a.status === 'DECLINED' && a.held === 0));
  if (payment === null) return;
  if (payment.status === 'DECLINED') {
    count.declined.add(1);
    return;
  }
  count.approved.add(1);

  const change = (name, body, isRight) =>
    operate('other', `/v1/authorizations/${payment.id}/${name}`, body, `${id}-${name}-${body ? body.amount : ''}`, data.merchant, 200, isRight);
  const capture = (cents, total) => {
    const done = change('captures', { amount: cents }, (a) => a.captured === total && a.held === amount - total);
    if (done) count.captured_cents.add(cents);
    return done;
  };

  const next = Math.random();
  if (next < 0.4) {
    // Never the same two amounts, because the amount is part of the key
    const part = Math.floor(amount / 3);
    if (capture(part, part)) capture(amount - part, amount);
  } else if (next < 0.6) {
    if (change('void', null, (a) => a.status === 'VOIDED' && a.released === amount)) count.voided.add(1);
  } else if (next < 0.8) {
    const refund = Math.ceil(amount / 2);
    if (capture(amount, amount) && change('refunds', { amount: refund }, (a) => a.refunded === refund)) count.refunded_cents.add(refund);
  } // else: the hold stays open
}

export function handleSummary(data) {
  const values = (name) => (data.metrics[name] ? data.metrics[name].values : {});
  const total = (name) => values(name).count || 0;
  const ms = (name) => {
    const v = values(name);
    const round = (x) => (x === undefined ? null : Math.round(x * 100) / 100);
    return { count: v.count || 0, p50: round(v.med), p95: round(v['p(95)']), p99: round(v['p(99)']), 'p99.9': round(v['p(99.9)']), max: round(v.max) };
  };
  const perSecond = (name) => Math.round((total(name) / DURATION) * 10) / 10;
  const summary = {
    run: RUN,
    settings: { rate: RATE, warmupSeconds: WARMUP, measuredSeconds: DURATION, maxVus: MAX_VUS, accounts: ACCOUNTS, hotAccounts: HOT_ACCOUNTS, timeoutSeconds: TIMEOUT, deadlineSeconds: DEADLINE },
    throughputPerSecond: {
      authorizations: perSecond('measured_authorizations'),
      operations: perSecond('measured_operations'),
      requests: perSecond('measured_requests'),
    },
    latencyMs: {
      authorizeFirstAttempt: ms('authorize_first_attempt'),
      authorizeOperation: ms('authorize_operation'),
      otherFirstAttempt: ms('other_first_attempt'),
      otherOperation: ms('other_operation'),
    },
    // Payments that never started because every virtual user was busy. Above 0, the rate was not reached
    dropped_iterations: total('dropped_iterations'),
    never_confirmed: total('operations_started') - total('operations_confirmed'),
  };
  COUNTERS.filter((name) => !name.startsWith('measured_')).forEach((name) => { summary[name] = total(name); });
  // setup_data holds the tokens, so the raw data is never printed
  return { stdout: `\nSUMMARY BEGIN\n${JSON.stringify(summary, null, 2)}\nSUMMARY END\n` };
}
