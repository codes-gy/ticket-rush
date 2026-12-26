# 0010. 스키마는 Flyway로만 바꾸고 Hibernate는 validate만 한다. 기존 DB는 명시적으로 baseline을 켜야 옮겨진다

- 상태: 채택됨
- 날짜: 2026-12-26

## 맥락

`ddl-auto: update`는 두 번 문제를 냈습니다. 중복 행이 있는 테이블에는 유니크 제약을 조용히 건너뛰었고
([기록](../troubleshooting/seat-duplicate-registration.md)), enum 값을 추가해도 check 제약을 고치지 않아 기존 DB에서 저장이 실패했습니다
([기록](../troubleshooting/payment-status-check-constraint.md)). 이중 판매를 막는 마지막 장치가 유니크 제약이라, 제약이 있는지 모르는 채로 뜨면 안 됩니다.

## 결정

- V1은 `ddl-auto: update`가 빈 PostgreSQL 16에 만들던 스키마 그대로입니다. 제약 이름도 같습니다. 두 스키마의 `pg_dump` 결과를 비교해 차이가 없음을 확인했습니다.
- V2는 기존 DB를 V1과 같은 상태로 맞춥니다. 빠진 유니크 제약을 추가하고 enum check 제약을 다시 만듭니다. 중복 행이 있으면 지우지 않고 위치를 알리며 실패합니다.
- `baseline-on-migrate`는 기본값(false)을 유지합니다. 기존 DB는 운영자가 확인한 뒤 한 번만 켭니다. 절차는 [스키마 마이그레이션](../db-migration.md)에 있습니다.
- `ddl-auto`는 `validate`입니다.

## 검토한 대안

| 대안 | 고르지 않은 이유 |
| :--- | :--- |
| `baseline-on-migrate`를 항상 켬 | 다른 용도의 DB에 잘못 연결해도 그대로 테이블을 만들기 시작함 |
| V2에서 중복 좌석을 자동 삭제 | 어느 행에 예약과 결제가 붙었는지에 따라 답이 달라 자동으로 고를 수 없음 |
| Liquibase | SQL 파일만으로 충분하고 여러 DB를 지원할 필요가 없음 |

## 결과

- `FlywayMigrationTest`가 빈 DB의 마이그레이션과 validate, 기존 DB의 제약 보정, 중복 좌석이 있을 때 행을 남기고 멈추는 것을 확인합니다.
- `validate`는 check와 유니크 제약의 차이를 잡지 못합니다. 제약은 마이그레이션 파일이 유일한 근거입니다.
