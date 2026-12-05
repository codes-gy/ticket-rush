# 🎫 ticket-rush

> 콘서트별 Redis ZSET 대기열과, TTL이 곧 "입장 허용 상태"인 입장 토큰까지 구현한 실시간 티켓팅 백엔드입니다. 좌석 선점(동시성 제어)·결제는 아직 구현 전입니다.

<!-- TODO: 시연 GIF/스크린샷 추가 (아직 없음) -->

실시간 콘서트 티켓팅 시스템 — 백엔드 채용 포트폴리오용 프로젝트입니다.
전체 기획 배경, 핵심 시나리오, 기술적 과제와 해결 전략, 개발 로드맵은 [`PLANNING.md`](./PLANNING.md)를 참고해주세요.

---

## 맡은 부분

개인 프로젝트입니다. 기획(`PLANNING.md`)과 백엔드 구현(회원/인증, 콘서트·좌석 CRUD, 대기열 모듈)을 직접 했습니다.

---

## 핵심 문제와 해결

| 문제 | 해결 (ADR) | 결과 (문제 해결 기록) |
| :--- | :--- | :--- |
| 원본 `waiting-api`는 입장 허용 여부를 Redis Set 멤버십으로 판단해, 토큰이 만료돼도 영원히 "허용됨"으로 남음 | 허용 Set을 없애고 사용자별 입장 토큰 키의 TTL을 허용 상태의 유일한 근거로 사용 ([ADR 0001](./docs/adr/0001-entry-token-ttl-as-admission-state.md)) | [만료되지 않는 입장 허용 상태](./docs/troubleshooting/admission-state-never-expires.md) — 자동 테스트·수치 측정은 아직 없음 |
| 대기열을 콘서트별로 나누면서 스케줄러가 어떤 콘서트를 처리할지 알아야 함 | 콘서트별 ZSET + 대기열이 생긴 콘서트 ID만 모으는 Set + 고정 주기 스케줄러 ([ADR 0002](./docs/adr/0002-per-concert-zset-queue-with-fixed-rate-scheduler.md)) | 처리량·지연 미측정 |

> 이 저장소의 핵심 과제인 **좌석 중복 판매 방지(좌석 선점)** 는 아직 구현하지 않았습니다. 아래 "알려진 한계"를 참고해주세요.

---

## 기술 스택과 고른 이유

| 영역 | 기술 | 고른 이유 |
| :--- | :--- | :--- |
| Language/Framework | Kotlin, Spring Boot 3.3, Spring Data JPA, Spring Security | 이전 프로젝트(`smart-order`)와 같은 스택을 이어서 사용 (`PLANNING.md` 3장) |
| Database | PostgreSQL | 좌석/예약/결제처럼 정합성이 중요한 데이터를 관계형 DB로 관리 |
| Cache/Queue | Redis | 대기열 순번을 ZSET으로 관리 (`waiting-api` 설계 재사용), 입장 토큰 TTL |
| Auth | JWT (jjwt 0.12), BCrypt | 세션 없는(STATELESS) API 인증 |
| Build | Gradle 8.10 (Kotlin DSL, Wrapper 포함), JDK 21 toolchain | |

> Redisson(분산 락)은 아직 사용하는 코드가 없어 의존성에 포함하지 않았습니다.
> `PLANNING.md`의 좌석 선점 단계를 구현할 때 추가할 예정입니다.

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
├── reservation/domain/          # 예약 (엔티티만 존재, 아직 기능 미구현)
├── payment/domain/              # 결제 (엔티티만 존재, 아직 기능 미구현)
└── health/                     # 헬스체크
```

각 도메인 패키지는 `domain`(엔티티), `application`(서비스), `presentation`(컨트롤러/DTO),
`infrastructure`(레포지토리) 4개 하위 패키지로 구성됩니다. `reservation`/`payment`는 아직
엔티티만 있고 나머지 계층은 해당 기능을 구현하는 단계에서 추가됩니다.

### 현재 진행 상태

`PLANNING.md` 로드맵 기준 **2단계(대기열 모듈)까지 작성**

- 회원가입/로그인 (JWT 발급, BCrypt 비밀번호 해시)
- 콘서트 등록(관리자)/목록·상세 조회(공개)
- 좌석 일괄 등록(관리자)/조회(공개)
- `/api/admin/**`는 `ROLE_ADMIN`만 접근 가능하도록 Spring Security로 보호
- **콘서트별 대기열 진입/순번 조회/이탈** (`waiting-api`의 Redis ZSET 설계를 포팅 및 확장)

아직 좌석 선점(동시성 제어)과 결제는 구현 전입니다.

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
4. 입장 토큰은 3단계(좌석 선점)에서 좌석 선택 화면 접근 권한 검증에 사용될 예정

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

---

## 테스트 실행 방법

```bash
docker compose up -d   # 테스트도 PostgreSQL/Redis가 떠 있어야 합니다
./gradlew test
```

현재 테스트는 스프링 컨텍스트 로드 확인(`TicketRushApplicationTests.contextLoads`) 1개뿐입니다.
대기열 로직에 대한 자동 테스트는 아직 없습니다.

---

## 알려진 한계와 다음 계획

- **좌석 선점(Seat Hold)은 구현되지 않았습니다.** `Seat`에 `HELD` 상태와 `@Version`(낙관적 락) 컬럼만
  있고, 선점 API·분산 락·선점 만료 처리는 없습니다. 따라서 "좌석 중복 판매 방지"는 아직 이 저장소에서
  검증되지 않았습니다. (`PLANNING.md` 3단계)
- 결제·예약은 엔티티만 있고 API가 없습니다. (`PLANNING.md` 4단계)
- 입장 토큰을 검증하는 API가 아직 없습니다. 토큰은 발급만 되고, 좌석 선점 단계에서 사용할 예정입니다.
- 부하 테스트(k6)는 아직 하지 않았습니다. 처리량·지연 수치는 미측정입니다.
- 대기열은 Redis 명령을 여러 번 나눠 호출합니다(예: `ZPOPMIN` 후 토큰 `SET`). 이 사이에 장애가 나면
  꺼낸 사용자가 대기열과 허용 상태 양쪽에서 빠질 수 있습니다.
- 현재 `main`의 일부 컨트롤러 KDoc에 `/api/concerts/**` 같은 표기가 있어 Kotlin이 중첩 주석으로
  해석해 `compileKotlin`이 "Unclosed comment"로 실패합니다. 이 브랜치에는 PR #2의 같은 수정 커밋을
  그대로 cherry-pick해 두었습니다(내용이 같아 merge 충돌 없음). 대기열 원자성 보강은 PR #2에 있습니다.
- `ddl-auto: update`를 쓰고 있습니다. 스키마가 안정되면 Flyway/Liquibase로 옮길 예정입니다.
- ADMIN 계정 시딩 수단이 없습니다 (위 API 목록 참고).
