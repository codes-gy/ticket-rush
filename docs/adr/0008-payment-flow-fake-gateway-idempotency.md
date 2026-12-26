# 0008. 결제는 "요청 → 승인" 두 단계로 나누고, PG는 인터페이스 뒤의 가짜 어댑터로 대신하며, 멱등성은 DB 유니크와 조건부 UPDATE로 보장한다

- 상태: 채택됨
- 날짜: 2026-12-05

## 맥락

2차까지는 `POST /api/reservations`가 선점자이기만 하면 결제 없이 바로 예약을 확정했습니다(`PLANNING.md` 4.4 결제 단계 미구현).
결제 단계를 넣으면서 다음 요구를 맞춰야 했습니다.

1. 흐름: 선점 → 결제 요청 → 결제 승인 → 예약 확정. 실제 PG는 호출하지 않고 나중에 갈아 끼울 수 있어야 함
2. 결제 실패·타임아웃이면 선점을 풀어 다른 사용자가 살 수 있게 함
3. 결제 금액 검증 (클라이언트가 보낸 금액을 믿지 않음)
4. 멱등성: 네트워크 재시도·중복 클릭으로 결제가 두 번 생기거나 PG 승인이 두 번 일어나지 않음

## 결정

- **API 두 개**
  - `POST /api/payments` (`Idempotency-Key` 헤더 필수, body `{seatId, amount, method}`): 선점자 확인, `amount == seats.price` 확인(다르면 400),
    예약(PENDING, `active_seat_id` 비움) + 결제(PENDING) 생성.
  - `POST /api/payments/{id}/approve`: PG 승인 → 성공하면 좌석 `SOLD` + 예약 `CONFIRMED`(`active_seat_id` 채움) + 결제 `SUCCESS`를 한 트랜잭션으로 처리하고, 커밋 후 선점을 해제.
  - 결제 없이 확정하던 `POST /api/reservations`는 지웠습니다.
- **PG 경계**: `PaymentGateway` 인터페이스(`supports`, `approve`, `cancel`, [ADR 0015](./0015-check-unknown-payment-result.md)에서 추가한 `lookup`). 구현은 `FakePaymentGateway` 하나(`payment.gateway=fake`)이고,
  결제 수단 값으로 승인(`FAKE_APPROVE`)·거절(`FAKE_DECLINE`)·지연 응답(`FAKE_TIMEOUT`)을 흉내 냅니다. 외부 네트워크 호출은 없습니다.
- **멱등성 (세 겹)**
  1. 결제 요청: `payments (user_id, idempotency_key)` 유니크. 같은 키로 다시 오면 기존 결제를 돌려주고, 내용(좌석·금액·수단)이 다르면 409.
     동시에 같은 키로 들어오면 늦은 쪽은 유니크 위반을 잡아 먼저 저장된 결제를 돌려줍니다.
  2. 결제 승인: `UPDATE payments SET approval_started_at=now WHERE id=? AND status='PENDING' AND approval_started_at IS NULL`이 1행일 때만 PG를 부릅니다.
     동시 요청 중 나머지는 처리 중이면 409, 끝났으면 처음 결과(SUCCESS/FAILED)를 그대로 받습니다.
     처음에는 상태 enum에 `APPROVING`을 추가했는데, Hibernate 6이 만든 `payments_status_check`(PENDING·SUCCESS·FAILED만 허용)가 `ddl-auto: update`로는
     갱신되지 않아 기존 DB에서 UPDATE가 실패했습니다(테스트 5건 실패로 확인). 그래서 enum은 그대로 두고 시각 컬럼으로 바꿨습니다.
  3. PG 호출: 결제마다 고정된 PG 멱등성 키(`ticketrush-payment-{id}`)를 보냅니다. 실제 PG 연동 시 PG 측 중복 승인 방지에 씁니다.
- **선점 보장**: 승인 직전에 `claimForConfirm`(4차 리뷰에서 추가, [ADR 0007](./0007-seat-hold-redis-set-nx.md))으로 선점 확인 + `seat-hold.confirm-window`(30초) 연장을 한 번에 합니다.
  결제를 만든 선점과 지금 선점이 같은지 비교하고, 승인 중에는 사용자의 해제를 막습니다([ADR 0014](./0014-hold-id-per-hold.md)).
  선점이 없으면 PG를 부르지 않고 `HOLD_EXPIRED`로 실패합니다. PG 타임아웃(`payment.gateway-timeout`, 5초)은 confirm-window보다 짧게 둡니다.
