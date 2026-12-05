package com.ticketrush.payment.application.gateway

import com.ticketrush.payment.application.PaymentProperties
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 가짜 PG. 실제 PG를 호출하지 않고, 결제 수단 값으로 결과를 정한다.
 * - [METHOD_APPROVE]: 승인
 * - [METHOD_DECLINE]: 거절 (카드 한도 초과)
 * - [METHOD_TIMEOUT]: `payment.fake.timeout-delay`만큼 기다린 뒤 승인 — 호출하는 쪽 타임아웃보다 길게 잡아 "PG는 늦게 승인했는데
 *   우리는 타임아웃으로 실패 처리한" 상황을 재현한다. 그래서 타임아웃 뒤에는 반드시 [cancel]을 불러야 한다.
 *
 * 실제 PG처럼 idempotencyKey가 같으면 승인을 다시 하지 않고 처음 결과를 돌려준다. 호출 횟수는 테스트 확인용으로 센다.
 */
@Component
@ConditionalOnProperty(prefix = "payment", name = ["gateway"], havingValue = "fake", matchIfMissing = true)
class FakePaymentGateway(
    private val properties: PaymentProperties,
) : PaymentGateway {
    private val log = LoggerFactory.getLogger(javaClass)
    private val results = ConcurrentHashMap<String, PaymentGatewayResult>()
    private val approveCalls = ConcurrentHashMap<Long, AtomicInteger>()
    private val cancelCalls = ConcurrentHashMap<Long, AtomicInteger>()
    private val keyToPayment = ConcurrentHashMap<String, Long>()

    override fun supports(method: String): Boolean = method in SUPPORTED_METHODS

    override fun approve(request: PaymentApproveRequest): PaymentGatewayResult {
        approveCalls.computeIfAbsent(request.paymentId) { AtomicInteger() }.incrementAndGet()
        keyToPayment[request.idempotencyKey] = request.paymentId
        if (request.method == METHOD_TIMEOUT) Thread.sleep(properties.fake.timeoutDelay.toMillis())
        return results.computeIfAbsent(request.idempotencyKey) {
            when (request.method) {
                METHOD_DECLINE -> PaymentGatewayResult.Declined("카드 한도 초과(가짜 PG)")
                else -> PaymentGatewayResult.Approved("fake-${UUID.randomUUID()}", request.amount)
            }
        }
    }

    override fun cancel(idempotencyKey: String, reason: String) {
        keyToPayment[idempotencyKey]?.let { cancelCalls.computeIfAbsent(it) { AtomicInteger() }.incrementAndGet() }
        results.remove(idempotencyKey)
        log.info("가짜 PG 결제 취소 key={} reason={}", idempotencyKey, reason)
    }

    fun approveCalls(paymentId: Long): Int = approveCalls[paymentId]?.get() ?: 0

    fun cancelCalls(paymentId: Long): Int = cancelCalls[paymentId]?.get() ?: 0

    companion object {
        const val METHOD_APPROVE = "FAKE_APPROVE"
        const val METHOD_DECLINE = "FAKE_DECLINE"
        const val METHOD_TIMEOUT = "FAKE_TIMEOUT"
        val SUPPORTED_METHODS = setOf(METHOD_APPROVE, METHOD_DECLINE, METHOD_TIMEOUT)
    }
}
