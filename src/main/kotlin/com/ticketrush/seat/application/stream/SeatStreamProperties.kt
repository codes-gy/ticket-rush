package com.ticketrush.seat.application.stream

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.time.Duration

@Configuration
@ConfigurationProperties(prefix = "seat-stream")
class SeatStreamProperties {
    /** 이 시간 동안 모인 변경을 한 번에 읽어 보낸다. */
    var flushInterval: Duration = Duration.ofMillis(200)

    /** 구독 중인 공연의 전체 좌석을 다시 읽어 비교하는 주기. Pub/Sub 메시지를 놓쳐도 이 시간 안에 맞춰진다. */
    var resyncInterval: Duration = Duration.ofSeconds(30)

    var heartbeatInterval: Duration = Duration.ofSeconds(15)

    /** 한 연결의 최대 시간. */
    var timeout: Duration = Duration.ofMinutes(30)
}
