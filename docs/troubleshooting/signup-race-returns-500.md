# 같은 이메일로 동시에 회원가입하면 409가 아니라 500이 나가던 문제

## 문제 (왜 중요했나)

티켓 오픈 직전에는 가입 요청도 몰립니다. 같은 이메일로 거의 동시에 가입하면 한 건만 성공하고 나머지는 "이미 가입된 이메일(409)"을
받아야 하는데 500이 나가, 클라이언트가 재시도해야 할지 판단할 수 없고 서버 오류 지표도 오염됩니다.

## 분석

- 원인: `src/main/kotlin/com/ticketrush/user/application/AuthService.kt:24-33`이 `existsByEmail` 확인 후 저장합니다.
  확인과 저장 사이(BCrypt 해시 계산 포함)에 다른 요청이 끼어들면 둘 다 확인을 통과하고, 늦은 쪽이 `users.email` 유니크 제약에 걸립니다.
  이 `DataIntegrityViolationException`을 처리하는 핸들러가 `GlobalExceptionHandler.kt:11-31`에 없었습니다.
- 재현: 같은 이메일 가입 20건을 `CountDownLatch`로 동시에 시작 → `ServletException: ... DataIntegrityViolationException:
  duplicate key value violates unique constraint` (MockMvc에서 처리되지 않은 예외 = 실제 서버에서는 500).
- 선택: DB 유니크 제약을 최종 판단 기준으로 두고, 위반을 전역 핸들러에서 409로 바꿉니다. 확인 쿼리는 일반적인 경우의 친절한
  메시지를 위해 그대로 둡니다.

## 조치

- `GlobalExceptionHandler.handleDataIntegrityViolation` → 409 `"이미 존재하는 데이터와 충돌합니다."`
- 커밋: `fix: 동시 회원가입 시 DB 유니크 위반이 500으로 나가던 문제를 409로 처리` (이 PR)

## 결과

| 지표 | 수정 전 | 수정 후 |
| :--- | :--- | :--- |
| 같은 이메일 동시 가입 20건 | 처리되지 않은 예외 발생 (테스트 실패) | 201 1건, 409 19건 (테스트 통과) |

측정 방법: `./gradlew test --tests '*ConcurrentSignUpTest'` (Docker PostgreSQL 16, MockMvc).
한계: 이 핸들러는 NOT NULL 위반 같은 다른 무결성 오류도 409로 바꿉니다. 현재는 요청 검증(`@Valid`)이 먼저 막아 주지만,
제약별로 메시지를 나누는 것은 다음 과제로 남깁니다.
