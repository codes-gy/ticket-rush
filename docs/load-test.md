# 좌석 선점 부하 테스트 (k6): Redis `SET NX PX` vs DB 조건부 UPDATE

> 한 PC의 Docker Desktop에서 앱·PostgreSQL·Redis·k6를 함께 돌린 결과입니다. 운영 환경 수치가 아니라 **두 방식의 상대 비교**용입니다.

## 결론

- 두 방식 모두 측정 중 실패(200/409가 아닌 응답) **0%**, 정합성 차이는 없습니다.
- 좌석 100석에 경쟁이 분산된 경우 Redis가 **선점 처리량 약 2배**(3,167~3,317 vs 1,418~1,734 req/s), **p95 약 절반**(148~155 vs 254~300ms)이었습니다.
- 좌석 1석에 몰린 경우에도 Redis가 같거나 높았고(2,433~4,232 vs 2,041~2,357 req/s), p95가 낮았습니다(157~258 vs 279~301ms).
- PostgreSQL CPU는 DB 방식이 65~95%, Redis 방식이 23~42%였습니다. DB 방식은 선점 요청 1건에 DB 트랜잭션이 약 2개, Redis 방식은 약 1개(좌석→콘서트 확인 조회)였습니다.
- 그래서 기본 전략을 Redis로 정했습니다 ([ADR 0004](./adr/0004-seat-hold-redis-set-nx.md)).

## 환경

| 항목 | 값 |
| :--- | :--- |
| 호스트 | Windows 11 Pro, AMD Ryzen 5 7600 (6코어 12스레드), RAM 64GB |
| Docker | Docker Desktop (Engine 29.8.0), Docker VM에 12 CPU 할당 |
| 앱 | `gradle:8.10-jdk21` 컨테이너에서 `java -jar` (bootJar), `--cpus 4 --memory 2g`, `SPRING_JPA_SHOW_SQL=false`, Hikari 기본(풀 10) |
| DB / Redis | `postgres:16-alpine`, `redis:7-alpine` 컨테이너 (자원 제한 없음) |
| 부하 도구 | `grafana/k6:1.0.0` 컨테이너, 앱과 같은 Docker 네트워크 |
| 대기열 설정 | 측정 준비를 빨리 끝내려고 `--queue.allow-batch-size=1000 --queue.allow-interval-ms=500` |

## 시나리오 (`load-test/seat-hold.js`)

1. setup: 관리자 로그인 → 콘서트(오픈 3초 뒤)와 좌석 N석 생성 → 사용자 200명 가입·로그인 → 오픈 후 대기열 등록 → 입장 토큰 수령
2. 측정 30초: VU 200개가 각자 자기 사용자로, N석 중 무작위 한 좌석에 `POST /api/seats/{id}/hold` (`X-Entry-Token` 포함)
   - 200이면 바로 `DELETE /api/seats/{id}/hold`로 해제 → 좌석이 계속 순환해 측정 내내 경쟁이 유지됨
   - 409(이미 선점됨)는 정상 응답, 그 밖은 실패로 집계
3. 좌석 수 N = 1 (한 좌석에 전원 경쟁), 100 (경쟁 분산) × 전략 2개 × 2회

지표:
- 선점 요청/s = 선점 요청 수 ÷ 30초 (k6의 `/s`는 setup 시간까지 나눠서 쓰지 않음)
- p95/avg = `hold` 요청의 `http_req_duration`
- CPU = `docker stats` 1초 간격 샘플 중 앱 CPU가 100% 이상인(=측정 중인) 묶음의 평균. 앱 400% = 4코어 포화
- PG 트랜잭션·갱신 행 = 실행 전후 `pg_stat_database`의 `xact_commit+xact_rollback`, `tup_updated` 차이 (setup의 가입·로그인 포함)

## 결과

