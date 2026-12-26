# 0009. 관측성은 Actuator + Micrometer Prometheus 지표와 JSON 한 줄 로그로 하고, 업무 지표는 선점·결제·대기열 세 가지로 시작한다

- 상태: 채택됨
- 날짜: 2026-12-05

## 맥락

선점 충돌이 얼마나 나는지, 대기열이 얼마나 쌓였는지, 결제가 어떤 이유로 실패하는지를 운영 중에 볼 수단이 없었습니다.
로그는 사람이 읽는 한 줄 텍스트라 수집기에서 필드로 검색하기 어려웠고, `show-sql: true`가 SQL을 로거를 거치지 않고 stdout에 바로 찍었습니다.

## 결정

- **Actuator**: `health`, `info`, `prometheus`만 웹으로 노출합니다(`management.endpoints.web.exposure.include`). `env`·`beans`·`heapdump` 같은 엔드포인트는 열지 않습니다.
  Spring Security에서 `/actuator/health/**`, `/actuator/prometheus`만 인증 없이 허용합니다. 운영에서는 `MANAGEMENT_SERVER_PORT`로 actuator를 내부 전용 포트로 분리하기를 권장합니다.
- **업무 지표 (Micrometer → Prometheus)**
  | 지표 | 종류 | 태그 | 위치 |
  | :--- | :--- | :--- | :--- |
  | `ticketrush_seat_hold_total` | counter | `result`=success, conflict, sold, limit, `strategy`=redis·db | `SeatHoldService.hold` |
  | `ticketrush_queue_waiting` | gauge | `concertId` (대기열이 있는 콘서트만) | `QueueMetrics` (5초마다 ZCARD) |
  | `ticketrush_queue_active_concerts` | gauge | — | `QueueMetrics` |
  | `ticketrush_payment_total` | counter | `result`=success·declined·pg_timeout·pg_error·hold_expired·amount_mismatch·already_sold·expired·approval_stuck | `PaymentService` |
  | `ticketrush_payment_gateway_check_total` | counter | `result`=cancelled, waiting, settled, error | `PaymentGatewayCheckService` ([ADR 0015](./0015-check-unknown-payment-result.md)) |
  | `ticketrush_payment_unsettled` | gauge | 없음 | 위와 같음. 확인 중인 결제 수 |
  | `ticketrush_payment_unsettled_oldest_seconds` | gauge | 없음 | 위와 같음. 가장 오래된 확인 대상의 경과 시간 |
  - 결과 태그 값은 0건이어도 보이도록 시작할 때 미리 등록합니다.
  - 대기열 게이지는 스크레이프마다 Redis를 부르지 않도록 주기적으로 읽어 둔 값을 내보냅니다. 읽기만 하므로 인스턴스마다 돌아도 됩니다.
- **JSON 로그**: `logstash-logback-encoder`의 `LogstashEncoder`로 콘솔에 JSON 한 줄씩 씁니다(`logback-spring.xml`). 결제 이벤트는
  `kv("event", ...)`, `paymentId`, `userId`, `seatId`, `reason`을 필드로 남깁니다. 사람이 읽는 형식은 `plainlog` 프로필로 켭니다.
  `show-sql` 기본값을 false(`JPA_SHOW_SQL`로 켬)로 바꿨습니다.

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
| :--- | :--- | :--- | :--- |
| **Micrometer + Prometheus (선택)** | Spring Boot 기본 지원, 태그 기반 | 별도 Prometheus 서버 필요 | — |
| 로그에서 지표 추출 | 코드 변경 적음 | 집계 지연, 로그 형식에 묶임 | 카운터·게이지가 더 정확하고 싸다 |
| Spring Boot 3.4 내장 구조화 로그 | 의존성 추가 없음 | 지금 버전은 3.3.4라 없음, 업그레이드는 범위 밖 | 3.4 이상으로 올리면 교체 후보 |
| 대기열 길이를 스크레이프 때마다 조회 | 항상 최신 | 스크레이프 수 × 콘서트 수만큼 Redis 호출 | 5초 지연은 대기열 관찰에 충분 |

## 결과

- 확인(`ObservabilityTest`): 선점 성공·충돌 카운터가 1씩 증가, 대기열 2명 → 게이지 2, `/actuator/health`·`/actuator/prometheus` 인증 없이 200이고 세 지표 이름이 보임,
  `/actuator/env`는 열리지 않음, 콘솔 encoder가 `LogstashEncoder`이고 출력이 `message`·`level` 필드를 가진 JSON임.
- `@SpringBootTest`는 기본으로 지표 내보내기를 꺼서, 지표 엔드포인트 테스트에는 `@AutoConfigureObservability`가 필요했습니다(처음엔 404).
- 한계: 대시보드·알림 규칙, 분산 추적(trace id), 요청 단위 MDC는 아직 없습니다. Prometheus 서버 구성도 이 저장소에 없습니다.
