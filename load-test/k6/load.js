// 부하 시나리오. run.sh 가 SCENARIO, RUN_ID, RESULT_FILE 을 넣어 한 번에 하나씩 돌린다.
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter, Gauge, Trend } from 'k6/metrics';
import { approve, dashboard, inProgress, pay, readMetrics, stub, waitForResult } from './client.js';

const USERS = 200;
const PEAK_RATE = 12; // 점심 피크에 순간적으로 몰리는 초당 결제 수(가정). README 의 "가정" 참고
const LADDER = [6, 12, 25, 50];
const LADDER_STEP_SECONDS = 15;
const APP_CPUS = 2;

// 응답을 기다리는 요청마다 가상 사용자가 하나씩 묶인다. 응답이 8초까지 늦어져도 정한 속도로 보낼 수 있게 미리 만들어 둔다
const steady = (execName, rate, seconds, startSeconds = 0) => ({
  executor: 'constant-arrival-rate', exec: execName, rate, timeUnit: '1s',
  duration: `${seconds}s`, startTime: `${startSeconds}s`, preAllocatedVUs: rate * 8, maxVUs: rate * 8, gracefulStop: '60s',
});
const once = (execName, maxDuration) => ({ executor: 'per-vu-iterations', exec: execName, vus: 1, iterations: 1, maxDuration });

const ladderSeconds = LADDER.length * LADDER_STEP_SECONDS;
const ladderSteps = Object.fromEntries(
  LADDER.map((rate, i) => [`rate_${rate}`, steady('payKnown', rate, LADDER_STEP_SECONDS, i * LADDER_STEP_SECONDS)]));

// seconds: 지표를 모으는 시간. stub: 시작할 때 대역 서버에 넣을 설정. waiting: 미리 만들어 둘 입금 대기 건수
const SCENARIOS = {
  warmup: { seconds: 20, stub: { geminiDelayMs: 100, depositArrivalMs: 0 }, load: { main: steady('lunch', PEAK_RATE, 20) } },

  known: { seconds: 40, load: { main: steady('payKnown', PEAK_RATE, 40) } },
  'unknown-1s': { seconds: 30, stub: { geminiDelayMs: 1000 }, load: { main: steady('payUnknown', PEAK_RATE, 30) } },
  'unknown-3s': { seconds: 30, stub: { geminiDelayMs: 3000 }, load: { main: steady('payUnknown', PEAK_RATE, 30) } },
  'unknown-10s': { seconds: 30, stub: { geminiDelayMs: 10000 }, load: { main: steady('payUnknown', PEAK_RATE, 30) } },

  'poller-0': { seconds: 30, waiting: 0, load: {} },
  'poller-20': { seconds: 40, waiting: 20, load: {} },
  'poller-60': { seconds: 45, waiting: 60, load: {} },
  // 1~4번 사용자의 주문은 체결되지 않는다. 5번 사용자의 입금이 같은 순간에 도착했을 때 매수까지 얼마나 기다리는지 본다
  'poller-unfilled': { seconds: 45, waiting: 5, stub: { unfilledUserMax: 4 }, load: { main: once('waitBehindUnfilledOrders', '120s') } },

  lunch: {
    seconds: 100,
    // 승인한 뒤 60초 만에 2차 인증을 마친다고 가정한다
    stub: { depositArrivalMs: 60000 },
    load: {
      main: {
        executor: 'ramping-arrival-rate', exec: 'lunch', startRate: 5, timeUnit: '4s', // 5건/4초 = 초당 1.25건
        stages: [
          { target: 5, duration: '15s' }, { target: PEAK_RATE * 4, duration: '5s' },
          { target: PEAK_RATE * 4, duration: '45s' }, { target: 5, duration: '5s' }, { target: 5, duration: '15s' },
        ],
        preAllocatedVUs: 150, maxVUs: 500, gracefulStop: '180s',
      },
    },
  },

  ladder: { seconds: ladderSeconds, load: ladderSteps },
  'ladder-limit': { seconds: ladderSeconds, stub: { tickerLimitPerSecond: 10 }, load: ladderSteps },
};

