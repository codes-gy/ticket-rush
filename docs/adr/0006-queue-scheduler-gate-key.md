# 0006. 입장 스케줄러는 주기마다 Redis 게이트 키(SET NX PX)를 잡은 인스턴스 한 대만 실행한다

- 상태: 채택됨
- 날짜: 2026-12-05
- 번호 메모: 처음에는 0003이었지만, 열린 PR #4가 0001~0003을 먼저 쓰고 있어 0006으로 옮겼습니다 ([merge 계획](../MERGE_PLAN.md)). 열린 PR #4의 `0003-fixed-rate-admission-scheduler.md`("N대면 입장 속도 N배"를 알려진 한계로 둠)를 이 결정이 대체합니다.

## 맥락

[ADR 0005](./0005-per-concert-zset-queue-with-fixed-rate-scheduler.md)의 고정 주기 스케줄러는 단일 인스턴스를 전제로 했습니다.
앱을 N대 띄우면 각 인스턴스가 같은 주기로 `allowNextBatch()`를 실행해 입장 속도가 N배가 됩니다. 배치 처리 자체(꺼내기 + 토큰 발급)는
PR #2의 Lua 스크립트로 이미 원자적이라 "같은 사용자가 두 번 입장"하지는 않지만, "주기당 몇 명을 들여보낼지"라는 제어 목표가 깨집니다.

## 결정

- `allowNextBatch()` 시작 시 `SET queue:scheduler-gate <instanceId> NX PX <allow-interval-ms × 0.9>`를 시도하고, 성공한 인스턴스만 그 주기를 처리합니다.
- 키는 풀지 않고 TTL로 만료시킵니다. 처리가 빨리 끝나도 같은 주기 안에 다른 인스턴스가 다시 처리하지 못하게 하려는 것입니다.
- TTL을 주기의 90%로 둬서, 같은 인스턴스의 다음 실행(1주기 뒤)에는 이미 풀려 있게 합니다.

근거 코드: `src/main/kotlin/com/ticketrush/queue/application/QueueService.kt` (`tryAcquireSchedulerGate`), `QueueRedisKeys.SCHEDULER_GATE_KEY`.

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
| :--- | :--- | :--- | :--- |
| ShedLock (`@SchedulerLock`) | 검증된 라이브러리, DB/Redis 백엔드 선택 | 의존성 추가, 사실상 같은 "SET NX + lockAtLeastFor" | 키 하나로 충분해 라이브러리를 들일 이유가 약함 |
| Redisson 분산 락 (lock/unlock) | 재진입·워치독 | 처리 후 바로 unlock하면 같은 주기 안에 다른 인스턴스가 다시 처리 가능 | "주기당 1회"에는 unlock 없는 TTL 키가 더 정확함 |
| 리더 선출 (한 대만 스케줄러 활성) | 주기 정확 | 리더 장애 감지·재선출 구현 필요 | 규모에 비해 복잡 |
| 콘서트별로 Lua 안에서 속도 제한 | 콘서트별 정확한 속도 | 기존 테스트처럼 `allowNextBatch(concertId)`를 수동으로 여러 번 부르는 경로까지 막힘 | 스케줄러 경로만 막으면 충분 |
| **전역 게이트 키 SET NX PX (선택)** | Redis 명령 하나, 장애 시 TTL로 자동 해제 | 인스턴스 간 실행 시점이 주기의 10% 이내로 겹치면 한 주기가 약간 짧아질 수 있음 | — |

## 결과

- 인스턴스 수와 상관없이 입장 속도는 대략 "주기당 `allow-batch-size`명"으로 유지됩니다 (`QueueServiceTest` `서버가 여러 대여도 한 주기에는 한 대만 입장 처리를 한다`).
- 게이트는 전역이라, 한 인스턴스가 모든 콘서트 배치를 처리합니다. 콘서트가 아주 많아 한 주기 안에 끝나지 않으면 콘서트별 게이트로 나눠야 합니다.
- 실제 다중 인스턴스 배포에서의 입장 속도는 미측정입니다 (테스트는 같은 JVM 안의 서비스 인스턴스 두 개로 검증).
