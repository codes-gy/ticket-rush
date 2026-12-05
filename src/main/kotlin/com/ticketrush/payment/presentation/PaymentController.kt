package com.ticketrush.payment.presentation

import com.ticketrush.payment.application.PaymentService
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 결제: 선점 -> 결제 요청(POST /api/payments) -> 결제 승인(POST /api/payments/{id}/approve) -> 예약 확정.
 * 로그인 필요. 결제 요청에는 `Idempotency-Key` 헤더가 필수다(같은 키로 재시도하면 같은 결제를 돌려준다).
 */
@RestController
@RequestMapping("/api/payments")
class PaymentController(
    private val paymentService: PaymentService,
) {
    @PostMapping
    fun request(
        @AuthenticationPrincipal userId: Long,
        @RequestHeader(IDEMPOTENCY_KEY_HEADER) idempotencyKey: String,
        @Valid @RequestBody request: PaymentCreateRequest,
    ): ResponseEntity<PaymentResponse> =
        ResponseEntity.ok(paymentService.request(userId, request.seatId, request.amount, request.method, idempotencyKey))

    /** 승인 결과(SUCCESS/FAILED)를 200으로 돌려준다. 다시 호출하면 PG를 다시 부르지 않고 같은 결과를 준다. 처리 중이면 409. */
    @PostMapping("/{paymentId}/approve")
    fun approve(
        @AuthenticationPrincipal userId: Long,
        @PathVariable paymentId: Long,
    ): ResponseEntity<PaymentResponse> =
        ResponseEntity.ok(paymentService.approve(userId, paymentId))

    companion object {
        const val IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"
    }
}
