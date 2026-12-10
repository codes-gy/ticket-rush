// 좌석 선점 부하 테스트 (k6). docs/load-test.md 참고.
//
// setup: 관리자 로그인 -> 콘서트/좌석 생성 -> 사용자 USERS명 가입·로그인·대기열 등록 -> 입장 토큰 수령
// 본 측정: VU마다 자기 사용자로 SEATS개 좌석 중 하나를 골라 선점(POST /hold)하고, 성공하면 바로 해제(DELETE /hold)한다.
//          좌석이 계속 순환하므로 측정 내내 같은 좌석들에 대한 경쟁이 유지된다.
// 판정: 선점 200(성공)·409(이미 선점됨)는 정상 응답, 그 밖(5xx, 403 등)은 실패로 센다.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const USERS = parseInt(__ENV.USERS || '200');
const SEATS = parseInt(__ENV.SEATS || '1');
const DURATION = __ENV.DURATION || '30s';
const ADMIN_EMAIL = __ENV.ADMIN_EMAIL;
const ADMIN_PASSWORD = __ENV.ADMIN_PASSWORD || 'admin-password-1';
const RUN_ID = __ENV.RUN_ID || `${Date.now()}`;

const holdSuccess = new Counter('hold_success');
const holdConflict = new Counter('hold_conflict');
const holdUnexpected = new Rate('hold_unexpected'); // 200/409가 아닌 응답 비율 = 실패율
const holdDuration = new Trend('hold_duration', true);

export const options = {
  setupTimeout: '300s',
  scenarios: {
    hold: { executor: 'constant-vus', vus: USERS, duration: DURATION },
  },
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const json = { headers: { 'Content-Type': 'application/json' } };
const auth = (token, extra = {}) => ({ headers: Object.assign({ 'Content-Type': 'application/json', Authorization: `Bearer ${token}` }, extra) });
// 앱 컨테이너 TZ가 UTC라 LocalDateTime도 UTC 기준으로 보낸다.
const localIso = (d) => d.toISOString().replace('Z', '');

function login(email, password) {
  const res = http.post(`${BASE}/api/auth/login`, JSON.stringify({ email, password }), json);
  if (res.status !== 200) throw new Error(`login ${email} -> ${res.status} ${res.body}`);
  return res.json('accessToken');
}

export function setup() {
  const admin = login(ADMIN_EMAIL, ADMIN_PASSWORD);
  const now = Date.now();
  const concert = http.post(`${BASE}/api/admin/concerts`, JSON.stringify({
    title: `load-${RUN_ID}`, artist: 'k6', venue: 'docker',
    performedAt: localIso(new Date(now + 30 * 86400000)),
    ticketOpenAt: localIso(new Date(now + 3000)),
  }), auth(admin));
  if (concert.status !== 201) throw new Error(`concert -> ${concert.status} ${concert.body}`);
  const concertId = concert.json('id');

  const seatItems = [];
  for (let i = 1; i <= SEATS; i++) seatItems.push({ section: 'A', row: '1', number: i, grade: 'R', price: 100000 });
  const seats = http.post(`${BASE}/api/admin/concerts/${concertId}/seats`, JSON.stringify({ seats: seatItems }), auth(admin));
  if (seats.status !== 201) throw new Error(`seats -> ${seats.status} ${seats.body}`);
  const seatIds = seats.json().map((s) => s.id);

  // 사용자 가입/로그인 (50명씩 병렬)
  const emails = [];
  for (let i = 0; i < USERS; i++) emails.push(`k6-${RUN_ID}-${i}@example.com`);
  const tokens = [];
  for (let i = 0; i < USERS; i += 50) {
    const chunk = emails.slice(i, i + 50);
    http.batch(chunk.map((email) => ['POST', `${BASE}/api/auth/signup`, JSON.stringify({ email, password: 'password-1234', name: 'k6' }), json]));
    const logins = http.batch(chunk.map((email) => ['POST', `${BASE}/api/auth/login`, JSON.stringify({ email, password: 'password-1234' }), json]));
    logins.forEach((r) => tokens.push(r.json('accessToken')));
  }

  sleep(4); // 티켓 오픈 시각까지 대기
  for (let i = 0; i < USERS; i += 50) {
    const chunk = tokens.slice(i, i + 50);
    const res = http.batch(chunk.map((t) => ['POST', `${BASE}/api/queue/${concertId}/enter`, null, auth(t)]));
    res.forEach((r) => { if (r.status !== 200) throw new Error(`enter -> ${r.status} ${r.body}`); });
  }

  // 스케줄러가 입장 토큰을 줄 때까지 폴링
  const entryTokens = new Array(USERS).fill(null);
  for (let attempt = 0; attempt < 120 && entryTokens.some((t) => t === null); attempt++) {
    sleep(1);
    const pending = [];
    entryTokens.forEach((t, i) => { if (t === null) pending.push(i); });
    for (let i = 0; i < pending.length; i += 50) {
      const idx = pending.slice(i, i + 50);
      const res = http.batch(idx.map((u) => ['GET', `${BASE}/api/queue/${concertId}/rank`, null, auth(tokens[u])]));
      res.forEach((r, k) => { if (r.json('status') === 'ALLOWED') entryTokens[idx[k]] = r.json('entryToken'); });
    }
  }
  if (entryTokens.some((t) => t === null)) throw new Error('입장 토큰을 모두 받지 못했습니다');
  return { concertId, seatIds, tokens, entryTokens };
}

export default function (data) {
  const u = (__VU - 1) % data.tokens.length;
  const seatId = data.seatIds[Math.floor(Math.random() * data.seatIds.length)];
  const res = http.post(`${BASE}/api/seats/${seatId}/hold`, null,
    Object.assign(auth(data.tokens[u], { 'X-Entry-Token': data.entryTokens[u] }), { tags: { name: 'hold' }, responseCallback: http.expectedStatuses(200, 409) }));
  holdDuration.add(res.timings.duration);
  holdUnexpected.add(res.status !== 200 && res.status !== 409);
  if (res.status === 200) {
    holdSuccess.add(1);
    const rel = http.del(`${BASE}/api/seats/${seatId}/hold`, null, Object.assign(auth(data.tokens[u]), { tags: { name: 'release' } }));
    check(rel, { 'release 204': (r) => r.status === 204 });
  } else if (res.status === 409) {
    holdConflict.add(1);
  }
}
