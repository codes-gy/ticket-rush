# 🎫 ticket-rush

> 같은 좌석에 동시 요청 1,000건을 보내도 정확히 1건만 선점되는 것을 Redis `SET NX PX`·DB 조건부 UPDATE 두 방식 모두 통합 테스트로 확인하고, k6로 두 방식을 비교해 Redis 방식을 기본값으로 고른 실시간 티켓팅 백엔드입니다. 결제는 인터페이스 뒤의 가짜 PG로 "요청 → 승인 → 확정"을 거치며, 동시 승인 10건에도 PG 승인 호출이 1번뿐인 것을 테스트로 확인했습니다.

### 시연

로컬에 띄운 서버에 실제 요청을 보낸 결과입니다. 화면이 없는 백엔드라 `node scripts/demo.mjs`의 출력을 그대로 담았습니다.

![20명이 대기열에 등록해 5명씩 입장하고, 같은 좌석에 동시에 요청하면 1명만 200, 19명은 409를 받는다. 같은 키로 10번 결제해도 1건이고, 취소하면 환불 뒤 좌석이 다시 열린다](docs/images/demo.png)

실시간 콘서트 티켓팅 시스템 — 백엔드 채용 포트폴리오용 프로젝트입니다.
전체 기획 배경, 핵심 시나리오, 기술적 과제와 해결 전략, 개발 로드맵은 [`PLANNING.md`](./PLANNING.md)를 참고해주세요.

---

## 맡은 부분

개인 프로젝트입니다. 기획(`PLANNING.md`)과 백엔드 구현(회원/인증, 콘서트·좌석 CRUD, 대기열 모듈, 좌석 선점·예약 확정, 부하 테스트)을 직접 했습니다.

---

## 핵심 문제와 해결

