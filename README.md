# 🎫 ticket-rush

> 같은 좌석에 동시 요청 1,000건을 보내도 정확히 1건만 선점되는 것을 Redis `SET NX PX`·DB 조건부 UPDATE 두 방식 모두 통합 테스트로 확인하고, k6로 두 방식을 비교해 Redis 방식을 기본값으로 고른 실시간 티켓팅 백엔드입니다. 결제는 아직 목업도 없이 "즉시 확정"으로 대신합니다.

<!-- TODO: 시연 GIF/스크린샷 추가 (아직 없음) -->

실시간 콘서트 티켓팅 시스템 — 백엔드 채용 포트폴리오용 프로젝트입니다.
전체 기획 배경, 핵심 시나리오, 기술적 과제와 해결 전략, 개발 로드맵은 [`PLANNING.md`](./PLANNING.md)를 참고해주세요.

---

## 맡은 부분

개인 프로젝트입니다. 기획(`PLANNING.md`)과 백엔드 구현(회원/인증, 콘서트·좌석 CRUD, 대기열 모듈, 좌석 선점·예약 확정, 부하 테스트)을 직접 했습니다.

---

## 핵심 문제와 해결

| 문제 | 해결 (ADR) | 결과 (문제 해결 기록) |
| :--- | :--- | :--- |
| 원본 `waiting-api`는 입장 허용 여부를 Redis Set 멤버십으로 판단해, 토큰이 만료돼도 영원히 "허용됨"으로 남음 | 허용 Set을 없애고 사용자별 입장 토큰 키의 TTL을 허용 상태의 유일한 근거로 사용 ([ADR 0001](./docs/adr/0001-entry-token-ttl-as-admission-state.md)) | [만료되지 않는 입장 허용 상태](./docs/troubleshooting/admission-state-never-expires.md) — 자동 테스트·수치 측정은 아직 없음 |
| 대기열을 콘서트별로 나누면서 스케줄러가 어떤 콘서트를 처리할지 알아야 함 | 콘서트별 ZSET + 대기열이 생긴 콘서트 ID만 모으는 Set + 고정 주기 스케줄러 ([ADR 0002](./docs/adr/0002-per-concert-zset-queue-with-fixed-rate-scheduler.md)) | 처리량·지연 미측정 |
| **같은 좌석 동시 선점 시 중복 판매** | 좌석 키 하나를 Redis `SET NX PX`로 선점(기본), DB 조건부 UPDATE를 비교 기준으로 함께 구현, 예약 확정 시 `active_seat_id` 유니크가 최종 안전망 ([ADR 0004](./docs/adr/0004-seat-hold-redis-set-nx.md)) | [동시 1,000건 → 두 방식 모두 성공 1·충돌 999·오류 0](./docs/troubleshooting/seat-double-hold-under-concurrency.md), [k6 비교](./docs/load-test.md) |
| 대기열 상태 전이(등록·입장·이탈)가 여러 Redis 명령으로 나뉘어 중간 상태가 새어 나감 | PR #2의 Lua 스크립트 병합 | [60명 동시 등록·배치 40회 동시 실행에도 토큰 1인 1개](./docs/troubleshooting/queue-state-transitions-not-atomic.md) |
| 서버를 N대 띄우면 입장 스케줄러도 N번 돌아 입장 속도가 N배 | 주기마다 Redis 게이트 키 `SET NX PX` ([ADR 0003](./docs/adr/0003-queue-scheduler-gate-key.md)) | [인스턴스 2개 동시 실행 시 4명 → 2명](./docs/troubleshooting/queue-scheduler-runs-on-every-instance.md) |
| 티켓 오픈 전에도 줄을 서고 입장 토큰을 받음 | `Concert.isQueueOpen`으로 오픈 시각·매진/종료 확인, 403 | [기록](./docs/troubleshooting/queue-open-before-ticket-open.md) |
| 같은 좌석을 두 번 등록하면 두 행이 생김 | `(concert_id, section, seat_row, number)` 유니크 제약 + 409 | [기록](./docs/troubleshooting/seat-duplicate-registration.md) |
| 같은 이메일 동시 가입 시 500 | DB 유니크 위반을 전역 핸들러에서 409로 | [20건 동시 → 201 1건, 409 19건](./docs/troubleshooting/signup-race-returns-500.md) |

---

## 기술 스택과 고른 이유

