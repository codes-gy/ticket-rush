package com.ticketrush.payment.domain

import com.ticketrush.common.BaseTimeEntity
import com.ticketrush.reservation.domain.Reservation
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.OneToOne
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.math.BigDecimal
import java.time.LocalDateTime

/**
 * 결제 한 건. 상태 전이: PENDING -> SUCCESS | FAILED, SUCCESS -> REFUNDED(예약 취소).
 * 승인 시작은 상태값이 아니라 [approvalStartedAt]을 조건부 UPDATE(`approval_started_at IS NULL`일 때만)로 채워 표시한다.
 * 그래서 승인 요청이 동시에 여러 번 와도 PG는 한 번만 호출된다. 상태 enum에 값을 늘리지 않은 이유: Hibernate 6이 만든
 * `payments_status_check` 제약은 ddl-auto=update로 갱신되지 않아, 기존 DB에서 새 값 저장이 실패했다(4차에서 실제로 겪음).
 * (user_id, idempotency_key) 유니크로 같은 결제 요청을 재시도해도 결제가 두 개 생기지 않는다. docs/adr/0008 참고.
 */
@Entity
@Table(
    name = "payments",
    uniqueConstraints = [
        UniqueConstraint(name = "uk_payments_user_idempotency", columnNames = ["user_id", "idempotency_key"]),
    ],
)
class Payment(
    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "reservation_id", nullable = false, unique = true)
    val reservation: Reservation,

    @Column(nullable = false)
    val amount: BigDecimal,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: PaymentStatus = PaymentStatus.PENDING,

    /** 결제 수단. 지금은 가짜 PG가 해석하는 값(FAKE_APPROVE / FAKE_DECLINE / FAKE_TIMEOUT)만 있다. */
    @Column(nullable = false)
    var method: String = "FAKE_APPROVE",

    @Column(name = "user_id", nullable = false)
    val userId: Long,

    @Column(name = "seat_id", nullable = false)
    val seatId: Long,

    /** 클라이언트가 보낸 Idempotency-Key 헤더. 같은 사용자 안에서 유일하다. */
    @Column(name = "idempotency_key", nullable = false, length = 100)
    val idempotencyKey: String,

    /** 이 결제를 만든 선점의 고유 값. 승인과 해제는 이 선점에만 한다. 이 컬럼이 생기기 전의 결제는 null이다 (docs/adr/0014). */
    @Column(name = "hold_id", length = 36)
    val holdId: String?,
) : BaseTimeEntity() {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    /** PG가 승인 시 돌려준 거래 번호. */
    @Column(name = "pg_transaction_id")
    var pgTransactionId: String? = null

    /** 승인(PG 호출)을 시작한 시각. null이면 아직 승인 전. PENDING인데 값이 있으면 승인 처리 중이다. */
    @Column(name = "approval_started_at")
    var approvalStartedAt: LocalDateTime? = null

    /** 실패 사유 코드 (DECLINED:..., PG_TIMEOUT, HOLD_EXPIRED, AMOUNT_MISMATCH, PG_ERROR, ALREADY_SOLD, EXPIRED). */
    @Column(name = "failure_reason")
    var failureReason: String? = null

    /** 환불(PG 취소)을 시작한 시각. SUCCESS인데 값이 있으면 환불을 처리 중이다. PG가 실패를 알리면 다시 null이 된다. */
    @Column(name = "refund_started_at")
    var refundStartedAt: LocalDateTime? = null

    @Column(name = "refunded_at")
    var refundedAt: LocalDateTime? = null

    /** 승인을 요청했지만 PG에 승인이 남았는지 모르는 채로 실패 처리한 시각. 확인이 끝나도 남긴다 (docs/adr/0015). */
    @Column(name = "gateway_unknown_at")
    var gatewayUnknownAt: LocalDateTime? = null

    /**
     * PG 상태를 다음에 확인할 시각. null이면 확인할 것이 없다. 확인을 시작하는 서버가 이 값을 뒤로 미뤄 권한을 잡으므로,
     * 도중에 죽어도 그 시각이 지나면 다른 서버가 이어받는다.
     */
    @Column(name = "gateway_next_check_at")
    var gatewayNextCheckAt: LocalDateTime? = null
}

enum class PaymentStatus { PENDING, SUCCESS, FAILED, REFUNDED }
