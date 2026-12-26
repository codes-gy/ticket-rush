-- 예약 취소와 환불 (docs/adr/0011)

alter table reservations drop constraint reservations_status_check;
alter table reservations add constraint reservations_status_check
    check (status in ('PENDING', 'CONFIRMED', 'CANCELLING', 'CANCELLED'));

alter table payments drop constraint payments_status_check;
alter table payments add constraint payments_status_check check (status in ('PENDING', 'SUCCESS', 'FAILED', 'REFUNDED'));

-- 환불(PG 취소)을 시작한 시각. 진행 중인 시도가 하나만 있도록 조건부 UPDATE로 잡는다.
alter table payments add column refund_started_at timestamp(6);
alter table payments add column refunded_at timestamp(6);

-- 내 예약 목록, 그리고 1인당 선점 수를 셀 때 확정한 좌석 조회
create index idx_reservations_user_concert on reservations (user_id, concert_id);
