# 0007. 좌석 선점은 Redis `SET NX PX` 한 명령으로 하고(기본값), DB 조건부 UPDATE를 비교 기준으로 함께 둔다

- 상태: 채택됨
- 날짜: 2026-12-05
- 번호 메모: 처음에는 0004였지만, 열린 PR #4가 0001~0003을 먼저 쓰고 있어 0007으로 옮겼습니다 ([merge 계획](../MERGE_PLAN.md)).

## 맥락

`PLANNING.md` 4.3의 핵심 요구는 "같은 좌석에 동시에 여러 명이 요청해도 단 한 명만 선점, 선점은 TTL(5~10분) 후 자동 해제,
선점한 사용자만 결제로 진행"입니다. 기획서는 Redisson 분산 락(락 → DB 확인 → HELD 저장 → 락 해제)을 제안했고, 낙관적 락과의
비교 실험을 권했습니다. 결정에 필요한 질문은 두 가지였습니다.

1. 선점의 원자성을 어디에서 보장할까 (Redis 명령 하나 vs DB 문장 하나 vs 락 + 여러 단계)
2. 선점 상태(Redis)와 판매 상태(DB)가 따로 있으면, 결제 확정 때 어떻게 맞출까

## 결정

- **기본: Redis `SET seat:hold:{concertId}:{seatId} {userId}:{holdId} NX PX {ttl}`** (`RedisSeatHoldStrategy`). `holdId`는 선점마다 새로 만드는 값으로 [ADR 0014](./0014-hold-id-per-hold.md)에서 추가했습니다.
  - 같은 사용자의 재선점은 같은 Lua 스크립트에서 `GET` 비교로 멱등 처리(만료 연장 없음).
  - 해제는 값 비교 후 삭제(compare-and-delete Lua)라 본인만 해제할 수 있습니다. 만료는 키 TTL이 처리합니다.
  - 선점 중에는 DB에 쓰지 않습니다. DB 좌석 상태는 결제 확정 때만 `AVAILABLE → SOLD`로 바뀝니다.
- **비교 기준: DB 조건부 UPDATE** (`DbSeatHoldStrategy`, `seat-hold.strategy=db`).
  `UPDATE seats SET status='HELD', held_by_user_id=?, hold_expires_at=? WHERE id=? AND (status='AVAILABLE' OR (status='HELD' AND hold_expires_at < now))`
  — 바뀐 행이 1이면 성공. 만료된 행은 정리 스케줄러(처음 10초, [ADR 0013](./0013-seat-stream-sse-redis-pubsub.md)부터 1초 주기)가 AVAILABLE로 되돌립니다.
- 두 방식은 `SeatHoldStrategy` 인터페이스 뒤에 있고 `seat-hold.strategy`(기본 `redis`)로 바꿉니다. 입장 토큰 검증, SOLD 확인, 응답 변환은
  전략 밖(`SeatHoldService`)에서 공통으로 합니다.
- **결제 확정 시 정합성 (두 전략 공통, `PaymentService.approve`)**
  1. 전략에 "결제를 만든 선점이 지금도 그대로인지 확인 + 선점이 `seat-hold.confirm-window`(기본 30초) 이상 남도록 연장"을 한 번에 요청하고, 아니면 PG를 부르지 않고 결제를 실패로 끝냄
     (Redis: GET 비교 후 PEXPIRE Lua, DB: `held_by_user_id`, `hold_id`, 만료 조건을 건 UPDATE). 4차 리뷰에서 추가했습니다(아래 메모 참고)
  2. PG가 승인하면 한 트랜잭션에서 `UPDATE seats SET status='SOLD' WHERE id=? AND status<>'SOLD'`(0행이면 실패 처리 후 PG 취소) + 예약 `CONFIRMED`
     (`reservations.active_seat_id` 유니크 — 유효 예약이면 seat_id, 취소되면 NULL)
  3. 커밋 후 선점 해제(Redis 키 삭제)
  - 결제 단계가 생기기 전의 확정 메서드 `ReservationService.confirm`은 API에서 부르지 않고 테스트에서만 씁니다.
  - 확정이 confirm-window보다 오래 걸리거나, Redis 장애로 키가 사라지거나, 누군가 DB를 직접 고쳐 상태가 어긋나도,
    DB의 SOLD 조건부 UPDATE와 유니크 제약이 "한 좌석에 유효 예약 하나"를 보장합니다. Redis는 "누가 결제할 자격이 있나"를, DB는
    "누구에게 팔렸나"를 책임지고, 판매의 최종 판정은 항상 DB가 합니다.

