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

    /**
     * 예약 확정을 시작할 때 선점이 최소 이만큼은 남아 있도록 늘리는 시간. 확정(DB 트랜잭션)이 이 안에 끝나야 한다.
     * 선점자 확인 후 확정 전에 선점이 만료돼 다른 사용자가 끼어드는 것을 막는다 ([SeatHoldStrategy.claimForConfirm]).
     */
    var confirmWindow: Duration = Duration.ofSeconds(30)
}
