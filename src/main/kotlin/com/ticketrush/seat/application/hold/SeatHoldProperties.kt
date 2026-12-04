package com.ticketrush.seat.application.hold

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.time.Duration

@Configuration
@ConfigurationProperties(prefix = "seat-hold")
class SeatHoldProperties {
    /** 좌석 선점 동시성 제어 방식: redis(기본, Redis SET NX PX) | db(DB 조건부 UPDATE). */
    var strategy: String = RedisSeatHoldStrategy.NAME

    /** 선점 유지 시간. 이 시간 안에 결제(예약 확정)하지 않으면 선점이 풀린다. PLANNING.md 4.3: 5~10분. */
    var ttl: Duration = Duration.ofMinutes(5)
}
