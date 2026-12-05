# 좌석 일괄 등록을 두 번 호출하면 같은 좌석이 두 행으로 생기던 문제

## 문제 (왜 중요했나)

이 프로젝트의 목표는 "같은 좌석의 중복 판매 방지"입니다. 그런데 좌석 테이블에 (콘서트, 구역, 열, 번호) 유니크 제약이 없어,
관리자가 일괄 등록을 두 번 호출하면(재시도, 더블 클릭) 같은 좌석이 서로 다른 ID로 두 행 생겼습니다. 좌석 선점 동시성 제어는
좌석 ID 단위로 동작하므로, 같은 좌석이 ID 두 개를 가지면 두 사람이 각각 다른 ID로 같은 자리를 살 수 있습니다.

## 분석

- 원인: `src/main/kotlin/com/ticketrush/seat/domain/Seat.kt:19-31`에 유니크 제약이 없고, `SeatService.createBulk`
  (`SeatService.kt:17-29`)가 중복 확인 없이 `saveAll`.
- 재현: 같은 본문으로 `POST /api/admin/concerts/{id}/seats` 두 번 → 둘 다 201, 좌석 2행.
- 대안: (a) 서비스에서 먼저 조회 후 저장 — 동시 요청에는 뚫림, (b) DB 유니크 제약 — 동시 요청까지 막힘. (b)를 고르고,
  위반은 409로 응답합니다.

## 조치

- `Seat`에 `uk_seats_position (concert_id, section, seat_row, number)` 유니크 제약.
- `GlobalExceptionHandler`에 `DataIntegrityViolationException` → 409 ([동시 회원가입 500](./signup-race-returns-500.md)과 같은 핸들러).
- 커밋: `fix: 좌석 (콘서트, 구역, 열, 번호)에 유니크 제약을 걸어 중복 등록을 막음` (이 PR)
- 주의: `ddl-auto: update`는 이미 중복 행이 있는 테이블에는 제약 추가를 **조용히 건너뜁니다**. 실제로 이 작업 중 수정 전 테스트가
  남긴 중복 행 때문에 제약이 생기지 않아 테스트가 계속 실패했고, 스키마를 비운 뒤에야 통과했습니다. 운영 DB에 적용할 때는
  중복을 먼저 정리하고 제약이 생겼는지(`\d seats`) 확인해야 합니다.

## 결과

| 지표 | 수정 전 | 수정 후 |
| :--- | :--- | :--- |
| 같은 좌석 두 번 등록 시 두 번째 응답 | 201 (테스트 실패: `expected 409 but was 201`) | 409 |
| 남은 좌석 행 수 | 2 | 1 |

측정 방법: `./gradlew test --tests '*SeatDuplicateRegistrationTest'` (Docker PostgreSQL 16, MockMvc).
