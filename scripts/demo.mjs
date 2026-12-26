#!/usr/bin/env node
/**
 * 로컬에 띄운 ticket-rush에 실제 요청을 보내 대기열부터 환불까지를 차례로 보여 준다.
 *
 *   docker compose up -d && ./gradlew bootRun
 *   node scripts/demo.mjs [--api http://localhost:8080] [--psql "docker exec ticket-rush-postgres psql -U ticket_rush"]
 *
 * 관리자를 만드는 API가 없어서 가입한 계정의 role만 psql로 ADMIN으로 바꾼다. 로컬 DB에만 쓴다.
 */
import { execSync } from "node:child_process";

const arg = (name, fallback) => {
  const i = process.argv.indexOf(`--${name}`);
  return i > 0 ? process.argv[i + 1] : fallback;
};
const API = arg("api", "http://localhost:8080");
const PSQL = arg("psql", "docker exec ticket-rush-postgres psql -U ticket_rush");
const USERS = 20;
const RUN = Date.now().toString(36);
const PASSWORD = "demo-password-1";

const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const say = (text = "") => console.log(text);
const count = (responses, status) => responses.filter((r) => r.status === status).length;

async function call(method, path, { token, body, headers } = {}) {
  const res = await fetch(API + path, {
    method,
    headers: {
      "Content-Type": "application/json",
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...headers,
    },
    body: body && JSON.stringify(body),
  });
  const text = await res.text();
  try {
    return { status: res.status, body: text ? JSON.parse(text) : null };
  } catch {
    throw new Error(`${method} ${path}: ${res.status} JSON이 아닌 응답 ${text.slice(0, 200)}`);
  }
}

async function must(...args) {
  const res = await call(...args);
  if (res.status >= 300) throw new Error(`${args[0]} ${args[1]}: ${res.status} ${JSON.stringify(res.body)}`);
  return res.body;
}

async function join(name) {
  const email = `${name}-${RUN}@example.com`;
  await must("POST", "/api/auth/signup", { body: { email, password: PASSWORD, name } });
  return email;
}

const login = async (email) => (await must("POST", "/api/auth/login", { body: { email, password: PASSWORD } })).accessToken;

/** 좌석 현황 SSE를 읽어 바뀐 좌석을 모은다. */
async function watchSeats(concertId, onSeat) {
  const abort = new AbortController();
  const res = await fetch(`${API}/api/concerts/${concertId}/seats/stream`, { signal: abort.signal });
  if (!res.ok) throw new Error(`좌석 현황 구독 실패: ${res.status}`);
  const done = (async () => {
    let buffer = "";
    for await (const chunk of res.body.pipeThrough(new TextDecoderStream())) {
      buffer += chunk;
      const events = buffer.split("\n\n");
      buffer = events.pop();
      for (const event of events) {
        const data = event.split("\n").find((line) => line.startsWith("data:"));
        if (event.includes("event:seats") && data) JSON.parse(data.slice(5)).seats.forEach(onSeat);
      }
    }
  })().catch(() => undefined);
  return async () => {
    abort.abort();
    await done;
  };
}

const adminEmail = await join("admin");
execSync(`${PSQL} -c "UPDATE users SET role='ADMIN' WHERE email='${adminEmail}'"`, { stdio: "ignore" });
const admin = await login(adminEmail);
// 서버와 이 PC의 시간대가 달라도 되게 오픈 시각은 DB에서 앞당긴다
const day = (n) => new Date(Date.now() + n * 86_400_000).toISOString().slice(0, 19);
const concert = await must("POST", "/api/admin/concerts", {
  token: admin,
  body: { title: `demo-${RUN}`, artist: "demo", venue: "로컬", performedAt: day(30), ticketOpenAt: day(2) },
});
execSync(`${PSQL} -c "UPDATE concerts SET ticket_open_at = now() - interval '2 days' WHERE id=${concert.id}"`, { stdio: "ignore" });
const [seat] = await must("POST", `/api/admin/concerts/${concert.id}/seats`, {
  token: admin,
  body: { seats: [{ section: "A", row: "1", number: 1, grade: "R", price: 100000 }] },
});

const users = await Promise.all(
  Array.from({ length: USERS }, async (_, i) => ({ name: `user${i + 1}`, token: await login(await join(`user${i + 1}`)) })),
);

say(`1. 대기열: ${USERS}명이 동시에 등록`);
await Promise.all(users.map((u) => must("POST", `/api/queue/${concert.id}/enter`, { token: u.token })));
let allowed = 0;
const deadline = Date.now() + 60_000;
while (allowed < USERS) {
  if (Date.now() > deadline) throw new Error(`60초 안에 모두 입장하지 못함: ${allowed}/${USERS}명`);
  await wait(500);
  await Promise.all(
    users.filter((u) => !u.entry).map(async (u) => {
      u.entry = (await must("GET", `/api/queue/${concert.id}/rank`, { token: u.token })).entryToken;
    }),
  );
  const now = users.filter((u) => u.entry).length;
  if (now !== allowed) say(`   입장 ${String(now).padStart(2)}명, 대기 ${String(USERS - now).padStart(2)}명`);
  allowed = now;
}

const seen = [];
const stop = await watchSeats(concert.id, (s) => {
  if (seen.at(-1) !== s.status) seen.push(s.status);
});
await wait(300);

say(`\n2. 선점: 같은 좌석(A-1-1)에 ${USERS}명이 동시에 요청`);
const holds = await Promise.all(
  users.map((u) => call("POST", `/api/seats/${seat.id}/hold`, { token: u.token, headers: { "X-Entry-Token": u.entry } })),
);
say(`   200 ${count(holds, 200)}건, 409 ${count(holds, 409)}건`);
const winner = users[holds.findIndex((r) => r.status === 200)];
if (!winner) throw new Error(`선점에 성공한 요청이 없음: ${JSON.stringify(holds[0])}`);

say(`\n3. 결제: 선점한 ${winner.name}이 같은 키로 10번 요청하고 10번 승인`);
const key = `demo-${RUN}`;
const payments = await Promise.all(
  Array.from({ length: 10 }, () =>
    call("POST", "/api/payments", {
      token: winner.token,
      headers: { "Idempotency-Key": key },
      body: { seatId: seat.id, amount: 100000 },
    }),
  ),
);
const ids = new Set(payments.filter((r) => r.status < 300).map((r) => r.body.paymentId));
say(`   결제 ${ids.size}건 생성`);
const [paymentId] = ids;
await Promise.all(Array.from({ length: 10 }, () => call("POST", `/api/payments/${paymentId}/approve`, { token: winner.token })));
const paid = await must("POST", `/api/payments/${paymentId}/approve`, { token: winner.token });
say(`   결제 ${paid.status}, 예약 ${paid.reservationStatus}`);
await wait(500);

say("\n4. 취소: 환불이 끝난 뒤 좌석을 다시 판매");
const cancelled = await must("POST", `/api/reservations/${paid.reservationId}/cancel`, { token: winner.token });
say(`   예약 ${cancelled.status}, 결제 ${cancelled.paymentStatus}`);
await wait(1000);
await stop();

say("\n5. 다른 사용자 화면이 SSE로 받은 좌석 상태");
say(`   ${seen.join(", ")}`);