| 문제 | 해결 (ADR) | 결과 (문제 해결 기록) |
| :--- | :--- | :--- |
| 원본 `waiting-api`는 입장 허용 여부를 Redis Set 멤버십으로 판단해, 토큰이 만료돼도 영원히 "허용됨"으로 남음 | 허용 Set을 없애고 사용자별 입장 토큰 키의 TTL을 허용 상태의 유일한 근거로 사용 ([ADR 0004](./docs/adr/0004-entry-token-ttl-as-admission-state.md)) | [만료되지 않는 입장 허용 상태](./docs/troubleshooting/admission-state-never-expires.md) — 자동 테스트·수치 측정은 아직 없음 |
| 대기열을 콘서트별로 나누면서 스케줄러가 어떤 콘서트를 처리할지 알아야 함 | 콘서트별 ZSET + 대기열이 생긴 콘서트 ID만 모으는 Set + 고정 주기 스케줄러 ([ADR 0005](./docs/adr/0005-per-concert-zset-queue-with-fixed-rate-scheduler.md)) | 처리량·지연 미측정 |
| **같은 좌석 동시 선점 시 중복 판매** | 좌석 키 하나를 Redis `SET NX PX`로 선점(기본), DB 조건부 UPDATE를 비교 기준으로 함께 구현, 예약 확정 시 `active_seat_id` 유니크가 최종 안전망 ([ADR 0007](./docs/adr/0007-seat-hold-redis-set-nx.md)) | [동시 1,000건 → 두 방식 모두 성공 1·충돌 999·오류 0](./docs/troubleshooting/seat-double-hold-under-concurrency.md), [k6 비교](./docs/load-test.md) |
| 대기열 상태 전이(등록·입장·이탈)가 여러 Redis 명령으로 나뉘어 중간 상태가 새어 나감 | PR #2의 Lua 스크립트 병합 | [60명 동시 등록·배치 40회 동시 실행에도 토큰 1인 1개](./docs/troubleshooting/queue-state-transitions-not-atomic.md) |
| 서버를 N대 띄우면 입장 스케줄러도 N번 돌아 입장 속도가 N배 | 주기마다 Redis 게이트 키 `SET NX PX` ([ADR 0006](./docs/adr/0006-queue-scheduler-gate-key.md)) | [인스턴스 2개 동시 실행 시 4명 → 2명](./docs/troubleshooting/queue-scheduler-runs-on-every-instance.md) |
| 티켓 오픈 전에도 줄을 서고 입장 토큰을 받음 | `Concert.isQueueOpen`으로 오픈 시각·매진/종료 확인, 403 | [기록](./docs/troubleshooting/queue-open-before-ticket-open.md) |
| 같은 좌석을 두 번 등록하면 두 행이 생김 | `(concert_id, section, seat_row, number)` 유니크 제약 + 409 | [기록](./docs/troubleshooting/seat-duplicate-registration.md) |
| 결제 없이 예약이 확정됨, 결제 재시도 시 중복 결제·중복 승인 위험 | 결제 요청(금액 = 좌석 가격 검증, `(user_id, Idempotency-Key)` 유니크) → 승인(`approval_started_at` 조건부 UPDATE로 PG 1회) → 확정, 실패·타임아웃 시 PG 취소 + 선점 해제 ([ADR 0008](./docs/adr/0008-payment-flow-fake-gateway-idempotency.md)) | 동시 요청 20건 → 결제 1건, 동시 승인 10건 → PG 호출 1번, PG 타임아웃 300ms → 1초 안에 실패·취소·해제 ([결제 상태 enum과 DB 제약](./docs/troubleshooting/payment-status-check-constraint.md)) |
| 확정 직전 선점 만료 틈 (4차 리뷰) | 확인 + 연장을 한 번에(`claimForConfirm`) ([ADR 0007](./docs/adr/0007-seat-hold-redis-set-nx.md)) | [두 전략 모두 재현 테스트 실패 → 통과](./docs/troubleshooting/hold-expires-during-confirm.md) |
| 같은 사용자의 옛 결제가 정리되면서 새로 잡은 선점까지 풀림, 승인 중 본인 해제, 확정 직후의 선점 | 선점마다 고유 값을 만들어 결제에 저장하고 승인과 해제 때 비교. 승인 중에는 해제 거절, 선점 직후 판매 여부 재확인 ([ADR 0014](./docs/adr/0014-hold-id-per-hold.md)) | 두 전략 모두 재현 테스트 실패 후 통과 (`RedisPaymentHoldTest`, `DbPaymentHoldTest`) |
| 타임아웃 뒤에 보낸 취소보다 PG 승인이 늦게 끝나면 우리는 실패, PG는 승인으로 남음 | 결과를 모르는 결제를 표시하고 PG를 조회해, 승인이 남아 있으면 취소하고 10분 뒤에도 없을 때 끝냄 ([ADR 0015](./docs/adr/0015-check-unknown-payment-result.md)) | 취소 뒤 늦은 승인을 가짜 PG로 재현, 확인 작업 10개를 동시에 돌려도 조회와 취소 1번 (`PaymentGatewayCheckTest`) |
| 선점 충돌·대기열 길이·결제 실패 사유를 운영 중에 볼 수 없음 | Actuator + Micrometer Prometheus 지표, JSON 로그 ([ADR 0009](./docs/adr/0009-observability-actuator-prometheus-json-logs.md)) | `ObservabilityTest`로 지표 증가·노출과 JSON 출력 확인 |
| `ddl-auto: update`가 유니크 제약을 조용히 건너뛰고 enum check 제약을 갱신하지 않음 | Flyway 기준 마이그레이션 + `ddl-auto: validate`, 기존 DB 보정은 중복이 있으면 지우지 않고 멈춤 ([ADR 0010](./docs/adr/0010-flyway-baseline-and-validate.md)) | `FlywayMigrationTest`로 빈 DB와 기존 DB 확인, [옮기는 절차](./docs/db-migration.md) |
| 예약 취소와 환불: 동시 취소, PG 장애, 취소 순간의 새 구매가 겹침 | `CANCELLING`으로 먼저 바꾼 한 요청만 PG를 부르고(트랜잭션 밖), 환불이 끝난 뒤 좌석을 다시 판매 ([ADR 0011](./docs/adr/0011-reservation-cancel-refund-before-resale.md)) | 동시 취소 20건에 환불 1번, 취소 4건과 구매 8건을 겹쳐 5회 반복해도 환불 1번과 유효 예약 1건 |
| 한 사용자가 좌석을 여러 개 묶어 둠 | 공연당 선점 + 산 좌석 4석까지, 선점과 같은 원자적 단위에서 확인 ([ADR 0012](./docs/adr/0012-per-user-hold-limit.md)) | 두 전략 모두 좌석 20개 동시 선점에 4개만 성공 |
| 다른 서버에서 바뀐 좌석이 화면에 보이지 않음 | SSE + Redis Pub/Sub, 메시지에는 좌석 ID만 싣고 받는 쪽이 현재 상태를 다시 읽음 ([ADR 0013](./docs/adr/0013-seat-stream-sse-redis-pubsub.md)) | 애플리케이션 두 개를 띄워 한쪽의 선점이 다른 쪽 구독자에게 가는 것을 확인 |
| 같은 이메일 동시 가입 시 500 | DB 유니크 위반을 전역 핸들러에서 409로 | [20건 동시 → 201 1건, 409 19건](./docs/troubleshooting/signup-race-returns-500.md) |

