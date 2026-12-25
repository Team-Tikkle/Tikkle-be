// 앱과 대역 서버에 보내는 요청. 주소를 밖에서 바꿀 수 없게 고정해, 이 도구로 다른 서버에 부하를 걸지 못하게 한다.
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import http from 'k6/http';

const APP = 'http://app:8080';
const MANAGEMENT = 'http://app:8081';
const STUB = 'http://stub:9090';
const JSON_TYPE = { 'Content-Type': 'application/json' };

function accessToken(userId) {
  const encode = value => encoding.b64encode(JSON.stringify(value), 'rawurl');
  const now = Math.floor(Date.now() / 1000);
  const content = `${encode({ alg: 'HS512' })}.${encode({ sub: String(userId), iat: now, exp: now + 3600 })}`;
  return `${content}.${crypto.hmac('sha512', __ENV.JWT_SECRET, content, 'base64rawurl')}`;
}

const asUser = userId => ({ headers: { Authorization: `Bearer ${accessToken(userId)}` } });

// 앱이 결제 알림을 받았을 때 보내는 요청
export function pay({ userId, merchant, amount, transactionId }) {
  const body = JSON.stringify({ userId, cardCompany: 'KBANK', cardNumberLast4: '1234', merchant, amount, transactionId });
  const timestamp = String(Math.floor(Date.now() / 1000));
  const signature = crypto.hmac('sha256', __ENV.TIKKLE_PAYMENT_SECRET_KEY, body + timestamp, 'base64');
  return http.post(`${APP}/api/payments`, body, {
    headers: { ...JSON_TYPE, 'X-Tikkle-Timestamp': timestamp, 'X-Tikkle-Signature': signature },
    timeout: '60s',
  });
}

export const approve = (userId, eventId) => http.post(`${APP}/api/payments/${eventId}/approve`, null, asUser(userId));

// 서버가 연결을 닫을 때까지 기다린다. 매수가 끝나면 마지막 이벤트를 보내고 닫는다
export const waitForResult = (userId, eventId) =>
  http.get(`${APP}/api/payments/${eventId}/stream`, { ...asUser(userId), timeout: '240s' });

export const inProgress = userId => http.get(`${APP}/api/payments/in-progress`, asUser(userId));

export function dashboard(userId) {
  const seoul = new Date(Date.now() + 9 * 60 * 60 * 1000);
  return http.get(`${APP}/api/payments/dashboard?month=${seoul.toISOString().slice(0, 7)}`, asUser(userId));
}

// 앱이 스스로 세는 지표 여러 개를 한 번에 읽는다. 아직 없는 지표는 null
export function readMetrics(paths) {
  const params = asUser(1);
  return http.batch(paths.map(path => ['GET', `${MANAGEMENT}/actuator/metrics/${path}`, null, params])).map(response => {
    if (response.status !== 200) return null;
    return Object.fromEntries(response.json('measurements').map(m => [m.statistic, m.value]));
  });
}

export const stub = {
  reset: () => http.post(`${STUB}/__reset`),
  control: settings => http.post(`${STUB}/__control`, JSON.stringify(settings), { headers: JSON_TYPE }),
  stats: () => http.get(`${STUB}/__stats`).json(),
};
