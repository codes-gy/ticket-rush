# 결제 상태 enum에 값을 추가하자 기존 DB에서 UPDATE가 check 제약 위반으로 실패함

## 문제 (왜 중요했나)

결제 승인을 한 번만 하려고 `PaymentStatus`에 `APPROVING`을 추가하고 `UPDATE payments SET status='APPROVING' WHERE id=? AND status='PENDING'`으로
승인 권한을 잡도록 처음 구현했습니다. 새 DB에서는 문제가 없었지만, 이미 `payments` 테이블이 있던 DB(2차 테스트에서 만들어진 것)에서는 모든 승인이 실패했습니다.
운영 DB도 같은 상태라 배포하자마자 결제 승인이 전부 500이 됐을 것입니다.

## 분석

- 원인: Hibernate 6은 `@Enumerated(EnumType.STRING)` 컬럼에 `CHECK (status IN (...))` 제약을 만듭니다. `ddl-auto: update`는 기존 제약을 고치지 않습니다.
  실제 DB의 제약: `CHECK (status = ANY (ARRAY['PENDING','SUCCESS','FAILED']))` (`pg_constraint`에서 확인).
- 재현: `PaymentFlowTest`를 2차 테스트가 쓰던 Postgres 컨테이너에 대고 실행 → 12개 중 5개 실패,
  `ERROR: new row for relation "payments" violates check constraint "payments_status_check"`.
- 대안
  | 대안 | 장점 | 단점 |
  | :--- | :--- | :--- |
  | 제약을 지우는 SQL을 시작 시 실행 | enum 그대로 | 스키마를 코드에서 몰래 바꿈, 다른 enum에도 같은 문제 반복 |
  | Flyway 도입 | 근본 해결 | 이번 범위를 넘음(기존 스키마 기준선 작업 필요) |
  | **enum은 그대로 두고 `approval_started_at` 컬럼으로 "승인 중" 표시 (선택)** | 새 nullable 컬럼은 `ddl-auto: update`가 추가함. 시각이 남아 멈춘 승인도 정리 가능 | 상태가 enum + 컬럼 두 곳에 나뉨 |

## 조치

- `PaymentStatus`는 `PENDING, SUCCESS, FAILED`만 유지. `UPDATE payments SET approval_started_at=now WHERE id=? AND status='PENDING' AND approval_started_at IS NULL`이 1행일 때만 PG를 호출합니다.
- 승인을 시작하고 `payment.request-ttl`이 지나도록 끝나지 않은 결제는 정리 작업이 PG 취소 후 `APPROVAL_STUCK`으로 실패 처리합니다(시각 컬럼 덕분에 가능).
- phase4 PR(`improve/phase4`)에 포함.

## 결과

| 지표 | 수정 전 | 수정 후 |
| :--- | :--- | :--- |
| `PaymentFlowTest` (기존 `payments` 테이블이 있는 DB) | 10개 중 5개 실패 (check 제약 위반) | 12개 통과 (정리 작업 테스트 2개 추가) |
| 전체 테스트 | 46개 중 6개 실패 (나머지 1개는 테스트 설정 문제, ADR 0009) | 48개 통과 |

측정 방법: `gradle:8.10-jdk21` 컨테이너에서 `./gradlew test`, 2차부터 쓰던 스키마가 남은 `postgres:16-alpine` 컨테이너와 `redis:7-alpine`.

남은 위험: 앞으로 다른 enum에 값을 추가해도 같은 문제가 납니다. 지금은 Flyway를 쓰므로 enum 값을 추가할 때 같은 마이그레이션에서 check 제약도 바꿉니다([스키마 마이그레이션](../db-migration.md)).
