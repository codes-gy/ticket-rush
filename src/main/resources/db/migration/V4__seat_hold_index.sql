-- DB 선점 전략: 한 사용자의 선점 수 세기와 만료된 선점 찾기 (docs/adr/0012). 선점 중인 행만 담는다.
create index idx_seats_held on seats (held_by_user_id, concert_id) where status = 'HELD';