---

## 기술 스택과 고른 이유

| 영역 | 기술 | 고른 이유 |
| :--- | :--- | :--- |
| Language/Framework | Kotlin, Spring Boot 3.3, Spring Data JPA, Spring Security | 이전 프로젝트(`smart-order`)와 같은 스택을 이어서 사용 (`PLANNING.md` 3장) |
| Database | PostgreSQL | 좌석/예약/결제처럼 정합성이 중요한 데이터를 관계형 DB로 관리 |
| Migration | Flyway | 스키마 변경을 SQL 파일로 남기고, Hibernate는 `validate`만 함 ([ADR 0010](./docs/adr/0010-flyway-baseline-and-validate.md)) |
| Cache/Queue | Redis | 대기열 순번을 ZSET으로 관리 (`waiting-api` 설계 재사용), 입장 토큰 TTL, 좌석 선점 키(`SET NX PX`) |
| Auth | JWT (jjwt 0.12), BCrypt | 세션 없는(STATELESS) API 인증 |
| Build | Gradle 8.10 (Kotlin DSL, Wrapper 포함), JDK 21 toolchain | |
| Observability | Spring Boot Actuator, Micrometer Prometheus, logstash-logback-encoder | Boot 기본 지원 지표 체계, 3.3에는 내장 구조화 로그가 없어 JSON 인코더 추가 |
| Load test | Grafana k6 (Docker `grafana/k6:1.0.0`) | 로컬 설치 없이 같은 Docker 네트워크에서 실행 |

> `PLANNING.md`는 좌석 선점에 Redisson 분산 락을 제안했지만, 검토 후 쓰지 않았습니다. 좌석 하나를 잡는 일은 Redis 명령 하나(`SET NX PX`)로
> 끝나고, 락 + DB 두 단계로 나누면 "락 해제 후 커밋" 같은 함정이 생기기 때문입니다. 비교는 [ADR 0007](./docs/adr/0007-seat-hold-redis-set-nx.md)를 참고해주세요.

---

## 프로젝트 구조

```
src/main/kotlin/com/ticketrush/
├── TicketRushApplication.kt   # 진입점
├── common/
│   ├── BaseTimeEntity.kt       # 생성/수정 시각 공통화
│   ├── security/                # JWT 발급/검증, Spring Security 설정
│   └── exception/                # 커스텀 예외 + 전역 예외 핸들러
├── config/                     # Redis 등 설정
├── user/                        # 회원/인증 (domain, application, presentation, infrastructure)
├── concert/                     # 콘서트(공연) (domain, application, presentation, infrastructure)
├── seat/                        # 좌석 (domain, application, presentation, infrastructure)
├── queue/                       # 대기열 (application, presentation, infrastructure — DB 미영속, Redis만 사용)
├── seat/application/hold/       # 좌석 선점: SeatHoldService + SeatHoldStrategy(redis | db)
├── reservation/                 # 예약 (결제 승인 시 CONFIRMED)
├── payment/                     # 결제 요청·승인, PaymentGateway(가짜 PG 어댑터)
└── health/                     # 헬스체크
```

