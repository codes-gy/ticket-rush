package com.ticketrush.payment.application

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.time.Duration

@Configuration
@ConfigurationProperties(prefix = "payment")
class PaymentProperties {
    /** 결제 승인 어댑터. 지금은 fake만 있다. */
    var gateway: String = "fake"

    /** PG 승인 응답을 기다리는 최대 시간. seat-hold.confirm-window(선점 연장 시간)보다 충분히 짧아야 한다. */
    var gatewayTimeout: Duration = Duration.ofSeconds(5)

    /** 승인되지 않은 결제 요청(PENDING)을 실패로 정리하기까지의 시간. */
    var requestTtl: Duration = Duration.ofMinutes(10)

    /**
     * 환불(PG 취소)을 시작하고 이 시간이 지나도 끝나지 않으면 끊긴 것으로 보고 다시 시도한다. gateway-timeout보다 길어야 한다.
     * 결과를 모르는 결제의 확인(조회 뒤 취소)도 이 시간을 쓰므로 gateway-timeout의 두 배보다 길어야 한다.
     */
    var refundLease: Duration = Duration.ofMinutes(1)

    /**
     * 결과를 모르게 된 뒤 이 시간이 지나고도 PG에 승인이 없으면(취소됨, 거래 없음) 확인을 끝낸다.
     * PG가 늦은 승인을 처리할 수 있는 최대 시간보다 길어야 한다.
     */
    var unknownWatch: Duration = Duration.ofMinutes(10)

    /** 결과를 모르는 결제 하나를 다시 확인하기까지의 간격. */
    var unknownCheckInterval: Duration = Duration.ofMinutes(1)

    val fake = Fake()

    class Fake {
        /** 가짜 PG가 FAKE_TIMEOUT 결제에 응답하기까지 기다리는 시간. */
        var timeoutDelay: Duration = Duration.ofSeconds(30)
    }
}
