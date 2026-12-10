# merge 계획

열린 PR이 서로 겹쳐 있어서 merge 순서와 충돌 해결 방법을 정리했습니다. 2026-12-05에 로컬 임시 브랜치(push 안 함)에서
아래 순서대로 실제로 merge해 보고 확인한 결과입니다.

## 대상 PR

| PR | 브랜치 → base | 내용 |
| :--- | :--- | :--- |
| #2 | `fix/advancement-2026-11` → `main` | KDoc 컴파일 오류 수정, Gradle Wrapper, 대기열 Lua 원자화, `QueueServiceTest` |
| #4 | `docs/agent-domain-docs` → `fix/advancement-2026-11` | GLOSSARY.md, CLAUDE.md, ADR 0001~0003 (#2 위에 쌓임) |
| #3 | `chore/dependabot` → `main` | `.github/dependabot.yml` (gradle, github-actions) |
| #5 | `improve/high-findings-docs` → `main` | Wrapper·CI 전환, README·ADR·문제 해결 기록, CI 트리거 수정 |
| #6 | `improve/phase2` → `improve/high-findings-docs` | 좌석 선점·예약 확정, 대기열 2차 개선, 부하 테스트 (#2를 이미 merge해 포함) |
| phase4 | `improve/phase4` → `improve/phase2` | 결제 단계, 관측성, Dependabot·CodeQL (#6 위에 쌓임) |

## 권장 순서

1. **#2** — `main`에 충돌 없음. `main`의 컴파일 오류가 여기서 풀립니다.
2. **#4** — base가 #2 브랜치라, #2 merge 후 GitHub가 base를 `main`으로 바꿔 줍니다. 충돌 없음.
3. **#3** — 충돌 없음.
4. **#5** — 아래 두 파일 충돌.
5. **#6** — #5 merge 후 base가 `main`으로 바뀝니다. README만 충돌.
6. **phase4** — #6 다음.

## 예상 충돌과 해결법 (실제 시험 merge 결과)

| 단계 | 충돌 파일 | 원인 | 해결 |
| :--- | :--- | :--- | :--- |
| #5 | `.github/workflows/ci.yaml` | #2는 `Upload test reports` 단계를 추가했고, #5는 `pull_request`의 `branches: [main]`을 지웠음 | 양쪽 다 살립니다: #2 쪽 파일에서 `pull_request:` 아래 `branches: [main]` 한 줄만 지웁니다 |
| #5 | `README.md` | #2와 #5가 README를 각각 고쳤음 | #5 쪽(템플릿 순서로 재구성한 README)을 씁니다. #2의 README 변경(테스트 실행 안내)은 #5·#6 README에 이미 들어 있습니다 |
| #6 | `README.md` | #6 브랜치는 #2를 merge하면서 README 충돌을 자기 쪽으로 해결했기 때문에, #5에서 고른 결과와 다시 부딪힘 | #6 쪽을 씁니다 (가장 최신 README) |

- 위처럼 해결한 최종 결과는 `improve/phase2` 브랜치와 비교해 #3·#4가 추가한 파일(`.github/dependabot.yml`, `CLAUDE.md`, `GLOSSARY.md`, `docs/adr/0001~0003`)만 다르고, 코드는 같았습니다.
- #5에 넣은 KDoc 컴파일 오류 수정은 #2의 `5aa3838`을 그대로 cherry-pick한 것이라 충돌하지 않습니다.
- phase4의 `.github/dependabot.yml`은 #3과 같은 내용으로 맞춰 두었습니다. 내용이 같으면 add/add도 충돌하지 않습니다. #3을 닫고 phase4 것만 써도 됩니다.

## 미리 정리한 것 (우리 PR 쪽)

- **ADR 번호**: #4가 `docs/adr/0001~0003`을 쓰고 있어 우리 ADR을 0004부터로 옮겼습니다.
  0001→0004(입장 토큰 TTL), 0002→0005(콘서트별 ZSET), 0003→0006(스케줄러 게이트), 0004→0007(좌석 선점). 4차 ADR은 0008부터입니다.
  - #4의 0001과 우리 0004는 같은 결정입니다(우리 쪽이 대안 비교까지 적음). 둘 다 두어도 내용이 어긋나지 않습니다.
  - #4의 0003("단일 인스턴스 전제, N대면 입장 속도 N배")은 우리 0006(Redis 게이트 키)이 해결했습니다. #4 merge 후 0003의 상태를 "0006으로 대체됨"으로 바꾸는 후속 커밋이 필요합니다(#4 브랜치는 건드리지 않았습니다).
- **CI 트리거**: `pull_request`의 base 브랜치 제한을 지워 쌓인 PR에서도 CI가 돕니다. 배포 job은 없습니다.
- #4의 `CLAUDE.md`에 "CI는 main 대상 PR·push에서만 돈다", "Seat.version은 3단계 비교용, Redisson 없음", "Reservation·Payment는 엔티티만" 같은 문장이 있습니다. #6 이후에는 맞지 않으니 #4 merge 뒤 갱신이 필요합니다.

## 배포 전 설정

- `JWT_SECRET`: 반드시 환경변수로 설정 (`application.yml` 기본값은 로컬 전용).
- `SPRING_DATASOURCE_*`, `SPRING_DATA_REDIS_*`: 운영 DB·Redis 주소.
- `SEAT_HOLD_STRATEGY`: 기본 `redis`. `db`로 바꿀 수 있음.
- Redis는 단일 인스턴스(또는 Sentinel) 전제입니다. Lua 스크립트가 ARGV 접두사로 키를 만들기 때문에 Redis Cluster에서는 동작하지 않습니다.
- 스키마: `ddl-auto: update`라 새 유니크 제약(`uk_seats_position`, `reservations.active_seat_id`)은 기존 데이터에 중복이 있으면 조용히 추가되지 않습니다. 배포 전에 중복 행이 없는지 확인하고, 제약이 실제로 생겼는지 `\d seats`, `\d reservations`로 확인하세요.
- 저장소 설정: Dependabot·CodeQL은 phase4 PR에 있습니다. secret scanning 등 GitHub 설정 결과는 phase4 PR 본문을 참고하세요.

### phase4 이후 추가 설정

- `payments` 테이블에 NOT NULL 컬럼(`user_id`, `seat_id`, `idempotency_key`)이 추가됩니다. 지금까지 결제 기능이 없어 테이블이 비어 있어야 정상이고,
  행이 있으면 `ddl-auto: update`가 컬럼 추가에 실패합니다. 배포 전에 `SELECT count(*) FROM payments`를 확인하세요.
- `payments_status_check` 제약은 PENDING·SUCCESS·FAILED만 허용합니다. phase4는 enum 값을 늘리지 않아 그대로 동작합니다([기록](./troubleshooting/payment-status-check-constraint.md)).
- `MANAGEMENT_SERVER_PORT`: actuator를 내부 전용 포트로 분리하세요. 같은 포트면 `/actuator/prometheus`가 인증 없이 외부에 열립니다.
- Prometheus가 `/actuator/prometheus`를 수집하도록 설정하세요(이 저장소에는 Prometheus 설정이 없습니다).
- 로그는 기본이 JSON입니다. 로컬에서 사람이 읽으려면 `SPRING_PROFILES_ACTIVE=plainlog`를 쓰세요.
- `payment.gateway`는 `fake`뿐입니다. 실제 PG 연동 전에는 운영에서 결제가 실제로 일어나지 않습니다.