각 도메인 패키지는 `domain`(엔티티), `application`(서비스), `presentation`(컨트롤러/DTO),
`infrastructure`(레포지토리) 4개 하위 패키지로 구성됩니다.
부하 테스트 스크립트는 `load-test/`에 있습니다.

### 현재 진행 상태

`PLANNING.md` 로드맵 기준 **4단계(결제, 가짜 PG)까지 작성**

- 회원가입/로그인 (JWT 발급, BCrypt 비밀번호 해시)
- 콘서트 등록(관리자)/목록·상세 조회(공개)
- 좌석 일괄 등록(관리자)/조회(공개)
- `/api/admin/**`는 `ROLE_ADMIN`만 접근 가능하도록 Spring Security로 보호
- **콘서트별 대기열 진입/순번 조회/이탈** (`waiting-api`의 Redis ZSET 설계를 포팅 및 확장, 티켓 오픈 시각 확인)
- **좌석 선점/해제** (대기열 입장 토큰 필요, TTL 5분, `seat-hold.strategy=redis|db`)
- **결제 요청·승인 → 예약 확정** (선점한 본인만, 금액 검증, 멱등성 키, 실패·타임아웃 시 선점 해제)
- **관측성**: `/actuator/health`, `/actuator/prometheus`, JSON 로그
- **내 예약 조회, 예약 취소** (본인만, 취소하면 환불 뒤 좌석 재판매, PG 실패 시 재시도)
- **1인당 좌석 수 제한** (공연당 선점 + 산 좌석, `seat-hold.max-per-user` 기본 4)
- **실시간 좌석 현황** (SSE, 서버가 여러 대여도 전달)

### API 목록

| Method | Endpoint | 인증 |
| :--- | :--- | :--- |
| POST | `/api/auth/signup` | 불필요 |
| POST | `/api/auth/login` | 불필요 |
| GET | `/api/concerts` | 불필요 |
| GET | `/api/concerts/{concertId}` | 불필요 |
| GET | `/api/concerts/{concertId}/seats` | 불필요 |
| GET | `/api/concerts/{concertId}/seats/stream` (SSE) | 불필요 |
| POST | `/api/queue/{concertId}/enter` | 로그인 필요 |
| GET | `/api/queue/{concertId}/rank` | 로그인 필요 |
| DELETE | `/api/queue/{concertId}` | 로그인 필요 |
| POST | `/api/seats/{seatId}/hold` | 로그인 + `X-Entry-Token` 헤더(대기열 입장 토큰) |
| DELETE | `/api/seats/{seatId}/hold` | 로그인 (선점한 본인만). 결제 승인 중이면 409 |
| POST | `/api/payments` (`{"seatId":1,"amount":150000,"method":"FAKE_APPROVE"}`) | 로그인 + `Idempotency-Key` 헤더 (선점한 본인만) |
| POST | `/api/payments/{paymentId}/approve` | 로그인 (결제 요청한 본인만) |
| GET | `/api/reservations?page=0&size=20` | 로그인 (내 예약, 최신순) |
| GET | `/api/reservations/{reservationId}` | 로그인 (본인 예약만) |
| POST | `/api/reservations/{reservationId}/cancel` | 로그인 (본인 예약만). 끝나면 200, 환불이 남으면 202 |
| GET | `/actuator/health`, `/actuator/prometheus` | 불필요 (운영에서는 내부 포트 분리 권장) |
| POST | `/api/admin/concerts` | ROLE_ADMIN 필요 |
| POST | `/api/admin/concerts/{concertId}/seats` | ROLE_ADMIN 필요 |