- **실패와 타임아웃 보상**: 결제 `FAILED` + 사유 코드, 예약 `CANCELLED`, 선점 해제. "PG는 승인했을 수도 있는" 경우(타임아웃, 오류, 승인 금액 불일치, 승인 후 좌석 확정 실패)는 실패를 저장하고 좌석을 푼 뒤 PG `cancel`을 부르고,
  PG에 승인이 남지 않았는지 주기적으로 확인합니다([ADR 0015](./0015-check-unknown-payment-result.md)). 처음에는 `cancel`을 먼저, 시간 제한 없이, 한 번만 불렀습니다.
  PG 호출은 가상 스레드에서 돌리고 `Future.get(timeout)`으로 기다려, PG가 늦어도 요청 스레드는 승인에 최대 5초, 뒤따르는 취소에 최대 5초만 묶입니다.
  타임아웃은 기다리기를 그만두는 것이고, PG 호출을 하던 가상 스레드는 응답이 올 때까지 계속 돕니다. 그래서 PG 승인이 우리 취소보다 늦게 끝날 수 있습니다.
- **버려진 결제 요청**: 예약은 확정 때만 `active_seat_id`를 채워서 PENDING 결제가 좌석을 막지 않습니다. `payment.request-ttl`(10분)이 지난 PENDING은 주기 작업이 `EXPIRED`로 정리합니다.
  승인을 시작했는데 request-ttl이 지나도록 끝나지 않은 결제(승인 도중 서버 종료 등)는 PG 취소 후 `APPROVAL_STUCK`으로 정리합니다.

근거 코드: `payment/application/PaymentService.kt`, `payment/application/gateway/`, `payment/domain/Payment.kt`, `PaymentRepository.markApprovalStarted`.

## 검토한 대안

| 대안 | 장점 | 단점 | 고르지 않은 이유 |
| :--- | :--- | :--- | :--- |
| **요청·승인 두 단계 + DB 유니크/조건부 UPDATE (선택)** | 실제 PG 흐름(주문 생성 → 승인)과 같음. 멱등성을 DB 제약이 보장해 인스턴스가 여러 대여도 맞음 | API가 두 개라 클라이언트가 한 번 더 호출 | — |
| 한 번에 결제+확정하는 API 하나 | 클라이언트가 단순 | 재시도 시 "이미 승인됐는지" 알 기준(결제 ID)이 없어 멱등성 키 의존이 커짐. 실제 PG 연동 때 다시 나눠야 함 | 나중에 갈아 끼우기 어려움 |
| 멱등성 키를 Redis `SET NX`로 저장 | 빠름 | 결제 레코드(DB)와 키(Redis)가 따로 있어 둘 사이 실패 시 어긋남. TTL 이후 재시도 구분 불가 | 결제는 DB가 원장이라 같은 곳에서 보장 |
| `@Transactional` 안에서 PG 호출 | 코드 단순 | PG 응답을 기다리는 동안 DB 커넥션·행 잠금을 잡고 있음. 타임아웃 시 롤백해도 PG 승인은 남음 | 커넥션 풀 고갈, 보상 불가 |
| 타임아웃 시 결과 조회 후 판단 | 승인된 결제를 살릴 수 있음 | 조회도 타임아웃날 수 있고, 그동안 좌석을 계속 잡아 두어야 함 | "실패로 끝내고 취소"로 단순화. 조회는 승인을 살리는 데가 아니라 취소를 확인하는 데 씀([ADR 0015](./0015-check-unknown-payment-result.md)) |

## 결과

- 확인한 동작(`PaymentFlowTest`, 실제 PostgreSQL/Redis): 성공 흐름, 금액 불일치 400, 비선점자 403, 같은 키 재요청·동시 20건 → 결제 1건,
  동시 승인 10건 → PG 승인 호출 1번, 거절 → 선점 해제 후 다른 사용자 선점 가능, 타임아웃(300ms) → 1초 안에 실패 + PG 취소 1번 + 선점 해제,
  선점 만료 → PG 호출 0번, 남의 결제 승인 403, 버려진 요청 → EXPIRED, 끝나지 않은 승인 → APPROVAL_STUCK.
- 한계
  - 실제 PG가 없어 승인과 취소 API의 실패 모드(취소 실패, 부분 취소, 웹훅)는 다루지 않았습니다. 승인 실패를 되돌리는 취소는 [ADR 0015](./0015-check-unknown-payment-result.md)의 확인 작업이 이어서 재시도합니다. 확정된 예약의 취소와 환불 재시도는 [ADR 0011](./0011-reservation-cancel-refund-before-resale.md)에 있습니다.
  - 승인 도중 서버가 죽으면 request-ttl(10분)이 지날 때까지 그 결제는 "처리 중"(409)이고, 그 뒤 정리 작업이 PG 취소 후 실패 처리합니다. 그 사이 PG가 승인했는지는 확인 작업이 조회합니다.
  - 가짜 PG의 멱등 기록은 메모리에 있어 재시작하면 사라집니다.
