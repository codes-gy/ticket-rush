# 예약 확정 도중 선점이 만료되면 다른 사용자가 선점에 성공한 뒤 좌석을 잃음

## 문제 (왜 중요했나)

`ReservationService.confirm`은 선점자 확인(`holderOf`)과 DB 확정(`SOLD` 조건부 UPDATE + 예약 INSERT)을 따로 했습니다.
확인 직후 원래 선점 TTL이 지나면 다른 사용자가 같은 좌석을 선점해 200을 받고, 곧이어 원래 선점자의 확정도 성공합니다.
이중 판매는 아니지만(DB가 막음), 새 선점자는 "선점 성공" 응답을 받고도 결제 단계에서 409를 받습니다. DB 전략에서는 새 선점 정보가 `SOLD`로 덮어써집니다.

## 분석

- 원인: `reservation/application/ReservationService.kt`의 확인(`seatHoldService.holderOf(target) != userId`)과 `seatRepository.markSold(seatId)`(`status <> 'SOLD'`만 확인) 사이에 선점 보장이 없음.
- 재현: `SeatHoldScenarioTest`의 `확정 도중에 선점이 만료되어 다른 사용자가 선점하는 일은 없다`. 선점 TTL을 500ms로 잡고, 트랜잭션 시작 전에 800ms를 기다린 뒤 다른 사용자가 선점을 시도합니다.
  수정 전에는 두 전략(redis, db) 모두 실패했습니다(다른 사용자의 선점이 성공하고 원래 선점자의 확정도 성공).
- 대안
  | 대안 | 장점 | 단점 |
  | :--- | :--- | :--- |
  | 확정 트랜잭션 안에서 선점자 재확인 | 변경 적음 | Redis 전략에서는 여전히 확인과 커밋 사이에 틈이 남음 |
  | **확인과 연장을 한 번에 (선택)** | 두 전략 모두 원자적. 확정이 끝날 때까지 다른 사용자가 선점할 수 없음 | 확정이 confirm-window(기본 30초)보다 오래 걸리면 다시 틈이 생김(이때도 이중 판매는 DB가 막음) |

## 조치

- `SeatHoldStrategy.claimForConfirm(concertId, seatId, userId, window)` 추가.
  - Redis: `GET == userId`면 `PTTL < window`일 때만 `PEXPIRE` (Lua 한 번).
  - DB: `UPDATE seats SET hold_expires_at=:until WHERE id=? AND status='HELD' AND held_by_user_id=? AND hold_expires_at > now AND hold_expires_at < :until`, 0행이면 같은 트랜잭션에서 다시 읽어 판단.
- `ReservationService.confirm`은 `holderOf` 대신 `claimForConfirm`을 씁니다. 설정 `seat-hold.confirm-window`(기본 30s).
- PR #6 브랜치(`improve/phase2`)에 4차 리뷰 수정 커밋으로 추가.

## 결과

| 지표 | 수정 전 | 수정 후 |
| :--- | :--- | :--- |
| 위 재현 테스트 (redis / db) | 실패 / 실패 (`확정 중 다른 사용자의 선점 성공` — 다른 사용자 선점 결과가 null이 아님) | 통과 / 통과 |
| 전체 테스트 | 27개 통과 | 29개 통과 |

측정 방법: `gradle:8.10-jdk21` 컨테이너에서 `./gradlew test` (Docker `postgres:16-alpine`, `redis:7-alpine`).
