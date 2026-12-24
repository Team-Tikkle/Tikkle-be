// 측정 결과를 검산하고 정리한다.
//   node report.js check <k6 결과> <정리한 결과>  검산해서 정리한 결과를 쓴다. 어긋나면 종료 코드 1
//   node report.js summary <폴더>                 폴더의 정리한 결과를 시나리오별 표로 출력한다
const fs = require('node:fs');
const path = require('node:path');

const [, , command, ...args] = process.argv;
if (command === 'check') check(...args);
else if (command === 'summary') summary(...args);
else throw new Error('check 또는 summary 를 지정한다');

function check(k6File, resultFile) {
  const { scenario, runId, metrics } = JSON.parse(fs.readFileSync(k6File, 'utf8'));
  const count = key => metrics[key]?.count ?? 0;
  const gauge = key => metrics[key]?.value ?? 0;
  const number = key => Number(process.env[key]);

  const sent = count('payment_sent');
  const ok = count('payment_ok');
  const failed = sent - ok;
  const dropped = count('dropped_iterations');
  const ledger = number('LEDGER_ROWS');
  const isLadder = scenario.startsWith('ladder');

  // 조용히 다른 것을 잰 결과를 걸러 낸다. 하나라도 어긋나면 그 결과는 쓰지 않는다
  const checks = [
    ['앱이 보는 CPU 는 2개', gauge('app_cpu_count') === 2, gauge('app_cpu_count')],
    ['원장에 늘어난 건수 = 성공한 결제 수', failed === 0 ? ledger === ok : ledger >= ok && ledger <= sent, `${ledger} / 성공 ${ok}, 보냄 ${sent}`],
    ['AI 호출 수 = 사전에 없는 가맹점 수', gauge('stub_gemini') === count('unknown_sent'), `${gauge('stub_gemini')} / ${count('unknown_sent')}`],
    ["'기타'로 분류된 수 = AI 시간 초과 수", number('ETC_ROWS') === number('AI_TIMEOUTS'), `${number('ETC_ROWS')} / ${number('AI_TIMEOUTS')}`],
    ['예상하지 않은 오류 로그 없음', number('UNEXPECTED_ERRORS') === 0, number('UNEXPECTED_ERRORS')],
    ['대역 서버가 모르는 요청 없음', gauge('stub_unknown') === 0, gauge('stub_unknown')],
    ['승인·조회 실패 없음', count('other_failed') === 0, count('other_failed')],
    // 계단 시나리오는 어디서 실패하기 시작하는지가 결과다
    ['보내지 못하거나 실패한 결제 없음', isLadder || (failed === 0 && dropped === 0), `실패 ${failed}, 보내지 못함 ${dropped}`],
  ].map(([what, passed, value]) => ({ what, passed, value }));

  const result = {
    scenario, runId, commit: process.env.COMMIT, valid: checks.every(c => c.passed), checks,
    counts: {
      sent, failed, dropped, ledger, etc: number('ETC_ROWS'), aiTimeouts: number('AI_TIMEOUTS'),
      fallbackCoin: count('fallback_coin'), ticker: gauge('stub_ticker'), tickerRejected: gauge('stub_tickerRejected'),
      invested: number('INVESTED_ROWS'),
    },
    metrics,
  };
  fs.writeFileSync(resultFile, JSON.stringify(result, null, 2));
  checks.filter(c => !c.passed).forEach(c => console.log(`  검산 실패: ${c.what} (${c.value})`));
  const p95 = metrics.payment_ms?.count ? `, p95 ${round(metrics.payment_ms['p(95)'])}ms` : '';
  console.log(`  ${result.valid ? '검산 통과' : '이 결과는 쓰지 않는다'} - 결제 ${sent}건${p95}`);
  process.exitCode = result.valid ? 0 : 1;
}

function round(value) {
  if (value === undefined || value === null || Number.isNaN(value)) return '-';
  return value >= 100 ? Math.round(value) : Math.round(value * 10) / 10;
}

