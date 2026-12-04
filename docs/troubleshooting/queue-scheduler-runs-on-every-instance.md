# 서버를 여러 대 띄우면 입장 스케줄러가 대수만큼 돌아 입장 속도가 N배가 되던 문제

## 문제 (왜 중요했나)

대기열의 목적은 좌석 선택 화면으로 들어가는 속도를 `queue.allow-batch-size / queue.allow-interval-ms`(기본 5명 / 3초)로
묶어 두는 것입니다. 그런데 `QueueService.allowNextBatch()`는 `@Scheduled`로 모든 인스턴스에서 똑같이 돌고, 인스턴스 사이에
조율이 없었습니다. 서버를 N대 띄우면 주기마다 N배치가 입장해, 트래픽이 몰릴 때 서버를 늘릴수록 오히려 좌석 API 앞의 문이
더 넓어집니다.

## 분석

- 원인: `src/main/kotlin/com/ticketrush/queue/application/QueueService.kt`의 `allowNextBatch()`(병합 전 기준 :61-83)가
  분산 락이나 리더 선출 없이 인스턴스마다 실행됩니다.
- 함께 지적된 "ZPOPMIN 후 토큰 SET 사이에 서버가 죽으면 사용자가 사라짐"은 PR #2의 `QueueRedisScripts.ALLOW_BATCH`
  (꺼내기와 토큰 저장을 Lua 하나로 묶음)를 이 브랜치에 병합해 해결됐습니다 ([대기열 상태 전이 비원자성](./queue-state-transitions-not-atomic.md)).
- 재현 방법: 같은 Redis에 붙은 `QueueService` 두 개를 만들고 6명을 등록한 뒤 두 인스턴스에서 `allowNextBatch()`를 한 번씩
  호출 → 배치 크기 2인데 4명이 입장 (`QueueServiceTest`의 `서버가 여러 대여도 한 주기에는 한 대만 입장 처리를 한다`).
- 대안 비교와 선택: [ADR 0003](../adr/0003-queue-scheduler-gate-key.md). 주기마다 Redis 게이트 키를 `SET NX PX`로
  잡은 인스턴스만 처리합니다.

## 조치

- `QueueService.allowNextBatch()` 앞에 `tryAcquireSchedulerGate()`를 두었습니다. `queue:scheduler-gate` 키를
  `SET NX PX (allow-interval-ms의 90%)`로 잡은 인스턴스만 그 주기를 처리합니다. 서버가 처리 중에 죽어도 TTL이 지나면 풀립니다.
- `QueueProperties.allowIntervalMs`를 추가해 `queue.allow-interval-ms` 값을 게이트 TTL에도 씁니다.
- 커밋: `fix: 여러 인스턴스에서 입장 스케줄러가 중복 실행돼 입장 속도가 N배가 되던 문제 수정` (이 PR)

## 결과

| 지표 | 수정 전 | 수정 후 |
| :--- | :--- | :--- |
| 인스턴스 2개가 같은 주기에 실행했을 때 입장 인원 (배치 크기 2, 대기 6명) | 4명 (테스트 실패: `expected 2 but was 4`) | 2명 (테스트 통과) |

측정 방법: `./gradlew test --tests '*QueueServiceTest'` (Docker Redis 7, DB 15 사용).
수정 전 값은 테스트를 먼저 추가하고 수정 없이 실행해 실패를 확인한 결과입니다.