> ⚠️ 현재 API로는 ADMIN 계정을 만들 수 없습니다 (회원가입은 항상 USER로 생성됩니다).
> 관리자 기능을 테스트하려면 회원가입 후 DB에서 직접 `role`을 `ADMIN`으로 바꿔주세요.
> (`UPDATE users SET role = 'ADMIN' WHERE email = '...';`) 최초 관리자 시딩 스크립트는
> 추후 단계에서 정리할 예정입니다.

### 대기열 동작 방식

1. `POST /api/queue/{concertId}/enter` — Redis ZSET(`queue:{concertId}:wait`)에 등록 (이미 대기
   중이거나 이미 허용된 상태면 그대로 현재 상태만 반환, 순번을 리셋하지 않음)
2. 3초마다(`queue.allow-interval-ms`) 스케줄러가 각 콘서트 대기열 상위 5명(`queue.allow-batch-size`)을
   꺼내서 입장 토큰을 발급 (5분 TTL, `queue.entry-token-ttl-minutes`)
3. `GET /api/queue/{concertId}/rank` — 대기 중이면 순번을, 허용됐으면 입장 토큰을 반환
4. 좌석 선점 API는 `X-Entry-Token` 헤더의 토큰이 그 콘서트·그 사용자에게 발급된 유효한 토큰인지 확인합니다
   (`queue:entry-token:{token}` = `"{concertId}:{userId}"`). 티켓 오픈 시각 전이거나 매진/종료된 콘서트는 1번에서 403입니다.
5. 서버를 여러 대 띄워도 2번은 주기마다 Redis 게이트 키를 잡은 한 대만 실행합니다 ([ADR 0006](./docs/adr/0006-queue-scheduler-gate-key.md)).

### 좌석 선점 동작 방식

1. `POST /api/seats/{seatId}/hold` — 좌석이 SOLD면 409, 입장 토큰이 유효하지 않으면 403
2. 설정한 전략으로 선점 시도. 같은 좌석 동시 요청 중 1건만 200(만료 시각 반환), 나머지는 409
   - `redis`(기본): `SET seat:hold:{concertId}:{seatId} {userId}:{holdId} NX PX 300000`. 만료는 TTL, 해제는 compare-and-delete Lua
   - `db`: `UPDATE seats SET status='HELD', ... WHERE id=? AND (status='AVAILABLE' OR 만료된 HELD)`, 1행이면 성공
   - 한 공연에서 선점 중인 좌석과 산 좌석을 합쳐 4석(`seat-hold.max-per-user`)을 넘으면 409입니다
   - 선점한 뒤 판매 여부를 다시 읽어, 그 사이 팔렸으면 풀고 409를 돌려줍니다
3. 결제로 넘어갑니다(아래 "결제 동작 방식"). 결제 없이 확정하던 `POST /api/reservations`는 4차에서 지웠습니다.
4. 좌석 조회(`GET /api/concerts/{id}/seats`)는 전략이 판단한 유효 선점을 `HELD`로 보여줍니다

### 결제 동작 방식

1. `POST /api/payments` + `Idempotency-Key` — 선점자 확인(403), `amount`가 좌석 가격과 다르면 400, 예약(PENDING) + 결제(PENDING) 생성.
   같은 키로 다시 오면 같은 결제를, 내용이 다르면 409를 돌려줍니다.
2. `POST /api/payments/{id}/approve`: 승인 시작 표시를 조건부 UPDATE로 잡은 요청만 진행(동시 요청은 409 또는 이전 결과). 결제를 만든 선점인지 확인하며 30초 연장, 금액 재확인, 가짜 PG 승인(타임아웃 5초) 순서입니다
   - 승인: 좌석 `SOLD` + 예약 `CONFIRMED`(`active_seat_id` 유니크) + 결제 `SUCCESS`를 한 트랜잭션으로, 커밋 후 선점 해제
   - 거절, 타임아웃, 오류: 결제 `FAILED`(사유 코드) + 예약 `CANCELLED` + 선점 해제. 타임아웃과 오류는 이어서 PG 취소를 보내고(최대 5초), 응답의 `cancelPending`이 `true`입니다
   - `cancelPending`인 결제는 1분마다 PG에 조회합니다. 승인이 남아 있으면 취소하고, 10분(`payment.unknown-watch`)이 지난 뒤에도 승인이 없으면 `false`가 됩니다. 승인을 다시 호출하면 PG를 부르지 않고 현재 값을 돌려줍니다
   - 승인을 처리하는 동안 `DELETE /api/seats/{seatId}/hold`는 409입니다