근거 코드: `src/main/kotlin/com/ticketrush/seat/application/hold/`, `SeatRepository.tryHold`/`markSold`, `payment/application/PaymentService.kt`, `Reservation.activeSeatId`.

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
| :--- | :--- | :--- | :--- |
| **Redis `SET NX PX` (선택, 기본)** | 명령 하나로 원자적, TTL이 곧 만료, DB 쓰기 없음, 측정에서 처리량이 가장 높음 | 선점 상태가 Redis에만 있어 Redis 장애 시 진행 중 선점 유실, 좌석 조회 시 Redis 조회 추가 | — |
| DB 조건부 UPDATE (비교 기준으로 구현) | 추가 인프라 없음, 선점 상태가 DB에 남음, 원자성은 UPDATE 한 문장 | 선점·해제마다 DB 쓰기, 만료 정리 스케줄러 필요, 좌석이 많을 때 DB 부하가 커짐 | 아래 측정에서 Redis보다 처리량이 낮고 DB 부하가 컸음 |
| Redisson 분산 락 + DB (기획서 원안) | 익숙한 패턴, 락 안에서 복잡한 로직 가능 | 락 획득 → DB 조회 → 저장 → 커밋 → 해제의 여러 단계. `@Transactional` 안에서 락을 풀면 **커밋 전에 락이 풀려** 다음 요청이 커밋 전 상태(AVAILABLE)를 읽는 함정이 있음. 락 대기 시간·임대 시간 튜닝 필요 | 좌석 하나를 잡는 일은 원자적 명령 하나로 충분해 락이 해결할 문제가 없음. 의존성도 추가하지 않음 |
| 비관적 락 (`SELECT ... FOR UPDATE`) | DB만으로 직렬화, 구현 단순 | 한 좌석에 몰리면 요청마다 DB 커넥션을 잡은 채 행 잠금을 기다려 **커넥션 풀(기본 10)이 대기열이 됨**, 다른 API까지 커넥션 부족 | 조건부 UPDATE가 같은 정합성을 잠금 대기 없이(문장 하나 동안만) 줌 |
| 낙관적 락 (`@Version`) | 충돌이 드문 경우 빠름 | 단일 인기 좌석에서는 거의 모든 요청이 충돌 → 재시도하면 **재시도 폭주**, 재시도하지 않으면 사실상 조건부 UPDATE와 같으면서 읽기 한 번이 더 듦 | 티켓 오픈은 "충돌이 드문" 상황의 정반대 |

## 측정 (k6, 로컬 Docker)

두 번씩 측정한 값의 범위입니다 (VU 200, 30초, 앱 `--cpus 4`, 실패율은 모든 실행에서 0%).

| 설정 | 지표 | Redis `SET NX PX` | DB 조건부 UPDATE |
| :--- | :--- | ---: | ---: |
| 좌석 100석 | 선점 요청/s | 3,167 ~ 3,317 | 1,418 ~ 1,734 |
| | 선점 p95 | 148 ~ 155ms | 254 ~ 300ms |
| | PostgreSQL CPU (측정 중 평균) | 33 ~ 42% | 76 ~ 95% |
| 좌석 1석 | 선점 요청/s | 2,433 ~ 4,232 | 2,041 ~ 2,357 |
| | 선점 p95 | 157 ~ 258ms | 279 ~ 301ms |
| | PostgreSQL CPU (측정 중 평균) | 23 ~ 39% | 65 ~ 70% |

DB 방식은 선점 요청 1건에 DB 트랜잭션이 약 2개, Redis 방식은 약 1개였습니다. 앱 CPU가 4코어 한도에 닿아 있어 절대값보다는 상대 비교로 봐야 합니다.

자세한 환경과 방법은 [부하 테스트](../load-test.md)에 있습니다. 정합성은 두 방식 모두 같습니다 (같은 좌석 동시 1,000건 → 성공 1, 충돌 999, 오류 0 —
[기록](../troubleshooting/seat-double-hold-under-concurrency.md)).

## 결과

- 기본값은 `redis`입니다. `SEAT_HOLD_STRATEGY=db`로 바꾸면 Redis 없이도(대기열은 여전히 Redis 필요) 같은 API가 동작합니다.
- Redis 전략에서 Redis 키가 유실되면 선점자는 좌석을 잃을 수 있지만, 이중 판매는 DB 안전망이 막습니다.
- 선점 요청마다 좌석과 콘서트 확인용 DB 조회가 1번 남아 있습니다 (Redis 전략에서도 DB 트랜잭션 대부분이 이 조회). 선점에 성공하면 판매 여부를 다시 읽느라 1번 더 읽습니다([ADR 0014](./0014-hold-id-per-hold.md)). 좌석 메타데이터 캐시가 다음 개선 후보입니다.
- 선점 수 제한(1인당 N석)은 [ADR 0012](./0012-per-user-hold-limit.md)에서 추가했습니다.

## 이후 변경 (4차 리뷰)

- 처음 구현은 1에서 `holderOf`로 선점자만 확인했습니다. 확인 직후 원래 TTL이 지나면 다른 사용자가 선점에 성공(200)하고, 이어서
  원래 선점자의 확정도 성공해 새 선점자는 "선점했는데 팔린" 상태가 됐습니다(이중 판매는 아님). `claimForConfirm`(확인 + 연장)으로 바꿨습니다.
  기록: [확정 도중 선점 만료](../troubleshooting/hold-expires-during-confirm.md).
