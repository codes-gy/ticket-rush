# 0004. 입장 허용 상태는 별도 Set 없이 입장 토큰 키의 TTL로만 판단한다

- 상태: 채택됨
- 날짜: 2026-09-25 (2단계 대기열 모듈 커밋 `58005eb`)
- 번호 메모: 처음에는 0001이었지만, 열린 PR #4가 0001~0003을 먼저 쓰고 있어 0004로 옮겼습니다. PR #4의 `0001-entry-token-ttl-is-admission-state.md`와 같은 결정을 더 자세히 적은 기록입니다 ([merge 계획](../MERGE_PLAN.md)).

## 맥락

대기열 설계는 이전 프로젝트 `waiting-api`(Redis ZSET 기반)에서 가져왔습니다. 원본은 "입장 허용" 여부를
별도의 Redis Set(`ALLOW_KEY`) 멤버십으로 판단했습니다. Redis Set의 멤버는 개별 TTL을 가질 수 없기 때문에,
입장 토큰이 만료된 뒤에도 사용자가 Set에 남아 영원히 `ALLOWED` 상태로 보이는 문제가 있었습니다.
ticket-rush에서는 허용된 사용자가 정해진 시간(기본 5분) 안에만 좌석 선택 화면에 머물 수 있어야 합니다.

## 결정

- 허용 Set을 두지 않습니다.
- 스케줄러가 대기열에서 꺼낸 사용자마다 UUID 입장 토큰을 만들고, 두 키를 같은 TTL(`queue.entry-token-ttl-minutes`, 기본 5분)로 저장합니다.
  - `queue:{concertId}:user-token:{userId}` → 토큰 (사용자 → 토큰)
  - `queue:entry-token:{token}` → `"{concertId}:{userId}"` (토큰 → 사용자, 좌석 선점 API에서 쓸 예정)
- `getStatus`/`register`는 `user-token` 키가 있으면 `ALLOWED`, 없으면 ZSET 순번을 봅니다. 키가 만료되면 허용 상태도 함께 사라집니다.

근거 코드: `src/main/kotlin/com/ticketrush/queue/infrastructure/QueueRedisKeys.kt`, `src/main/kotlin/com/ticketrush/queue/application/QueueService.kt` (`issueEntryToken`, `getStatus`, `register`).

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
| :--- | :--- | :--- | :--- |
| 원본처럼 허용 Set 유지 | 허용 인원 수를 `SCARD`로 바로 셀 수 있음 | 멤버별 TTL이 없어 만료된 사용자가 계속 허용 상태로 남음 | 만료 처리를 위해 별도 정리 작업이 필요해짐 |
| 허용 Set + 주기적 정리 스케줄러 | 허용 인원 집계 유지 | 정리 주기만큼 만료가 늦게 반영되고, 정리 로직이 하나 더 생김 | 토큰 TTL 하나로 같은 효과를 낼 수 있음 |
| 허용 ZSET(score = 만료 시각) | 만료 시각 기준 범위 삭제 가능 | 조회 때마다 만료 여부를 계산하거나 정리해야 함 | 단순한 키 TTL보다 복잡함 |
| **사용자별 토큰 키 TTL (선택)** | Redis가 만료를 처리, 별도 정리 불필요 | 현재 허용 인원 수를 한 번에 셀 수 없음, 허용 기간을 늘리려면 TTL 설정을 바꿔야 함 | — |

## 결과

- 허용 상태를 정리하는 별도 작업이 필요 없습니다.
- 토큰 키와 역방향 키를 함께 쓰고 함께 지워야 합니다. 현재 `main`의 `leave`는 `user-token` 키만 지우고 역방향 키(`queue:entry-token:{token}`)는 지우지 않아, 이탈 후에도 TTL 동안 역방향 키가 남습니다. 아직 이 키를 읽는 API가 없어 영향은 없지만, 좌석 선점 단계에서 토큰 검증에 쓰기 전에 함께 지우도록 고쳐야 합니다.
- 만료 동작에 대한 자동 테스트는 아직 없습니다.

### 이후 변경 (2026-12-05, 2차 고도화)

- `leave`가 역방향 키까지 지우도록 PR #2에서 고쳐졌고, 이 브랜치에 병합했습니다 (`QueueRedisScripts.LEAVE`, 테스트 `입장 허용 상태에서 이탈하면 토큰과 역방향 키가 모두 삭제된다`).
- 좌석 선점 API가 역방향 키로 입장 토큰을 검증합니다 (`QueueService.verifyEntryToken`, 헤더 `X-Entry-Token`).