| 라운드 | 전략 | 좌석 수 | 선점 요청/s | 성공 | 409 | 실패율 | 선점 p95 (ms) | 선점 avg (ms) | 앱 CPU avg | PG CPU avg | Redis CPU avg | PG 트랜잭션 | PG 갱신 행 |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| round1 | db | 1 | 2,357 | 260 | 70,440 | 0.00% | 279.2 | 83.9 | 356% | 65% | 6% | 135,788 | 519 |
| round1 | db | 100 | 1,734 | 21,246 | 30,772 | 0.00% | 253.7 | 82.1 | 387% | 76% | 6% | 140,237 | 40,448 |
| round1 | redis | 1 | 2,433 | 355 | 72,646 | 0.00% | 257.7 | 81.2 | 344% | 23% | 15% | 71,269 | 0 |
| round1 | redis | 100 | 3,317 | 42,007 | 57,516 | 0.00% | 147.9 | 42.7 | 366% | 33% | 17% | 136,868 | 20 |
| round2 | db | 1 | 2,041 | 238 | 60,990 | 0.00% | 300.9 | 97.0 | 379% | 70% | 6% | 118,964 | 480 |
| round2 | db | 100 | 1,418 | 17,454 | 25,074 | 0.00% | 300.4 | 100.6 | 404% | 95% | 6% | 115,950 | 33,560 |
| round2 | redis | 1 | 4,232 | 666 | 126,304 | 0.00% | 157.2 | 47.0 | 376% | 39% | 16% | 122,831 | 20 |
| round2 | redis | 100 | 3,167 | 39,893 | 55,107 | 0.00% | 155.3 | 44.5 | 384% | 42% | 16% | 131,056 | 20 |

- 라운드 순서: round1 = redis 1석 → db 1석 → redis 100석 → db 100석, round2 = db 1석 → redis 100석 → db 100석 → redis 1석.
  실행마다 앱 컨테이너를 새로 띄워 JIT 워밍업 없이 측정했습니다.
- 같은 설정에서도 편차가 큽니다 (redis 1석: 2,433 vs 4,232 req/s). 한 PC에서 k6와 앱이 CPU를 나눠 쓰고, 앱 CPU가 4코어 한도(약 350~400%)에
  닿아 있어 **병목은 대부분 앱(인증 필터·JSON·로깅)** 쪽입니다. 그래도 4개 비교 모두에서 Redis가 처리량·p95·PG CPU 면에서 앞섰습니다.
- 좌석 1석에서는 거의 모든 요청이 409라 두 방식의 차이가 "실패를 얼마나 싸게 판정하나"로 좁혀집니다. DB 방식은 실패해도 UPDATE(0행) +
  재조회를 하고, Redis 방식은 Redis 명령 하나로 끝납니다.
- PG 갱신 행: DB 방식은 성공한 선점·해제마다 1행씩(100석 기준 3만~4만 행), Redis 방식은 0에 가깝습니다(20행은 setup 등 다른 쓰기).

## 정합성 확인

부하 테스트 중에는 선점 직후 해제하므로 "중복 판매"는 통합 테스트로 확인했습니다. 같은 좌석 동시 1,000건 → 두 방식 모두 성공 1, 충돌 999,
오류 0 ([기록](./troubleshooting/seat-double-hold-under-concurrency.md)).

## 재현 방법

```bash
docker network create tr-net
docker run -d --name tr-pg --network tr-net -e POSTGRES_DB=ticket_rush -e POSTGRES_USER=ticket_rush -e POSTGRES_PASSWORD=ticket_rush postgres:16-alpine
docker run -d --name tr-redis --network tr-net redis:7-alpine
./gradlew bootJar
NET=tr-net PG=tr-pg REDIS=tr-redis APP=tr-app load-test/run.sh redis 100   # <redis|db> <좌석 수> [사용자=200] [시간=30s]
python load-test/summarize.py   # load-test/results/round*/ 를 표로 정리 (결과를 round 폴더로 옮긴 뒤)
```

원본 결과(k6 요약 JSON, 출력, CPU 샘플)는 `load-test/results/round1`, `round2`에 있습니다.

## 측정하지 않은 것

- 여러 앱 인스턴스, 별도 머신의 k6, 운영 수준 DB 설정
- 1,000 VU 이상, 대기열 진입 API 부하(`PLANNING.md` 8장의 p99 500ms 목표)
- 예약 확정(`POST /api/reservations`) 부하
