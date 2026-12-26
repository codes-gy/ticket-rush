package com.ticketrush.seat.hold

import com.ticketrush.reservation.infrastructure.ReservationRepository
import com.ticketrush.seat.application.hold.RedisSeatHoldStrategy
import com.ticketrush.seat.application.hold.SeatHoldLimitExceededException
import com.ticketrush.seat.application.hold.SeatHoldProperties
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.time.Duration

@SpringBootTest(properties = ["seat-hold.strategy=redis"])
class RedisSeatHoldTest : SeatHoldScenarioTest() {
    override val expectedStrategy = "redis"

    @Autowired lateinit var properties: SeatHoldProperties

    @Test
    fun `산 좌석을 읽은 직후 확정이 끝나도 그 좌석을 빠뜨리지 않고 센다`() {
        val seats = newSeats(5)
        val user = newUser()
        seats.take(4).forEach { assertThat(seatHoldService.strategy.hold(concertId, it, user, Duration.ofMinutes(5))).isNotNull() }

        // DB를 읽을 때는 아직 산 좌석이 없었는데, Redis에서 세기 전에 확정이 커밋되고 선점까지 해제된 순서를 만든다.
        var confirmed = false
        val racingRepository = object : ReservationRepository by reservationRepository {
            override fun findActiveSeatIds(userId: Long, concertId: Long): List<Long> {
                val before = reservationRepository.findActiveSeatIds(userId, concertId)
                if (!confirmed) {
                    confirmed = true
                    reservationService.confirm(user, seats[0])
                }
                return before
            }
        }
        val racing = RedisSeatHoldStrategy(redisTemplate, racingRepository, properties)

        assertThatThrownBy { racing.hold(concertId, seats[4], user, Duration.ofMinutes(5)) }
            .isInstanceOf(SeatHoldLimitExceededException::class.java)
        assertThat(confirmed).isTrue()
    }
}
