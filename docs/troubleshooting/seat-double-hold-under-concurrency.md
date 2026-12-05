# 같은 좌석에 동시 요청이 몰릴 때 한 명만 선점되게 하기 (좌석 선점 기능 신규 구현)

## 문제 (왜 중요했나)

이 프로젝트의 핵심 요구는 "같은 좌석에 동시에 여러 명이 요청해도 단 한 명만 성공"(`PLANNING.md` 4.3, 8장)입니다.
1차 고도화 시점에는 `Seat`에 `HELD` 상태와 `@Version` 컬럼만 있고 선점 API가 없어, 중복 판매 방지를 전혀 검증할 수 없었습니다.

## 분석

- 위험: "좌석 조회 → AVAILABLE이면 HELD로 저장" 같은 확인 후 쓰기(check-then-act)는 두 요청이 같은 AVAILABLE을 읽고 둘 다 쓰는
  경쟁 조건을 만듭니다.
- 비교한 방식 (자세한 비교와 수치는 [ADR 0007](../adr/0007-seat-hold-redis-set-nx.md)):
  - Redis `SET NX PX` — 원자적 명령 하나로 선점, TTL이 곧 만료 (선택, 기본값)
  - DB 조건부 `UPDATE ... WHERE status='AVAILABLE' OR 만료` — 바뀐 행 수로 판정 (비교 기준으로 함께 구현)
  - Redisson 분산 락, 비관적 락(`SELECT FOR UPDATE`), 낙관적 락(`@Version`) — 검토 후 구현하지 않음
- 선점과 결제 확정 사이의 정합성: Redis 선점 상태와 DB 판매 상태가 어긋나도 이중 판매가 나지 않도록, 확정 시 `SOLD` 조건부 UPDATE와
  `reservations.active_seat_id` 유니크 제약을 최종 안전망으로 둡니다.

## 조치

- `POST /api/seats/{seatId}/hold` (헤더 `X-Entry-Token` 필수), `DELETE /api/seats/{seatId}/hold`, `POST /api/reservations`
- `SeatHoldStrategy` 확장 지점과 `RedisSeatHoldStrategy`(기본) / `DbSeatHoldStrategy`, `seat-hold.strategy`로 전환
- 대기열 입장 토큰 검증 `QueueService.verifyEntryToken` — 역방향 키 값이 `"{concertId}:{userId}"`와 같아야 함
- 선점 만료: Redis는 키 TTL, DB는 선점 시 만료 조건 + 10초 주기 정리 스케줄러
- 커밋: `feat: 좌석 선점(Seat Hold) API와 두 가지 동시성 전략(Redis SET NX / DB 조건부 UPDATE)` (이 PR)

## 결과

같은 좌석에 서로 다른 사용자 1,000명이 동시에 선점 요청 (각자 유효한 입장 토큰 보유):

| 지표 | 수정 전 | Redis `SET NX PX` | DB 조건부 UPDATE |
| :--- | :--- | :--- | :--- |
| 성공 | 선점 API 없음 | 1 | 1 |
| 충돌(409) | — | 999 | 999 |
| 그 밖의 오류 | — | 0 | 0 |
| 저장소에 남은 선점자 | — | 성공 응답을 받은 1명 | 성공 응답을 받은 1명 |
| 1,000건 처리 시간 (같은 JVM, 스레드 200개) | — | 176ms / 138ms | 1,111ms / 1,714ms |

처리 시간은 두 번 실행한 값입니다(`./gradlew test` 두 번). 테스트 JVM과 컨테이너가 한 PC에서 함께 돌아 편차가 큽니다. 처리량 비교는
[부하 테스트](../load-test.md)를 기준으로 봐 주세요.

그 밖의 시나리오(두 전략 모두 통과): 입장 토큰 없음/남의 토큰/다른 콘서트 토큰 → 403, 같은 사용자 재선점은 멱등, 300ms TTL 만료 후
다른 사용자 선점 가능, 본인만 해제, 선점자만 예약 확정, 확정 후 재선점 409, 선점 상태와 DB가 어긋난 상황에서 두 번째 유효 예약은
유니크 제약으로 막힘(트랜잭션 롤백으로 좌석도 SOLD가 되지 않음).

측정 방법: `./gradlew test --tests '*SeatHoldTest'` — `SeatHoldScenarioTest`를 `RedisSeatHoldTest`(`seat-hold.strategy=redis`)와
`DbSeatHoldTest`(`seat-hold.strategy=db`)가 각각 실행. `ExecutorService`(스레드 200) + `CountDownLatch`로 1,000건을 동시에 출발시킴.
환경: Docker PostgreSQL 16 / Redis 7, 테스트 JVM은 `gradle:8.10-jdk21` 컨테이너 (AMD Ryzen 5 7600 6코어/12스레드, Docker Desktop).
