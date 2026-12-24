// 부하 측정에서 업비트와 Gemini 를 대신하는 서버.
// 지연 시간, 입금이 도착하는 시점, 체결되지 않는 주문, 시세 요청 한도를 측정 중에 바꿀 수 있다.
//
//   POST /__control  설정을 바꾼다. 보낸 항목만 바뀐다
//   POST /__reset    설정을 처음으로 되돌리고 받은 기록을 비운다
//   GET  /__stats    마지막 초기화 뒤 받은 요청 수
const http = require('node:http');

const DEFAULTS = {
  geminiDelayMs: 1000,
  upbitDelayMs: 100,
  // 입금 요청 뒤 이 시간이 지나면 입금이 도착한 것으로 답한다. null 이면 도착하지 않는다
  depositArrivalMs: null,
  // 번호가 이 값 이하인 사용자의 주문은 체결되지 않는다
  unfilledUserMax: 0,
  // 시세 API 를 1초에 몇 번까지 받는지. 넘으면 429. 0 이면 한도가 없다
  tickerLimitPerSecond: 0,
};

const COINS = ['BTC', ...Array.from({ length: 306 }, (_, i) => `C${String(i + 1).padStart(3, '0')}`)];

let config, stats, deposits, orders, sequence = 0;
let tickerWindow = { second: 0, count: 0 };

function reset() {
  config = { ...DEFAULTS };
  stats = { gemini: 0, ticker: 0, tickerRejected: 0, depositRequest: 0, depositInquiry: 0, order: 0, orderInquiry: 0, unknown: 0 };
  deposits = new Map();
  orders = new Map();
}
reset();

function send(res, status, body, delayMs = 0) {
  setTimeout(() => {
    res.writeHead(status, { 'content-type': 'application/json' });
    res.end(JSON.stringify(body));
  }, delayMs);
}

// 업비트 요청의 토큰에는 access_key 가 들어 있다. 시험 데이터는 load-test-user-0001 처럼 사용자 번호를 넣어 둔다
function userNumber(req) {
  const payload = (req.headers.authorization || '').split('.')[1];
  if (!payload) return 0;
  const { access_key: accessKey = '' } = JSON.parse(Buffer.from(payload, 'base64url').toString());
  return Number(accessKey.slice(-4)) || 0;
}

function gemini(req, res, body) {
  stats.gemini++;
  // 앱은 가맹점 이름 뒤에 응답 형식 안내를 붙여 보낸다. 첫 줄이 가맹점 이름이다
  const merchant = JSON.parse(body).contents.at(-1).parts[0].text.split(/\r?\n/)[0].trim();
  // modelVersion 이 없으면 앱의 라이브러리가 오류를 내고, 앱은 그것을 '기타'로 분류한다
  send(res, 200, {
    responseId: `gemini-${++sequence}`,
    modelVersion: 'gemini-2.5-flash',
    candidates: [{ index: 0, finishReason: 'STOP', content: { role: 'model', parts: [{ text: JSON.stringify({ keyword: merchant, category: 'CAFE' }) }] } }],
    usageMetadata: { promptTokenCount: 1, candidatesTokenCount: 1, totalTokenCount: 2 },
  }, config.geminiDelayMs);
}

function ticker(req, res, url) {
  stats.ticker++;
  const second = Math.floor(Date.now() / 1000);
  if (tickerWindow.second !== second) tickerWindow = { second, count: 0 };
  if (config.tickerLimitPerSecond > 0 && ++tickerWindow.count > config.tickerLimitPerSecond) {
    stats.tickerRejected++;
    return send(res, 429, { error: { name: 'too_many_requests', message: '요청 수 제한 초과' } });
  }
  const markets = url.searchParams.get('markets').split(',');
  send(res, 200, markets.map(market => ({ market, trade_price: 1000, signed_change_rate: 0.01, acc_trade_price_24h: 10_000_000_000 })), config.upbitDelayMs);
}

function requestDeposit(req, res) {
  stats.depositRequest++;
  const uuid = `deposit-${++sequence}`;
  deposits.set(uuid, Date.now());
  send(res, 201, { type: 'deposit', uuid, currency: 'KRW', state: 'PROCESSING' }, config.upbitDelayMs);
}

function depositDetails(req, res, url) {
  stats.depositInquiry++;
  const uuid = url.searchParams.get('uuid');
  const arrived = config.depositArrivalMs !== null && Date.now() - (deposits.get(uuid) ?? 0) >= config.depositArrivalMs;
  send(res, 200, { type: 'deposit', uuid, currency: 'KRW', state: arrived ? 'ACCEPTED' : 'PROCESSING' }, config.upbitDelayMs);
}

function placeOrder(req, res) {
  stats.order++;
  const uuid = `order-${++sequence}`;
  orders.set(uuid, userNumber(req));
  send(res, 201, { uuid, side: 'bid', ord_type: 'price', state: 'wait' }, config.upbitDelayMs);
}

function orderDetails(req, res, url) {
  stats.orderInquiry++;
  const uuid = url.searchParams.get('uuid');
  const unfilled = (orders.get(uuid) ?? 0) <= config.unfilledUserMax;
  const trades = [{ uuid: `trade-${uuid}`, price: '1000', volume: '5.5', funds: '5500', side: 'bid' }];
  send(res, 200, { uuid, side: 'bid', ord_type: 'price', state: unfilled ? 'wait' : 'done', trades: unfilled ? [] : trades }, config.upbitDelayMs);
}

http.createServer((req, res) => {
  let body = '';
  req.on('data', chunk => { body += chunk; });
  req.on('end', () => {
    const url = new URL(req.url, 'http://stub');
    const route = `${req.method} ${url.pathname}`;
    switch (route) {
      case 'POST /__control': Object.assign(config, JSON.parse(body)); return send(res, 200, config);
      case 'POST /__reset': reset(); return send(res, 200, config);
      case 'GET /__stats': return send(res, 200, stats);
      case 'GET /v1/market/all': return send(res, 200, COINS.map(coin => ({ market: `KRW-${coin}`, korean_name: coin, english_name: coin })));
      case 'GET /v1/ticker': return ticker(req, res, url);
      case 'POST /v1/deposits/krw': return requestDeposit(req, res);
      case 'GET /v1/deposit': return depositDetails(req, res, url);
      case 'POST /v1/orders': return placeOrder(req, res);
      case 'GET /v1/order': return orderDetails(req, res, url);
    }
    if (url.pathname.endsWith(':generateContent')) return gemini(req, res, body);
    // 준비하지 않은 요청이 조용히 성공하지 않게 한다. 결과를 검산할 때 이 수가 0 인지 본다
    stats.unknown++;
    console.log(`준비하지 않은 요청: ${route}`);
    send(res, 500, { error: { name: 'no_stub', message: route } });
  });
}).listen(9090, () => console.log('대역 서버 시작 - 9090'));
