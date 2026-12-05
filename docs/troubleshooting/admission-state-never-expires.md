# 입장 토큰이 만료돼도 "입장 허용" 상태가 영원히 남던 문제

## 문제 (왜 중요했나)

대기열 설계를 가져온 원본 `waiting-api`는 입장 허용 여부를 Redis Set 멤버십으로 판단했습니다. Set 멤버는
개별 TTL을 가질 수 없어서, 입장 토큰이 만료된 뒤에도 사용자가 계속 `ALLOWED`로 보였습니다.
티켓팅에서는 허용된 사용자가 정해진 시간(기본 5분) 안에만 좌석을 고를 수 있어야 하므로, 허용 상태가
끝나지 않으면 대기열로 입장 속도를 조절하는 의미가 없어집니다.

## 분석

- 원인: 원본의 허용 판단 기준이 "Set에 들어 있는가"였고, 만료되는 것은 토큰 키뿐이라 두 상태가 어긋났습니다.
  (원본 코드는 이 저장소에 없습니다. 원인 설명은 `src/main/kotlin/com/ticketrush/queue/infrastructure/QueueRedisKeys.kt` 상단 KDoc에 남아 있습니다.)
- 재현 방법(원본 설계 기준): 사용자를 허용 Set에 넣고 토큰 키에 짧은 TTL을 건 뒤, TTL이 지나 토큰이 사라진 후에도 `SISMEMBER`가 참인지 확인.
- 대안 비교: 허용 Set 유지 + 정리 스케줄러 / 만료 시각을 score로 둔 ZSET / 토큰 키 TTL 하나로 판단. 자세한 비교는 [ADR 0004](../adr/0004-entry-token-ttl-as-admission-state.md).
- 선택: 토큰 키 TTL 하나로 판단 (Redis가 만료를 처리하고 정리 작업이 필요 없음).

## 조치

- 허용 Set 없이 `queue:{concertId}:user-token:{userId}` 키(TTL 5분)의 존재 여부로만 `ALLOWED`를 판단하도록 대기열을 이식했습니다 (커밋 `58005eb`, `QueueService.getStatus`, `QueueService.register`).
- 이 내용을 ADR로 정리했습니다 (이 PR).

## 결과

| 지표 | 수정 전 (원본 설계) | 수정 후 |
| :--- | :--- | :--- |
| 토큰 만료 후 상태 | 계속 `ALLOWED` (설계상) | 미측정 — 자동 테스트 없음 |
| 허용 상태 정리 작업 | 필요 | 필요 없음 (설계상) |

측정 방법(아직 하지 않음): `queue.entry-token-ttl-minutes`를 짧게 두거나 테스트에서 토큰 키 TTL을 줄인 뒤,
`allowNextBatch()` 실행 → `getStatus`가 `ALLOWED`인지 확인 → TTL 경과 후 `NOT_IN_QUEUE`로 바뀌는지 확인하는
Redis 통합 테스트를 추가해 결과를 이 표에 채웁니다.
