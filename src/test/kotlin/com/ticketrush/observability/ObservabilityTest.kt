package com.ticketrush.observability

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.ConsoleAppender
import ch.qos.logback.core.encoder.LayoutWrappingEncoder
import com.fasterxml.jackson.databind.ObjectMapper
import com.ticketrush.concert.domain.Concert
import com.ticketrush.concert.infrastructure.ConcertRepository
import com.ticketrush.queue.application.QueueMetrics
import com.ticketrush.queue.infrastructure.QueueRedisKeys
import com.ticketrush.seat.application.hold.SeatHoldService
import com.ticketrush.seat.domain.Seat
import com.ticketrush.seat.domain.SeatGrade
import com.ticketrush.seat.infrastructure.SeatRepository
import io.micrometer.core.instrument.MeterRegistry
import net.logstash.logback.encoder.LogstashEncoder
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.redis.core.RedisTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.LocalDateTime
import java.util.UUID

/** Actuator·Prometheus 지표와 JSON 로그 설정 확인. 실제 PostgreSQL/Redis가 필요하다. */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability // 테스트에서는 기본으로 지표 내보내기(Prometheus 레지스트리)가 꺼져 있다
class ObservabilityTest {
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var meterRegistry: MeterRegistry
    @Autowired lateinit var seatHoldService: SeatHoldService
    @Autowired lateinit var queueMetrics: QueueMetrics
    @Autowired lateinit var concertRepository: ConcertRepository
    @Autowired lateinit var seatRepository: SeatRepository
    @Autowired lateinit var redisTemplate: RedisTemplate<String, String>

    private fun counter(result: String): Double =
        meterRegistry.find("ticketrush.seat.hold").tag("result", result).counter()?.count() ?: 0.0

    @Test
    fun `좌석 선점 성공과 충돌 수를 지표로 센다`() {
        val concert = concertRepository.save(
            Concert(
                title = "metrics", artist = "a", venue = "v",
                performedAt = LocalDateTime.now().plusDays(1), ticketOpenAt = LocalDateTime.now().minusMinutes(1),
            ),
        )
        val seatId = seatRepository.save(
            Seat(concert = concert, section = "M", row = "1", number = 1, grade = SeatGrade.A, price = BigDecimal("1000")),
        ).id!!
        fun token(user: Long): String {
            val t = UUID.randomUUID().toString()
            redisTemplate.opsForValue().set(QueueRedisKeys.entryTokenKey(t), "${concert.id}:$user", Duration.ofMinutes(1))
            return t
        }
        val successBefore = counter("success")
        val conflictBefore = counter("conflict")

        seatHoldService.hold(seatId, 1, token(1))
        assertThatThrownBy { seatHoldService.hold(seatId, 2, token(2)) }

        assertThat(counter("success") - successBefore).isEqualTo(1.0)
        assertThat(counter("conflict") - conflictBefore).isEqualTo(1.0)
    }

    @Test
    fun `대기열 길이를 콘서트별 게이지로 내보낸다`() {
        val concertId = 9_900_000L + (System.nanoTime() % 100_000)
        redisTemplate.opsForZSet().add(QueueRedisKeys.waitKey(concertId), "1", 1.0)
        redisTemplate.opsForZSet().add(QueueRedisKeys.waitKey(concertId), "2", 2.0)
        redisTemplate.opsForSet().add(QueueRedisKeys.ACTIVE_CONCERTS_KEY, concertId.toString())
        try {
            queueMetrics.refresh()
            val gauge = meterRegistry.find("ticketrush.queue.waiting").tag("concertId", concertId.toString()).gauge()
            assertThat(gauge?.value()).isEqualTo(2.0)
        } finally {
            redisTemplate.delete(QueueRedisKeys.waitKey(concertId))
            redisTemplate.opsForSet().remove(QueueRedisKeys.ACTIVE_CONCERTS_KEY, concertId.toString())
        }
    }

    @Test
    fun `health와 prometheus 엔드포인트는 인증 없이 열리고 지표 이름이 보인다`() {
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk)
        val body = mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isOk)
            .andReturn().response.getContentAsString(StandardCharsets.UTF_8)
        assertThat(body).contains("ticketrush_seat_hold_total")
        assertThat(body).contains("ticketrush_payment_total")
        assertThat(body).contains("ticketrush_payment_gateway_check_total", "ticketrush_payment_unsettled{", "ticketrush_payment_unsettled_oldest_seconds")
        assertThat(body).contains("ticketrush_queue_active_concerts")
    }

    @Test
    fun `민감한 actuator 엔드포인트는 열지 않는다`() {
        mockMvc.perform(get("/actuator/env")).andExpect { assertThat(it.response.status).isIn(401, 403, 404) }
    }

    @Test
    fun `기본 콘솔 로그는 JSON 한 줄이다`() {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        val appender = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).iteratorForAppenders().asSequence()
            .filterIsInstance<ConsoleAppender<*>>().first()
        assertThat(appender.encoder).isInstanceOf(LogstashEncoder::class.java)
        assertThat(appender.encoder).isNotInstanceOf(LayoutWrappingEncoder::class.java)

        val encoder = appender.encoder as LogstashEncoder
        val event = ch.qos.logback.classic.spi.LoggingEvent(
            "test", context.getLogger("json-check"), ch.qos.logback.classic.Level.INFO, "hello {}", null, arrayOf("world"),
        )
        val line = String(encoder.encode(event), StandardCharsets.UTF_8)
        val json = ObjectMapper().readTree(line)
        assertThat(json["message"].asText()).isEqualTo("hello world")
        assertThat(json["level"].asText()).isEqualTo("INFO")
    }
}