function summary(dir) {
  const results = fs.readdirSync(dir).filter(f => /-\d+\.json$/.test(f)).sort()
    .map(f => JSON.parse(fs.readFileSync(path.join(dir, f), 'utf8')));
  const groups = Map.groupBy(results.filter(r => r.scenario !== 'warmup'), r => r.scenario);
  console.log('가운데 값 (가장 작은 값 ~ 가장 큰 값). 시간은 ms. 검산에 실패한 실행은 뺐다\n');
  for (const [scenario, all] of groups) {
    const runs = all.filter(r => r.valid);
    console.log(`### ${scenario} (${runs.length}/${all.length}번)\n`);
    if (runs.length === 0) { console.log('쓸 수 있는 실행이 없다\n'); continue; }
    console.log('| 값 | 결과 |\n| --- | --- |');
    for (const [label, read] of rows(scenario, runs[0].metrics)) {
      const values = runs.map(read).filter(v => typeof v === 'number').sort((a, b) => a - b);
      if (values.length === 0) continue;
      const middle = values[Math.floor((values.length - 1) / 2)];
      console.log(`| ${label} | ${round(middle)} (${round(values[0])} ~ ${round(values.at(-1))}) |`);
    }
    console.log('');
  }
}

function rows(scenario, metrics) {
  const metric = (label, key, stat) => [label, r => r.metrics[key]?.count === 0 ? undefined : r.metrics[key]?.[stat]];
  const count = (label, key) => [label, r => r.counts[key]];
  if (scenario.startsWith('ladder')) {
    const rates = Object.keys(metrics).map(key => /^payment_ms_at_(\d+)$/.exec(key)?.[1]).filter(Boolean).sort((a, b) => a - b);
    return [
      ...rates.flatMap(rate => [
        metric(`초당 ${rate}건: 결제 p50`, `payment_ms_at_${rate}`, 'med'),
        metric(`초당 ${rate}건: 결제 p95`, `payment_ms_at_${rate}`, 'p(95)'),
        metric(`초당 ${rate}건: 앱 CPU % (가운데 값)`, `app_cpu_percent_at_${rate}`, 'med'),
        metric(`초당 ${rate}건: DB 연결을 기다린 요청 (최대)`, `db_pending_at_${rate}`, 'max'),
        [`초당 ${rate}건: 비트코인으로 바뀐 추천`, r => r.metrics[`fallback_coin_at_${rate}`]?.count ?? 0],
      ]),
      count('보낸 결제', 'sent'), count('실패한 결제', 'failed'), count('보내지 못한 결제', 'dropped'), count('거절된 시세 조회', 'tickerRejected'),
    ];
  }
  return [
    count('보낸 결제', 'sent'),
    metric('결제 p50', 'payment_ms', 'med'), metric('결제 p95', 'payment_ms', 'p(95)'), metric('결제 최대', 'payment_ms', 'max'),
    metric('승인 p95', 'approve_ms', 'p(95)'), metric('대시보드 p95', 'dashboard_ms', 'p(95)'),
    metric('승인부터 매수 완료까지 p50', 'purchase_ms', 'med'), metric('승인부터 매수 완료까지 p95', 'purchase_ms', 'p(95)'),
    metric('입금 폴러 한 바퀴 (가운데 값)', 'deposit_poll_ms', 'med'), metric('입금 폴러 한 바퀴 (최대)', 'deposit_poll_ms', 'max'),
    metric('체결되지 않는 주문 뒤에서 매수까지', 'blocked_purchase_ms', 'max'),
    ...(scenario.startsWith('unknown') ? [count("'기타'로 분류된 결제", 'etc')] : []),
    metric('앱 CPU % (가운데 값)', 'app_cpu_percent', 'med'), metric('앱 CPU % (최대)', 'app_cpu_percent', 'max'),
    metric('앱 스레드 수 (최대)', 'app_threads', 'max'), metric('DB 연결을 기다린 요청 (최대)', 'db_pending', 'max'),
  ];
}