3. 가짜 PG는 `method`로 결과를 정합니다: `FAKE_APPROVE`(승인), `FAKE_DECLINE`(거절), `FAKE_TIMEOUT`(늦은 응답). 실제 PG는 호출하지 않습니다.
4. 승인 요청 없이 10분(`payment.request-ttl`)이 지난 결제는 정리 작업이 `EXPIRED`로 실패 처리합니다.

### 예약 취소 동작 방식

1. `POST /api/reservations/{id}/cancel`: 예약을 `CANCELLING`으로 바꾼 요청 하나만 PG 취소를 부릅니다. 좌석은 아직 `SOLD`입니다.
2. PG 취소가 끝나면 예약 `CANCELLED` + 결제 `REFUNDED` + 좌석 `AVAILABLE`을 한 트랜잭션으로 저장합니다(200).
3. PG가 실패하거나 응답이 늦으면 `CANCELLING`으로 남습니다(202). 사용자가 다시 취소하거나 1분 주기 작업이 이어서 처리합니다.

### 실시간 좌석 현황 (SSE)

`GET /api/concerts/{concertId}/seats/stream`을 구독하면 `snapshot`(전체 좌석) 뒤에 `seats`(바뀐 좌석)를 보냅니다.
```
event:snapshot
data:{"concertId":1,"seats":[{"seatId":1,"status":"HELD"},{"seatId":2,"status":"AVAILABLE"}]}

event:seats
data:{"concertId":1,"seats":[{"seatId":1,"status":"SOLD"}]}
```

`waiting-api` 원본 설계와 달리, "입장 허용" 상태를 별도의 Set으로 관리하지 않고 **입장 토큰
자체의 Redis TTL을 허용 상태의 유일한 근거로 사용**합니다. 원본은 허용 여부를 Set 멤버십으로
판단했는데, Set 멤버는 개별 TTL을 가질 수 없어서 토큰이 만료된 뒤에도 영원히 "허용됨" 상태로
남는 문제가 있었습니다. 자세한 내용은 [ADR 0004](./docs/adr/0004-entry-token-ttl-as-admission-state.md)을 참고해주세요.

---

## 실행 방법

### 1. 인프라 실행 (PostgreSQL + Redis)
```bash
docker compose up -d
```

### 2. 환경변수 (선택)
로컬 개발은 `application.yml`의 기본값으로 바로 동작합니다. 운영처럼 값을 바꾸려면
[`.env.example`](./.env.example)을 참고해 환경변수로 넘겨주세요. Spring Boot는 `.env` 파일을
자동으로 읽지 않으므로, 셸에서 `export` 하거나 IDE 실행 설정에 넣어야 합니다.
`JWT_SECRET`은 운영에서 반드시 바꿔야 합니다.

### 3. 애플리케이션 실행
Gradle Wrapper가 저장소에 포함되어 있어 Gradle을 따로 설치할 필요가 없습니다 (JDK 21 필요).
```bash
./gradlew bootRun
```
스키마는 기동할 때 Flyway가 만듭니다. `ddl-auto: update`를 쓰던 이전 버전의 DB가 남아 있으면 기동이 멈추는데,
[스키마 마이그레이션](./docs/db-migration.md)의 절차로 옮기거나 필요 없는 로컬 데이터라면 볼륨을 새로 만들어주세요.

기동 후 `http://localhost:8080/health` 로 정상 기동 여부를 확인할 수 있습니다.

