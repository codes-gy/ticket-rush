package com.ticketrush.payment

import com.ticketrush.payment.application.PaymentProperties
import com.ticketrush.payment.application.gateway.FakePaymentGateway
import com.ticketrush.payment.application.gateway.PaymentApproveRequest
import com.ticketrush.payment.application.gateway.PaymentGatewayStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import kotlin.concurrent.thread

class FakePaymentGatewayTest {
    private val gateway = FakePaymentGateway(PaymentProperties().apply { fake.timeoutDelay = Duration.ofMillis(300) })

    private fun approve(method: String) = gateway.approve(PaymentApproveRequest(1, "k", BigDecimal("1000"), method))

    @Test
    fun `승인, 거절, 취소, 기록 없음을 조회할 수 있다`() {
        assertThat(gateway.lookup("k")).isEqualTo(PaymentGatewayStatus.NOT_FOUND)
        val first = approve(FakePaymentGateway.METHOD_APPROVE)
        assertThat(gateway.lookup("k")).isEqualTo(PaymentGatewayStatus.APPROVED)
        gateway.cancel("k", "test")
        gateway.cancel("k", "test")
        assertThat(gateway.lookup("k")).isEqualTo(PaymentGatewayStatus.CANCELLED)
        // 취소된 키로 다시 승인해도 새로 승인하지 않는다.
        assertThat(approve(FakePaymentGateway.METHOD_APPROVE)).isEqualTo(first)
        assertThat(gateway.lookup("k")).isEqualTo(PaymentGatewayStatus.CANCELLED)

        gateway.approve(PaymentApproveRequest(2, "declined", BigDecimal("1000"), FakePaymentGateway.METHOD_DECLINE))
        assertThat(gateway.lookup("declined")).isEqualTo(PaymentGatewayStatus.DECLINED)
    }

    @Test
    fun `승인보다 먼저 도착한 취소는 늦은 승인을 막지 않는다`() {
        val approval = thread { approve(FakePaymentGateway.METHOD_TIMEOUT) }
        gateway.cancel("k", "PG_TIMEOUT")
        assertThat(gateway.lookup("k")).isEqualTo(PaymentGatewayStatus.NOT_FOUND)

        approval.join()

        assertThat(gateway.lookup("k")).isEqualTo(PaymentGatewayStatus.APPROVED)
    }
}
