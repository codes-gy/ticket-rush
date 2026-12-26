package com.ticketrush.payment.application.gateway

import java.math.BigDecimal

/**
 * PG(결제 대행사) 어댑터 경계. 결제 흐름(PaymentService)은 이 인터페이스만 알고, 실제 PG 연동은 구현체로 갈아 끼운다.
 * 지금 구현체는 [FakePaymentGateway] 하나뿐이고 외부로 네트워크 호출을 하지 않는다.
 *
 * 구현체 계약
 * - [approve]는 같은 [PaymentApproveRequest.idempotencyKey]로 다시 불려도 승인을 한 번만 해야 한다 (PG 측 멱등성).
 * - 응답이 늦을 수 있다. 타임아웃은 호출하는 쪽(PaymentService)이 건다.
 * - [cancel]은 예약 취소(환불)에도 쓴다. 응답을 못 받으면 같은 키로 다시 부르므로, 여러 번 불려도 환불은 한 번만 해야 한다.
 * - [cancel]은 승인됐는지 모르는 상태(타임아웃)나 승인 후 확정 실패 시 보상으로 부른다. 승인 기록이 없어도 오류 없이 끝나야 한다.
 */
interface PaymentGateway {
    /** 이 어댑터가 처리할 수 있는 결제 수단인지. 결제 요청 단계에서 검증한다. */
    fun supports(method: String): Boolean

    fun approve(request: PaymentApproveRequest): PaymentGatewayResult

    fun cancel(idempotencyKey: String, reason: String)
}

data class PaymentApproveRequest(
    val paymentId: Long,
    val idempotencyKey: String,
    val amount: BigDecimal,
    val method: String,
)

sealed interface PaymentGatewayResult {
    data class Approved(val transactionId: String, val approvedAmount: BigDecimal) : PaymentGatewayResult
    data class Declined(val reason: String) : PaymentGatewayResult
}