### 4. 부하 테스트 (k6, Docker)
[`docs/load-test.md`](./docs/load-test.md)의 "재현 방법"을 참고해주세요 (`load-test/run.sh <redis|db> <좌석 수>`).

### 5. 시연 스크립트 (Node.js 22 이상)
```bash
node scripts/demo.mjs
```
대기열, 동시 선점, 결제, 취소와 환불, 실시간 좌석 현황을 차례로 보여줍니다. 관리자 계정을 만들려고 로컬 DB의 역할을 직접 바꾸므로 로컬에서만 쓰세요.

---

## 테스트 실행 방법

```bash
docker compose up -d   # 테스트도 PostgreSQL/Redis가 떠 있어야 합니다
./gradlew test
```

JDK 21이 없으면 Docker로 실행할 수 있습니다 (PostgreSQL/Redis 컨테이너와 같은 네트워크에서):
```bash
docker run --rm --network <네트워크> -v "$PWD:/work" -w /work \
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://<pg 컨테이너>:5432/ticket_rush \
  -e SPRING_DATA_REDIS_HOST=<redis 컨테이너> -e REDIS_HOST=<redis 컨테이너> \
  gradle:8.10-jdk21 ./gradlew test
```

| 테스트 | 내용 |
| :--- | :--- |
| `QueueServiceTest` (10) | 대기열 등록·입장·이탈 Lua 원자성, 동시 등록/입장, 오픈 시각 확인, 다중 인스턴스 게이트 |
| `RedisSeatHoldTest` / `DbSeatHoldTest` (13 + 12) | 같은 좌석 동시 1,000건 중 성공 1, 입장 토큰 검증, 만료, 본인 해제, 선점자만 확정, 유니크 안전망, 확정 도중 선점 만료 방지, 1인당 좌석 수 제한(동시 요청, 해제, 만료, 확정, 취소) |
| `PaymentFlowTest` (12) | 결제 성공 흐름, 금액 검증, 비선점자 403, 멱등성 키(재요청·동시 20건), 동시 승인 10건 → PG 1회, 거절·타임아웃 시 선점 해제·PG 취소, 선점 만료, 정리 작업 |
| `RedisPaymentHoldTest` / `DbPaymentHoldTest` (7 + 7) | 옛 결제 정리와 새 선점, 승인 중 해제 거절, 승인과 해제와 다른 사용자의 선점 경합, 확정 직후의 선점, 고유 값이 없는 배포 전 결제와 선점 |
| `PaymentGatewayCheckTest` (12) | 취소 뒤 늦은 승인 취소, 거래 없음 확인, 동시 확인 10건에 조회와 취소 1번, 확인이나 승인 도중 서버 종료, PG 장애 재시도와 지표, 취소 무응답 시 시간 제한 |
| `FakePaymentGatewayTest` (2) | 승인, 거절, 취소, 기록 없음 조회, 승인보다 먼저 온 취소 |
| `ReservationCancelTest` (9) | 취소와 재판매, 동시 취소, 취소와 새 구매 경합, PG 실패와 지연 뒤 재시도, 권한, 목록과 상세 |
| `RedisSeatStreamTest` / `DbSeatStreamTest` (6 + 6) | 구독 직후 전체 상태, 선점과 해제와 만료와 판매와 취소 알림, 서버 두 대 사이 전달, 놓친 알림 보정, DB 커넥션을 붙잡지 않음, 없는 공연 404 |
| `SeatStreamHubTest` (1) | 읽기 오류가 나도 주기 작업이 계속됨 |
| `PaymentBypassTest` (2) | 결제 없이 확정하는 API 없음, `Idempotency-Key` 누락 400 |
| `ObservabilityTest` (5) | 선점·대기열 지표, health·prometheus 노출, 민감 엔드포인트 차단, JSON 로그 |
| `SeatDuplicateRegistrationTest` (1) | 같은 좌석 두 번 등록 → 409 |
| `ConcurrentSignUpTest` (1) | 같은 이메일 동시 가입 20건 → 201 1건, 409 19건 |
| `FlywayMigrationTest` (7) | 빈 DB 마이그레이션 후 validate, 기존 DB의 빠진 제약 보정, 중복 좌석이 있으면 행을 남기고 중단, 진행 중인 선점과 결제가 있는 DB에 V5 적용 |
| `TicketRushApplicationTests` (1) | 컨텍스트 로드 |