const name = __ENV.SCENARIO;
const scenario = SCENARIOS[name];
if (!scenario) throw new Error(`없는 시나리오: ${name}. 있는 것: ${Object.keys(SCENARIOS).join(', ')}`);

export const options = {
  scenarios: {
    ...scenario.load,
    monitor: { executor: 'constant-vus', exec: 'monitor', vus: 1, duration: `${scenario.seconds}s`, gracefulStop: '5s' },
  },
  setupTimeout: '120s',
  summaryTrendStats: ['count', 'min', 'med', 'p(95)', 'max'],
};

const paymentMs = new Trend('payment_ms');
const approveMs = new Trend('approve_ms');
const dashboardMs = new Trend('dashboard_ms');
const purchaseMs = new Trend('purchase_ms');
const blockedPurchaseMs = new Trend('blocked_purchase_ms');
const paymentSent = new Counter('payment_sent');
const paymentOk = new Counter('payment_ok');
const unknownSent = new Counter('unknown_sent');
const fallbackCoin = new Counter('fallback_coin');
const otherFailed = new Counter('other_failed');

const depositPollMs = new Trend('deposit_poll_ms');
const appCpu = new Trend('app_cpu_percent');
const appThreads = new Trend('app_threads');
const dbPending = new Trend('db_pending');
const dbAcquireMaxMs = new Trend('db_acquire_max_ms');
const cpuCount = new Gauge('app_cpu_count');
const stubGauges = Object.fromEntries(
  ['gemini', 'ticker', 'tickerRejected', 'depositRequest', 'order', 'unknown'].map(key => [key, new Gauge(`stub_${key}`)]));

// 계단 시나리오는 단계마다 따로 모은다
const isLadder = name.startsWith('ladder');
const byRate = {};
if (isLadder) {
  LADDER.forEach(rate => {
    byRate[rate] = { payment: new Trend(`payment_ms_at_${rate}`), cpu: new Trend(`app_cpu_percent_at_${rate}`), pending: new Trend(`db_pending_at_${rate}`), fallback: new Counter(`fallback_coin_at_${rate}`) };
  });
}

const userOf = i => (i % USERS) + 1;
const transactionId = i => `lt-${__ENV.RUN_ID}-${exec.scenario.name}-${i}`;
// 번호의 자릿수를 고정한다. 사전은 "가맹점 이름에 키워드가 들어 있는지"로 찾으므로, 앞 번호가 뒤 번호에 들어 있으면 사전에 있는 가맹점이 된다
const unknownMerchant = i => `신규가맹점${__ENV.RUN_ID}${String(i).padStart(7, '0')}`;
const KNOWN_MERCHANT = '사전가맹점0001';

function sendPayment(i, { known, invested, rate }) {
  const userId = userOf(i);
  paymentSent.add(1);
  if (!known) unknownSent.add(1);
  const response = pay({
    userId, merchant: known ? KNOWN_MERCHANT : unknownMerchant(i), transactionId: transactionId(i),
    amount: invested ? 4500 : 10000, // 만 원 단위 올림 규칙에서 잔돈이 5,500원(투자) 또는 0원(투자하지 않음)
  });
  paymentMs.add(response.timings.duration);
  if (rate) byRate[rate].payment.add(response.timings.duration);
  if (response.status !== 200) return null;

  paymentOk.add(1);
  const { paymentEventId, market } = response.json('data');
  if (market === 'KRW-BTC') {
    fallbackCoin.add(1);
    if (rate) byRate[rate].fallback.add(1);
  }
  return paymentEventId;
}

export function payKnown() {
  const rate = isLadder ? Number(exec.scenario.name.split('_')[1]) : null;
  sendPayment(exec.scenario.iterationInTest, { known: true, invested: true, rate });
}

export function payUnknown() {
  sendPayment(exec.scenario.iterationInTest, { known: false, invested: true });
}

// 결제 100건마다 투자 대상 50건, 그중 승인 15건, 사전에 없는 가맹점 10건, 대시보드 조회 50건.
// 난수 대신 순번으로 정해 몇 번을 돌려도 같은 요청이 같은 순서로 나가게 한다
export function lunch() {
  const i = exec.scenario.iterationInTest;
  const userId = userOf(i);
  const kind = (i * 19) % 100;
  const eventId = sendPayment(i, { known: (i * 29) % 100 >= 10, invested: kind < 50 });

  if ((i * 9) % 100 < 50) {
    const response = dashboard(userId);
    dashboardMs.add(response.timings.duration);
    if (response.status !== 200) otherFailed.add(1);
  }
  if (kind < 15 && eventId) purchase(userId, eventId);
}

