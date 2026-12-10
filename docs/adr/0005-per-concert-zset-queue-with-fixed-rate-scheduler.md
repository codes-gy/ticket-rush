# 0005. 대기열은 콘서트별 ZSET으로 나누고, 고정 주기 스케줄러가 대기열이 있는 콘서트만 돌며 입장시킨다

- 상태: 채택됨
- 날짜: 2026-09-25 (2단계 대기열 모듈 커밋 `58005eb`)
- 번호 메모: 처음에는 0002였지만, 열린 PR #4가 0001~0003을 먼저 쓰고 있어 0005로 옮겼습니다 ([merge 계획](../MERGE_PLAN.md)).

## 맥락

원본 `waiting-api`는 전역 대기열 하나만 처리했습니다. ticket-rush는 콘서트마다 대기열이 따로 있어야 하고,
입장 허용(대기열 상위 N명에게 토큰 발급)을 누가 언제 할지 정해야 했습니다. 콘서트 수가 늘어나도
스케줄러가 대기열이 없는 콘서트까지 매번 확인하지 않아야 합니다.

## 결정

- 콘서트마다 ZSET `queue:{concertId}:wait`(member = userId, score = 등록 시각 ms)을 둡니다. 등록은 `ZADD NX`(`addIfAbsent`)라 다시 호출해도 순번이 바뀌지 않습니다.
- 대기열이 한 번이라도 생긴 콘서트 ID를 Set `queue:active-concerts`에 모읍니다.
- `@Scheduled(fixedRateString = "${queue.allow-interval-ms:3000}")`인 `QueueService.allowNextBatch()`가 이 Set을 돌며 콘서트마다 `ZPOPMIN`으로 상위 `queue.allow-batch-size`(기본 5)명을 꺼내 입장 토큰을 발급합니다.

근거 코드: `src/main/kotlin/com/ticketrush/queue/application/QueueService.kt`, `QueueProperties.kt`, `src/main/resources/application.yml`의 `queue.*`, `TicketRushApplication.kt`의 `@EnableScheduling`.

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
| :--- | :--- | :--- | :--- |
| 전역 대기열 하나 (원본 그대로) | 구현이 가장 단순 | 콘서트별 순번·입장 제어 불가 | 콘서트별 티켓 오픈이라는 요구와 맞지 않음 |
| 모든 콘서트를 DB에서 조회해 매번 스캔 | 별도 Redis 키가 필요 없음 | 콘서트 수만큼 매 주기 Redis/DB 호출 | 대기열 없는 콘서트까지 확인하는 낭비 |
| `KEYS`/`SCAN`으로 `queue:*:wait` 탐색 | 추적용 Set이 필요 없음 | `KEYS`는 Redis를 막고, `SCAN`도 키가 많으면 느림 | 활성 콘서트만 담은 Set이 더 싸고 예측 가능함 |
| 요청 시점에 입장 판단(스케줄러 없음) | 지연 없이 바로 판단 | 입장 속도를 일정하게 조절하기 어려움 | 좌석 화면으로 들어가는 속도를 주기·배치 크기로 제어하려고 스케줄러를 둠 |
| **콘서트별 ZSET + 활성 콘서트 Set + 고정 주기 스케줄러 (선택)** | 콘서트별 순번, 입장 속도를 설정값으로 조절 | 활성 Set이 정리되지 않음, 앱 인스턴스가 여러 개면 스케줄러도 여러 번 돎 | — |

## 결과

- 입장 속도는 `allow-batch-size / allow-interval-ms`(기본 5명 / 3초)로 정해집니다. 실제 처리량은 미측정입니다.
- 현재 `main`에서는 `queue:active-concerts`에서 콘서트 ID를 빼는 코드가 없어, 대기열이 빈 콘서트도 계속 순회합니다.
- `ZPOPMIN`과 토큰 저장이 별도 명령이라, 그 사이 장애가 나면 꺼낸 사용자가 대기열과 허용 상태 양쪽에서 사라질 수 있습니다.
- 앱 인스턴스를 여러 개 띄우면 각 인스턴스의 스케줄러가 모두 돌아 실제 입장 속도가 인스턴스 수만큼 늘어납니다. 현재는 단일 인스턴스를 전제로 합니다.

### 이후 변경 (2026-12-05, 2차 고도화)

- 위 세 가지 한계 중 "active-concerts가 정리되지 않음"과 "ZPOPMIN과 토큰 저장이 별도 명령"은 PR #2의 Lua 스크립트(`QueueRedisScripts`)로 해결됐습니다 ([기록](../troubleshooting/queue-state-transitions-not-atomic.md)).
- "인스턴스마다 스케줄러가 돎"은 [ADR 0006](./0006-queue-scheduler-gate-key.md)의 게이트 키로 해결했습니다.
- `register`는 이제 티켓 오픈 시각 전이거나 매진/종료된 콘서트면 403으로 막습니다 ([기록](../troubleshooting/queue-open-before-ticket-open.md)).