---

## 알려진 한계와 다음 계획

- **결제는 가짜 PG입니다.** 실제 PG 연동, 웹훅, 부분 취소는 없습니다. 가짜 PG의 거래 기록은 메모리에 있어 재시작하면 사라지고, 서버가 여러 대면 다른 서버의 거래를 조회할 수 없습니다.
- 결과를 모르는 결제는 10분 동안 지켜봅니다. PG가 그보다 늦게 승인하면 놓칩니다. 실제 PG를 붙일 때 그 PG의 최대 처리 시간에 맞춰야 합니다. 취소를 확인하는 동안 사용자에게는 결제가 잠시 승인된 것으로 보일 수 있고, 끝났다는 알림은 보내지 않습니다.
- 확인이 계속 실패하는 결제는 지표(`ticketrush_payment_unsettled`)와 오류 로그로 보이지만 알림 규칙은 없습니다.
- 승인 도중 서버가 죽은 결제는 10분 동안 "처리 중"(409)으로 남았다가 정리 작업이 실패 처리하고 PG 상태를 확인합니다.
- 관측성은 지표·JSON 로그까지입니다. 대시보드·알림 규칙·분산 추적은 없습니다.
- 예약 취소는 전액 환불만 합니다. 취소 수수료와 기한이 없고, 환불 재시도에 횟수 상한이나 알림이 없습니다. PG 장애가 길면 그동안 좌석이 팔리지 않습니다.
- SSE 동시 접속 수에 제한이 없고, 접속자가 많을 때의 처리량은 재지 않았습니다.
- 관리자 통계는 아직 없습니다.
- Redis 전략에서도 선점 요청마다 좌석과 콘서트 확인용 DB 조회가 1번 있고, 성공하면 판매 여부를 다시 읽느라 1번 더 읽습니다. 부하 테스트에서 이 조회가 DB 트랜잭션 대부분을 차지했습니다 ([부하 테스트](./docs/load-test.md)).
- Redis 전략은 선점 상태가 Redis에만 있어, Redis 장애(재시작·failover로 키 유실) 시 진행 중인 선점이 사라질 수 있습니다. 이 경우에도 확정 단계의 `SOLD` 조건부 UPDATE와 `active_seat_id` 유니크 때문에 이중 판매는 나지 않지만, 선점했던 사용자가 좌석을 잃을 수 있습니다.
- DB 전략의 만료 판단은 애플리케이션 시각을 씁니다. 인스턴스 사이 시계 오차만큼 만료 시점이 흔들릴 수 있습니다.
- 1인당 좌석 수 제한, SSE 알림, 선점 뒤 판매 여부 재확인을 넣은 뒤 100석 선점 처리량이 Redis 약 21%, DB 약 14% 줄었습니다(2026-12-27, 같은 날 옛 코드와 비교, [부하 테스트](./docs/load-test.md)).
- 부하 테스트는 한 PC의 Docker Desktop에서 앱·DB·Redis·k6를 함께 돌린 결과입니다. 운영 환경 수치가 아닙니다.
- 다중 인스턴스 입장 게이트는 같은 JVM 안의 서비스 두 개로만 검증했습니다. 실제 여러 대 배포에서는 미측정입니다.
- `DataIntegrityViolationException`을 모두 409로 바꿉니다. 제약별 메시지 분리는 하지 않았습니다.
- `ddl-auto: update`로 만든 기존 DB는 자동으로 옮겨지지 않습니다. 중복 행을 확인하고 baseline을 한 번 켜야 합니다([절차](./docs/db-migration.md)).
- ADMIN 계정 시딩 수단이 없습니다 (위 API 목록 참고).