function purchase(userId, eventId) {
  const startedAt = Date.now();
  const approved = approve(userId, eventId);
  approveMs.add(approved.timings.duration);
  if (approved.status !== 200) return otherFailed.add(1);

  const result = waitForResult(userId, eventId);
  if (result.status !== 200 || !result.body.includes('SUCCESS')) return otherFailed.add(1);
  purchaseMs.add(Date.now() - startedAt);
}

export function waitBehindUnfilledOrders({ waiting }) {
  const { userId, eventId } = waiting[waiting.length - 1];
  const arrivedAt = Date.now();
  stub.control({ depositArrivalMs: 0 });
  while (inProgress(userId).json('data').some(payment => payment.eventId === eventId)) sleep(0.3);
  blockedPurchaseMs.add(Date.now() - arrivedAt);
}

const previous = {};
function increase(key, value) {
  const before = previous[key];
  previous[key] = value;
  return before === undefined ? null : value - before;
}

export function monitor() {
  const [poll, cpuTime, cpus, threads, pending, acquire] = readMetrics([
    'tasks.scheduled.execution?tag=code.function:pollDepositStatus', 'process.cpu.time', 'system.cpu.count',
    'jvm.threads.live', 'hikaricp.connections.pending', 'hikaricp.connections.acquire',
  ]);
  const rate = isLadder ? LADDER[Math.min(LADDER.length - 1, Math.floor(exec.instance.currentTestRunDuration / 1000 / LADDER_STEP_SECONDS))] : null;

  const elapsedMs = increase('now', Date.now());
  const usedCpuMs = increase('cpu', cpuTime.VALUE ?? cpuTime.COUNT) / 1e6;
  if (elapsedMs) {
    const percent = usedCpuMs / elapsedMs / APP_CPUS * 100;
    appCpu.add(percent);
    if (rate) byRate[rate].cpu.add(percent);
  }
  // 그 사이 끝난 한 바퀴가 여럿이면 평균을 넣는다
  const polls = increase('polls', poll?.COUNT ?? 0);
  const pollSeconds = increase('pollSeconds', poll?.TOTAL_TIME ?? 0);
  if (polls > 0) depositPollMs.add(pollSeconds / polls * 1000);

  cpuCount.add(cpus.VALUE);
  appThreads.add(threads.VALUE);
  dbPending.add(pending.VALUE);
  if (rate) byRate[rate].pending.add(pending.VALUE);
  dbAcquireMaxMs.add(acquire.MAX * 1000);
  sleep(1);
}

export function setup() {
  stub.reset();
  const waiting = [];
  for (let i = 0; i < (scenario.waiting ?? 0); i++) {
    const userId = userOf(i);
    paymentSent.add(1);
    const paid = pay({ userId, merchant: KNOWN_MERCHANT, amount: 4500, transactionId: `lt-${__ENV.RUN_ID}-setup-${i}` });
    if (paid.status !== 200) throw new Error(`준비 결제 실패: ${paid.status} ${paid.body}`);
    paymentOk.add(1);
    const eventId = paid.json('data.paymentEventId');
    const approved = approve(userId, eventId);
    if (approved.status !== 200) throw new Error(`준비 승인 실패: ${approved.status} ${approved.body}`);
    waiting.push({ userId, eventId });
  }
  if (scenario.stub) stub.control(scenario.stub);
  return { waiting };
}

export function teardown() {
  const stats = stub.stats();
  Object.entries(stubGauges).forEach(([key, gauge]) => gauge.add(stats[key]));
}

export function handleSummary({ metrics }) {
  const values = Object.fromEntries(Object.entries(metrics).map(([key, metric]) => [key, metric.values]));
  return { [__ENV.RESULT_FILE]: JSON.stringify({ scenario: name, runId: __ENV.RUN_ID, metrics: values }) };
}
