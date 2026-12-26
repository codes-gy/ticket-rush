package com.ticketrush.payment.presentation

import com.ticketrush.payment.application.gateway.FakePaymentGateway
import com.ticketrush.payment.domain.PaymentStatus
import com.ticketrush.reservation.domain.ReservationStatus
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Positive
import java.math.BigDecimal

data class PaymentCreateRequest(
    @field:NotNull(message = "좌석 ID는 필수입니다.")
    val seatId: Long,

    /** 클라이언트가 화면에서 본 결제 금액. 서버가 좌석 가격과 같은지 확인한다 (다르면 400). */
    @field:NotNull(message = "결제 금액은 필수입니다.")
    @field:Positive(message = "결제 금액은 0보다 커야 합니다.")
    val amount: BigDecimal,

    /** 결제 수단. 가짜 PG: FAKE_APPROVE(기본) | FAKE_DECLINE | FAKE_TIMEOUT. */
    val method: String = FakePaymentGateway.METHOD_APPROVE,
)

data class PaymentResponse(
    val paymentId: Long,
    val seatId: Long,
    val reservationId: Long,
    val amount: BigDecimal,
    val status: PaymentStatus,
    val reservationStatus: ReservationStatus,
    /** FAILED일 때 사유 코드. */
    val failureReason: String?,
    val pgTransactionId: String?,
    /** FAILED인데 PG에 승인이 남았을 수 있어 확인하고 취소하는 중이면 true. 좌석은 이미 풀렸고, 이 결제가 다시 성공으로 바뀌지는 않는다. */
    val cancelPending: Boolean,
)
