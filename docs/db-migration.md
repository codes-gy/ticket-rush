# 스키마 마이그레이션 (Flyway)

스키마는 `src/main/resources/db/migration`의 Flyway 파일만 바꿉니다. 애플리케이션이 뜰 때 밀린 마이그레이션을 먼저 적용하고,
Hibernate(`ddl-auto: validate`)가 엔티티와 테이블이 맞는지 확인합니다. 결정 배경은 [ADR 0010](./adr/0010-flyway-baseline-and-validate.md)에 있습니다.

## 새 DB

할 일이 없습니다. 빈 DB면 V1부터 차례로 적용됩니다.

## `ddl-auto: update`로 만든 기존 DB

이력 테이블이 없는 비어 있지 않은 DB에서는 기동이 실패합니다(`Found non-empty schema(s) "public" but no schema history table.`).
어떤 상태인지 모르는 DB를 자동으로 "적용됨"으로 표시하지 않으려고 일부러 막아 둔 것입니다.

로컬 개발용이고 데이터가 필요 없다면 볼륨을 지우고 새로 만드는 것이 가장 쉽습니다. 이 경우 그 DB의 데이터가 모두 사라집니다.

데이터를 살려야 하면 아래 순서로 옮깁니다.

1. 백업합니다 (`pg_dump`).
2. 마지막 `ddl-auto: update` 버전까지 한 번은 떠 있던 DB인지 확인합니다. 빠진 열이 있으면 뒤의 validate가 실패하며 열 이름을 알려줍니다.
3. 중복 행을 찾습니다. 0행이어야 합니다.

   ```sql
   -- 같은 자리가 두 번 등록된 좌석
   select concert_id, section, seat_row, number, array_agg(id order by id) as seat_ids
   from seats group by concert_id, section, seat_row, number having count(*) > 1;

   -- 한 좌석에 유효 예약이 둘 이상
   select active_seat_id, array_agg(id order by id) as reservation_ids
   from reservations where active_seat_id is not null group by active_seat_id having count(*) > 1;

   -- 한 예약에 결제가 둘 이상, 같은 멱등성 키의 결제가 둘 이상, 같은 이메일의 회원이 둘 이상
   select reservation_id, array_agg(id) from payments group by reservation_id having count(*) > 1;
   select user_id, idempotency_key, array_agg(id) from payments group by user_id, idempotency_key having count(*) > 1;
   select array_agg(id) from users group by email having count(*) > 1;
   ```

   enum 열에 지금 쓰지 않는 값이 있는지도 봅니다. 있으면 V2가 `... is violated by some row` 오류로 멈춥니다.

   ```sql
   select 'users.role' as col, role as value, count(*) from users where role not in ('USER', 'ADMIN') group by role
   union all select 'concerts.status', status, count(*) from concerts where status not in ('SCHEDULED', 'ON_SALE', 'SOLD_OUT', 'CLOSED') group by status
   union all select 'seats.grade', grade, count(*) from seats where grade not in ('VIP', 'R', 'S', 'A') group by grade
   union all select 'seats.status', status, count(*) from seats where status not in ('AVAILABLE', 'HELD', 'SOLD') group by status
   union all select 'reservations.status', status, count(*) from reservations where status not in ('PENDING', 'CONFIRMED', 'CANCELLED') group by status
   union all select 'payments.status', status, count(*) from payments where status not in ('PENDING', 'SUCCESS', 'FAILED') group by status;
   ```

4. 중복이 있으면 사람이 정리합니다. 마이그레이션은 행을 지우거나 고치지 않습니다. 중복 좌석은 어느 쪽에 예약과 결제가 붙었는지에 따라 답이 다르기 때문입니다.
   - 한쪽에만 예약이 있으면 예약이 없는 쪽을 지웁니다.
   - 양쪽에 확정 예약이 있으면 같은 자리가 두 번 팔린 것입니다. 환불이나 좌석 교체를 정한 뒤 한쪽 자리의 구역, 열, 번호를 실제 자리로 고칩니다.
5. 한 번만 baseline을 켜고 띄웁니다. 기존 스키마를 V1로 표시하고 V2부터 적용합니다.

   ```bash
   SPRING_FLYWAY_BASELINE_ON_MIGRATE=true ./gradlew bootRun
   ```

   V2는 빠진 유니크 제약을 추가하고 낡은 enum check 제약을 현재 enum 값으로 바꿉니다. 중복 행이 남아 있으면 어느 테이블의 어느 열인지 알리고
   멈춥니다. PostgreSQL은 DDL도 트랜잭션으로 묶이므로 V2의 변경은 모두 되돌아갑니다. 정리한 뒤 같은 명령으로 다시 띄우면 됩니다.
6. 확인합니다. `select version, description, success from flyway_schema_history order by installed_rank;`

V2의 제약 추가는 테이블을 잠그고 전체 행을 검사합니다. 트래픽이 없는 시간에 적용하세요.

## 스키마를 바꿀 때

- 새 파일 `V{다음 번호}__{설명}.sql`을 추가합니다. 병합된 파일은 고치지 않습니다(체크섬이 달라져 기동이 실패합니다).
- enum에 값을 추가하면 check 제약도 같은 마이그레이션에서 바꿉니다. `validate`는 열과 타입만 보고 check, 유니크 제약의 차이는 잡지 못합니다.