| 영역 | 기술 | 고른 이유 |
| :--- | :--- | :--- |
| Language/Framework | Kotlin, Spring Boot 3.3, Spring Data JPA, Spring Security | 이전 프로젝트(`smart-order`)와 같은 스택을 이어서 사용 (`PLANNING.md` 3장) |
| Database | PostgreSQL | 좌석/예약/결제처럼 정합성이 중요한 데이터를 관계형 DB로 관리 |
| Cache/Queue | Redis | 대기열 순번을 ZSET으로 관리 (`waiting-api` 설계 재사용), 입장 토큰 TTL, 좌석 선점 키(`SET NX PX`) |
| Auth | JWT (jjwt 0.12), BCrypt | 세션 없는(STATELESS) API 인증 |
| Build | Gradle 8.10 (Kotlin DSL, Wrapper 포함), JDK 21 toolchain | |
| Load test | Grafana k6 (Docker `grafana/k6:1.0.0`) | 로컬 설치 없이 같은 Docker 네트워크에서 실행 |

> `PLANNING.md`는 좌석 선점에 Redisson 분산 락을 제안했지만, 검토 후 쓰지 않았습니다. 좌석 하나를 잡는 일은 Redis 명령 하나(`SET NX PX`)로
> 끝나고, 락 + DB 두 단계로 나누면 "락 해제 후 커밋" 같은 함정이 생기기 때문입니다. 비교는 [ADR 0004](./docs/adr/0004-seat-hold-redis-set-nx.md)를 참고해주세요.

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
├── reservation/                 # 예약 확정 (선점자만, 결제는 아직 즉시 확정으로 대신)
├── payment/domain/              # 결제 (엔티티만 존재, 아직 기능 미구현)
└── health/                     # 헬스체크
```

각 도메인 패키지는 `domain`(엔티티), `application`(서비스), `presentation`(컨트롤러/DTO),
`infrastructure`(레포지토리) 4개 하위 패키지로 구성됩니다. `payment`는 아직 엔티티만 있습니다.
부하 테스트 스크립트는 `load-test/`에 있습니다.

### 현재 진행 상태

`PLANNING.md` 로드맵 기준 **3단계(좌석 선점 동시성 제어)까지 작성**, 4단계(결제)는 예약 즉시 확정으로 대신

- 회원가입/로그인 (JWT 발급, BCrypt 비밀번호 해시)
- 콘서트 등록(관리자)/목록·상세 조회(공개)
- 좌석 일괄 등록(관리자)/조회(공개)
- `/api/admin/**`는 `ROLE_ADMIN`만 접근 가능하도록 Spring Security로 보호
- **콘서트별 대기열 진입/순번 조회/이탈** (`waiting-api`의 Redis ZSET 설계를 포팅 및 확장, 티켓 오픈 시각 확인)
- **좌석 선점/해제** (대기열 입장 토큰 필요, TTL 5분, `seat-hold.strategy=redis|db`)
- **예약 확정** (선점한 본인만, 좌석 `SOLD` 전환 + 좌석당 유효 예약 1개 유니크)

결제(목업 PG)·예약 조회/취소·SSE는 아직 구현 전입니다.

### API 목록

| Method | Endpoint | 인증 |
| :--- | :--- | :--- |
| POST | `/api/auth/signup` | 불필요 |
| POST | `/api/auth/login` | 불필요 |
| GET | `/api/concerts` | 불필요 |
| GET | `/api/concerts/{concertId}` | 불필요 |
| GET | `/api/concerts/{concertId}/seats` | 불필요 |
| POST | `/api/queue/{concertId}/enter` | 로그인 필요 |
| GET | `/api/queue/{concertId}/rank` | 로그인 필요 |
| DELETE | `/api/queue/{concertId}` | 로그인 필요 |
| POST | `/api/seats/{seatId}/hold` | 로그인 + `X-Entry-Token` 헤더(대기열 입장 토큰) |
| DELETE | `/api/seats/{seatId}/hold` | 로그인 (선점한 본인만) |
| POST | `/api/reservations` (`{"seatId": 1}`) | 로그인 (선점한 본인만) |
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
5. 서버를 여러 대 띄워도 2번은 주기마다 Redis 게이트 키를 잡은 한 대만 실행합니다 ([ADR 0003](./docs/adr/0003-queue-scheduler-gate-key.md)).

### 좌석 선점 동작 방식

1. `POST /api/seats/{seatId}/hold` — 좌석이 SOLD면 409, 입장 토큰이 유효하지 않으면 403
2. 설정한 전략으로 선점 시도. 같은 좌석 동시 요청 중 1건만 200(만료 시각 반환), 나머지는 409
   - `redis`(기본): `SET seat:hold:{concertId}:{seatId} {userId} NX PX 300000`. 만료는 TTL, 해제는 compare-and-delete Lua
   - `db`: `UPDATE seats SET status='HELD', ... WHERE id=? AND (status='AVAILABLE' OR 만료된 HELD)`, 1행이면 성공
3. `POST /api/reservations` — 현재 선점자가 본인인지 확인하면서 선점을 30초(`seat-hold.confirm-window`) 이상 남도록 연장하고, 본인이면 한 트랜잭션에서 `SOLD` 조건부 UPDATE + 예약 INSERT(`active_seat_id` 유니크), 커밋 후 선점 해제
4. 좌석 조회(`GET /api/concerts/{id}/seats`)는 전략이 판단한 유효 선점을 `HELD`로 보여줍니다

`waiting-api` 원본 설계와 달리, "입장 허용" 상태를 별도의 Set으로 관리하지 않고 **입장 토큰
자체의 Redis TTL을 허용 상태의 유일한 근거로 사용**합니다. 원본은 허용 여부를 Set 멤버십으로
판단했는데, Set 멤버는 개별 TTL을 가질 수 없어서 토큰이 만료된 뒤에도 영원히 "허용됨" 상태로
남는 문제가 있었습니다. 자세한 내용은 [ADR 0001](./docs/adr/0001-entry-token-ttl-as-admission-state.md)을 참고해주세요.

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
기동 후 `http://localhost:8080/health` 로 정상 기동 여부를 확인할 수 있습니다.

### 4. 부하 테스트 (k6, Docker)
[`docs/load-test.md`](./docs/load-test.md)의 "재현 방법"을 참고해주세요 (`load-test/run.sh <redis|db> <좌석 수>`).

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
| `RedisSeatHoldTest` / `DbSeatHoldTest` (8 + 8) | 같은 좌석 동시 1,000건 → 성공 1, 입장 토큰 검증, 만료, 본인 해제, 선점자만 확정, 유니크 안전망, 확정 도중 선점 만료 방지 |
| `SeatDuplicateRegistrationTest` (1) | 같은 좌석 두 번 등록 → 409 |
| `ConcurrentSignUpTest` (1) | 같은 이메일 동시 가입 20건 → 201 1건, 409 19건 |
| `TicketRushApplicationTests` (1) | 컨텍스트 로드 |

---

## 알려진 한계와 다음 계획

- **결제가 없습니다.** `POST /api/reservations`는 결제 성공으로 간주하고 바로 확정합니다. 목업 PG, 결제 실패/타임아웃 보상은 4단계 과제입니다.
- 예약 조회/취소, SSE 좌석 현황 푸시, 관리자 통계는 아직 없습니다.
- 선점 수 제한이 없습니다. 한 사용자가 여러 좌석을 동시에 선점할 수 있습니다.
- Redis 전략에서도 선점 요청마다 좌석→콘서트 확인용 DB 조회가 1번 있습니다. 부하 테스트에서 이 조회가 DB 트랜잭션 대부분을 차지했습니다 ([부하 테스트](./docs/load-test.md)).
- Redis 전략은 선점 상태가 Redis에만 있어, Redis 장애(재시작·failover로 키 유실) 시 진행 중인 선점이 사라질 수 있습니다. 이 경우에도 확정 단계의 `SOLD` 조건부 UPDATE와 `active_seat_id` 유니크 때문에 이중 판매는 나지 않지만, 선점했던 사용자가 좌석을 잃을 수 있습니다.
- DB 전략의 만료 판단은 애플리케이션 시각을 씁니다. 인스턴스 사이 시계 오차만큼 만료 시점이 흔들릴 수 있습니다.
- 부하 테스트는 한 PC의 Docker Desktop에서 앱·DB·Redis·k6를 함께 돌린 결과입니다. 운영 환경 수치가 아닙니다.
- 다중 인스턴스 입장 게이트는 같은 JVM 안의 서비스 두 개로만 검증했습니다. 실제 여러 대 배포에서는 미측정입니다.
- `DataIntegrityViolationException`을 모두 409로 바꿉니다. 제약별 메시지 분리는 하지 않았습니다.
- `ddl-auto: update`를 쓰고 있습니다. 이미 중복 좌석이 있는 DB에는 새 유니크 제약이 조용히 추가되지 않습니다. Flyway/Liquibase로 옮길 예정입니다.
- ADMIN 계정 시딩 수단이 없습니다 (위 API 목록 참고).
