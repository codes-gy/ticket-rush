package com.ticketrush.seat.hold

import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest(properties = ["seat-hold.strategy=redis"])
class RedisSeatHoldTest : SeatHoldScenarioTest() {
    override val expectedStrategy = "redis"
}
