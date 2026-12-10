package com.ticketrush.seat.hold

import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest(properties = ["seat-hold.strategy=db"])
class DbSeatHoldTest : SeatHoldScenarioTest() {
    override val expectedStrategy = "db"
}
