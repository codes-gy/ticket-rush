-- 결과를 모르는 결제의 PG 상태 확인 (docs/adr/0015). 이미 끝난 결제는 null로 남아 확인 대상이 되지 않는다.
alter table payments add column gateway_unknown_at timestamp(6);
alter table payments add column gateway_next_check_at timestamp(6);

-- 확인할 결제만 담는다.
create index idx_payments_gateway_next_check on payments (gateway_next_check_at) where gateway_next_check_at is not null;
