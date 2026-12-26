-- 선점마다 고유 값 (docs/adr/0014). 기존 선점과 결제는 null로 두고, null끼리만 같은 선점으로 본다.
alter table seats add column hold_id varchar(36);
alter table payments add column hold_id varchar(36);

-- 결제 승인이 진행 중인 동안 사용자의 해제를 막는 기한. DB 선점 전략에서만 쓴다.
alter table seats add column hold_confirming_until timestamp(6);
