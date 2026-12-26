-- ddl-auto=update로 만든 기존 DB는 유니크 제약이 조용히 빠졌거나(중복 행이 있던 경우) enum check 제약이 낡았을 수 있다.
-- V1로 만든 새 DB에서는 결과가 달라지지 않는다. 데이터는 지우거나 고치지 않는다.
-- 중복 행이 있으면 어느 테이블의 어느 열인지 알리고 전체를 되돌린다. 정리 방법은 docs/db-migration.md 참고.

do $$
declare
    target     record;
    duplicates bigint;
    problems   text := '';
begin
    for target in
        select *
        from (values ('users', 'uk6dotkott2kjsp8vw4d0m25fb7', array ['email']),
                     ('seats', 'uk_seats_position', array ['concert_id', 'section', 'seat_row', 'number']),
                     ('reservations', 'ukgi8mid9hipo5uggcodlilnkga', array ['active_seat_id']),
                     ('payments', 'uke7qdxh4fch1yfisduker8j6w2', array ['reservation_id']),
                     ('payments', 'uk_payments_user_idempotency', array ['user_id', 'idempotency_key'])
             ) as t(table_name, constraint_name, column_names)
    loop
        -- 이름이 달라도 같은 열의 유니크 제약이 있으면 그대로 둔다.
        continue when exists (
            select 1
            from pg_constraint c
            where c.conrelid = to_regclass(target.table_name)
              and c.contype = 'u'
              and (select array_agg(a.attname::text order by a.attname::text)
                   from pg_attribute a
                   where a.attrelid = c.conrelid and a.attnum = any (c.conkey))
                = (select array_agg(n order by n) from unnest(target.column_names) as n)
        );

        execute format(
            'select count(*) from (select 1 from %I where (%s) is not null group by %s having count(*) > 1) d',
            target.table_name, array_to_string(target.column_names, ', '), array_to_string(target.column_names, ', ')
        ) into duplicates;

        if duplicates > 0 then
            problems := problems || format(E'\n- %s (%s): 중복 묶음 %s개',
                target.table_name, array_to_string(target.column_names, ', '), duplicates);
        else
            execute format('alter table %I add constraint %I unique (%s)',
                target.table_name, target.constraint_name, array_to_string(target.column_names, ', '));
        end if;
    end loop;

    if problems <> '' then
        raise exception '중복 행이 있어 유니크 제약을 추가할 수 없습니다. docs/db-migration.md를 보고 정리한 뒤 다시 실행하세요.%', problems;
    end if;
end
$$;

alter table users drop constraint if exists users_role_check;
alter table users add constraint users_role_check check (role in ('USER', 'ADMIN'));

alter table concerts drop constraint if exists concerts_status_check;
alter table concerts add constraint concerts_status_check check (status in ('SCHEDULED', 'ON_SALE', 'SOLD_OUT', 'CLOSED'));

alter table seats drop constraint if exists seats_grade_check;
alter table seats add constraint seats_grade_check check (grade in ('VIP', 'R', 'S', 'A'));

alter table seats drop constraint if exists seats_status_check;
alter table seats add constraint seats_status_check check (status in ('AVAILABLE', 'HELD', 'SOLD'));

alter table reservations drop constraint if exists reservations_status_check;
alter table reservations add constraint reservations_status_check check (status in ('PENDING', 'CONFIRMED', 'CANCELLED'));

alter table payments drop constraint if exists payments_status_check;
alter table payments add constraint payments_status_check check (status in ('PENDING', 'SUCCESS', 'FAILED'));
