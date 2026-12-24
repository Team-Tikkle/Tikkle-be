// 부하 측정용 시험 데이터를 SQL 로 출력한다. 앱이 한 번 떠서 표와 코인을 만든 뒤에 넣는다.
const crypto = require('node:crypto');

const USERS = 200;
const LEDGER_PER_USER = 100;
const KEYWORDS = 1000;
const CATEGORIES = ['CAFE', 'CULTURE', 'ETC', 'FOOD', 'MART', 'SHOPPING', 'TRAFFIC'];

const range = n => Array.from({ length: n }, (_, i) => i + 1);
const pad = (n, width) => String(n).padStart(width, '0');

// 앱의 AES256Converter 와 같은 형식: Base64(IV 16바이트 + 암호문)
function encrypt(text) {
  const iv = crypto.randomBytes(16);
  const cipher = crypto.createCipheriv('aes-256-cbc', process.env.TIKKLE_ENCRYPT_SECRET_KEY, iv);
  return Buffer.concat([iv, cipher.update(text), cipher.final()]).toString('base64');
}

function insert(table, columns, rows) {
  // 한 문장이 너무 길어지지 않게 나눈다
  for (let i = 0; i < rows.length; i += 1000) {
    console.log(`INSERT INTO ${table} (${columns}) VALUES\n${rows.slice(i, i + 1000).join(',\n')};`);
  }
}

insert('users', 'id, created_at, phone_number, name, password',
  range(USERS).map(u => `(${u}, NOW(6), '0100000${pad(u, 4)}', '부하${u}', 'not-a-password')`));

// access_key 끝 네 자리가 사용자 번호다. 대역 서버가 이것으로 사용자를 구분한다
insert('linked_accounts', 'user_id, is_investment_enabled, target_card_company, target_card_last4, two_factor_provider, upbit_access_key, upbit_secret_key',
  range(USERS).map(u => `(${u}, 1, 'KBANK', '1234', 'KAKAO', '${encrypt(`load-test-user-${pad(u, 4)}`)}', '${encrypt('load-test-only-upbit-secret-key-0123456789')}')`));

insert('category_spare_change_rules', 'user_id, category, rule_type',
  range(USERS).flatMap(u => CATEGORIES.map(category => `(${u}, '${category}', 'ROUND_UP_10000')`)));

insert('investment_profile', 'id, user_id, diversification_type, meme_acceptance, risk_tolerance, trend_sensitivity',
  range(USERS).map(u => `(${u}, ${u}, 'BALANCED', 'NONE', 'HOLD', 'PARTIAL_TREND')`));
insert('investment_profile_themes', 'investment_profile_id, theme', range(USERS).map(u => `(${u}, 'LAYER_1')`));

// 후보에 비트코인을 넣지 않는다. 추천이 비트코인이면 시세 조회가 실패해 기본 코인으로 바뀐 것이다
const candidates = JSON.stringify({
  candidates: range(15).map(i => ({ market: `KRW-C${pad(i, 3)}`, coinName: `C${pad(i, 3)}`, reason: 'load-test', theme: 'LAYER_1', isMeme: false })),
});
insert('ai_recommendation_history', 'created_at, profile_hash_key, btc_dominance, fng_index, weekly_trend, candidates_json',
  ['SELL_IMMEDIATELY', 'HOLD', 'BUY_MORE'].flatMap(risk => ['FULL_TREND', 'FUNDAMENTAL_ONLY', 'PARTIAL_TREND']
    .map(trend => `(NOW(6), '${risk}:${trend}', '50', '50', '0', '${candidates}')`)));

insert('payment_category_mapping', 'keyword, category', range(KEYWORDS).map(k => `('사전가맹점${pad(k, 4)}', 'CAFE')`));

// 지난 90일의 결제 내역. 절반은 투자 완료, 절반은 투자하지 않음
insert('payment_events', 'user_id, card_company, card_number_last_4, merchant, raw_merchant, amount, spare_change, category, transaction_id, status, target_coin_market, invested_price, invested_volume, created_at',
  range(USERS).flatMap(u => range(LEDGER_PER_USER).map(n => {
    const invested = n % 2 === 0;
    const minutesAgo = Math.floor((n / LEDGER_PER_USER) * 90 * 24 * 60) + u;
    return `(${u}, 'KBANK', '1234', '사전가맹점0001', '사전가맹점0001', ${invested ? 4500 : 10000}, ${invested ? 5500 : 0}, '${CATEGORIES[n % 7]}', 'seed-${u}-${n}', `
      + `'${invested ? 'INVESTED' : 'NOT_INVESTED'}', ${invested ? "'KRW-C001', 1000, 5.5" : 'NULL, NULL, NULL'}, NOW(6) - INTERVAL ${minutesAgo} MINUTE)`;
  })));
