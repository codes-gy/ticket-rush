# 티켓 오픈 시각 전에도 대기열에 줄을 서고 입장 토큰을 받을 수 있던 문제

## 문제 (왜 중요했나)

`Concert.ticketOpenAt` 주석은 "이 값을 기준으로 진입 허용 여부를 판단한다"고 했고 `PLANNING.md` 4.2도 "티켓 오픈 시각
이전/이후를 구분해 대기열 진입 여부 결정"이라고 적었지만, 실제 `register`는 콘서트가 있는지만 확인했습니다. 오픈 전에 미리
줄을 선 사용자가 스케줄러에 의해 입장 토큰까지 받아, 오픈 순간 공정하게 순번을 매긴다는 전제가 깨집니다. 매진·종료된
콘서트에도 줄을 설 수 있었습니다.

## 분석

- 원인: `src/main/kotlin/com/ticketrush/queue/application/QueueService.kt` `register`(병합 전 :24-34)가 `concertService.getConcertOrThrow`의
  결과를 쓰지 않았습니다. `Concert.kt:29`의 `ticketOpenAt`, `status`를 읽는 코드가 없었습니다.
- 재현: 오픈 시각이 1시간 뒤인 콘서트로 `register` 호출 → 예외 없이 ZSET에 등록됨.
- 선택: 판단 규칙을 엔티티(`Concert.isQueueOpen(now)`)에 두고, 서비스에서 막히면 403을 돌려줍니다. 오픈 전 요청은 "아직 권한이
  없는" 요청이라 404/409보다 403이 맞다고 봤습니다.

## 조치

- `Concert.isQueueOpen(now)`: `now >= ticketOpenAt` 이고 `status`가 `SOLD_OUT`, `CLOSED`가 아닐 때만 true.
- `QueueService.register`에서 false면 `ForbiddenException`(신규, `GlobalExceptionHandler`에서 403).
- 커밋: `fix: 티켓 오픈 시각 전·매진/종료 콘서트는 대기열에 등록하지 못하게 막음` (이 PR)

## 결과

| 지표 | 수정 전 | 수정 후 |
| :--- | :--- | :--- |
| 오픈 1시간 전 콘서트에 등록 | 등록됨 (테스트 실패) | 403, Redis에 대기열 키 없음 (테스트 통과) |
| `SOLD_OUT`/`CLOSED` 콘서트에 등록 | 등록됨 (테스트 실패) | 403 (테스트 통과) |

측정 방법: `./gradlew test --tests '*QueueServiceTest'` — `티켓 오픈 시각 전에는 대기열에 등록할 수 없다`,
`매진되었거나 종료된 콘서트에는 대기열에 등록할 수 없다`.
