package com.ticketrush.seat.stream

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.ticketrush.TicketRushApplication
import com.ticketrush.concert.domain.Concert
import com.ticketrush.concert.infrastructure.ConcertRepository
import com.ticketrush.payment.application.PaymentService
import com.ticketrush.payment.application.gateway.FakePaymentGateway
import com.ticketrush.queue.infrastructure.QueueRedisKeys
import com.ticketrush.reservation.application.ReservationCancelService
import com.ticketrush.seat.application.hold.SeatHoldService
import com.ticketrush.seat.domain.Seat
import com.ticketrush.seat.domain.SeatGrade
import com.ticketrush.seat.infrastructure.SeatRepository
import com.ticketrush.user.domain.User
import com.ticketrush.user.infrastructure.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.Environment
import org.springframework.data.redis.core.RedisTemplate
import java.io.InputStream
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["seat-hold.strategy=redis", "seat-hold.expiry-sweep-interval-ms=200", "seat-stream.resync-interval=1h", "spring.datasource.hikari.maximum-pool-size=2"],
)
class RedisSeatStreamTest : SeatStreamScenarioTest()

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["seat-hold.strategy=db", "seat-hold.expiry-sweep-interval-ms=200", "seat-stream.resync-interval=1h", "spring.datasource.hikari.maximum-pool-size=2"],
)
class DbSeatStreamTest : SeatStreamScenarioTest()

/**
 * 실시간 좌석 현황(SSE)을 실제 HTTP로 확인한다. 실제 PostgreSQL/Redis가 필요하다.
 * 주기적인 전체 재확인은 1시간으로 미뤄, 받은 변경이 모두 Redis Pub/Sub으로 온 것임을 보장한다.
 * 커넥션 풀은 2개로 줄여, 구독이 DB 커넥션을 붙잡고 있으면 드러나게 한다.
 */
abstract class SeatStreamScenarioTest {
    @LocalServerPort var port = 0
    @Autowired lateinit var environment: Environment
    @Autowired lateinit var objectMapper: ObjectMapper
    @Autowired lateinit var seatHoldService: SeatHoldService
    @Autowired lateinit var paymentService: PaymentService
    @Autowired lateinit var cancelService: ReservationCancelService
    @Autowired lateinit var concertRepository: ConcertRepository
    @Autowired lateinit var seatRepository: SeatRepository
    @Autowired lateinit var userRepository: UserRepository
    @Autowired lateinit var redisTemplate: RedisTemplate<String, String>

    private val http = HttpClient.newHttpClient()
    private val streams = mutableListOf<Stream>()
    private val price = BigDecimal("1000")
    private var concertId = 0L
    private lateinit var seats: List<Long>
    private var userId = 0L

    data class Event(val name: String, val data: JsonNode, val raw: String) {
        val statuses get() = data["seats"].associate { it["seatId"].asLong() to it["status"].asText() }
    }

    /** SSE 연결 하나. 받은 이벤트를 줄 단위로 읽어 쌓는다. */
    inner class Stream(port: Int) : AutoCloseable {
        private val body: InputStream
        val events = LinkedBlockingQueue<Event>()

        init {
            val response = http.send(
                HttpRequest.newBuilder(URI("http://localhost:$port/api/concerts/$concertId/seats/stream")).header("Accept", "text/event-stream")
                    .timeout(Duration.ofSeconds(10)).build(), // 응답이 없으면 끝없이 기다리지 않고 실패한다
                HttpResponse.BodyHandlers.ofInputStream(),
            )
            assertThat(response.statusCode()).isEqualTo(200)
            body = response.body()
            thread(isDaemon = true) {
                runCatching {
                    var name = ""
                    body.bufferedReader().forEachLine { line ->
                        if (line.startsWith("event:")) name = line.removePrefix("event:")
                        if (line.startsWith("data:")) {
                            val raw = line.removePrefix("data:")
                            events += Event(name, objectMapper.readTree(raw), raw)
                        }
                    }
                }
            }
            streams += this
        }

        fun next(): Event = checkNotNull(events.poll(5, TimeUnit.SECONDS)) { "5초 안에 이벤트가 오지 않았다" }

        override fun close() = body.close()
    }

    @BeforeEach
    fun setUp() {
        val concert = concertRepository.save(
            Concert(
                title = "stream-test", artist = "a", venue = "v",
                performedAt = LocalDateTime.now().plusDays(30),
                ticketOpenAt = LocalDateTime.now().minusMinutes(1),
            ),
        )
        concertId = concert.id!!
        seats = (1..3).map {
            seatRepository.save(Seat(concert = concert, section = "S", row = "1", number = it, grade = SeatGrade.S, price = price)).id!!
        }
        userId = userRepository.save(User(email = "stream-${UUID.randomUUID()}@example.com", password = "x", name = "u")).id!!
    }

    @AfterEach
    fun closeStreams() = streams.forEach { it.close() }

    private fun hold(seatId: Long) {
        val token = UUID.randomUUID().toString()
        redisTemplate.opsForValue().set(QueueRedisKeys.entryTokenKey(token), "$concertId:$userId", Duration.ofMinutes(5))
        seatHoldService.hold(seatId, userId, token)
    }

    @Test
    fun `구독하면 현재 상태부터 받고 선점, 해제, 만료, 판매, 취소를 차례로 받는다`() {
        hold(seats[0])
        val stream = Stream(port)

        val snapshot = stream.next()
        assertThat(snapshot.name).isEqualTo("snapshot")
        assertThat(snapshot.statuses).isEqualTo(mapOf(seats[0] to "HELD", seats[1] to "AVAILABLE", seats[2] to "AVAILABLE"))

        hold(seats[1])
        val changed = stream.next()
        assertThat(changed.name).isEqualTo("seats")
        assertThat(changed.statuses).isEqualTo(mapOf(seats[1] to "HELD"))
        // 좌석 번호와 상태만 나간다. 누가 선점했는지는 알 수 없다.
        assertThat(changed.data.fieldNames().asSequence().toSet()).isEqualTo(setOf("concertId", "seats"))
        assertThat(changed.data["seats"][0].fieldNames().asSequence().toSet()).isEqualTo(setOf("seatId", "status"))

        seatHoldService.release(seats[1], userId)
        assertThat(stream.next().statuses).isEqualTo(mapOf(seats[1] to "AVAILABLE"))

        val payment = paymentService.request(userId, seats[0], price, FakePaymentGateway.METHOD_APPROVE, "idem-${UUID.randomUUID()}")
        paymentService.approve(userId, payment.paymentId)
        assertThat(stream.next().statuses).isEqualTo(mapOf(seats[0] to "SOLD"))

        cancelService.cancel(userId, payment.reservationId)
        assertThat(stream.next().statuses).isEqualTo(mapOf(seats[0] to "AVAILABLE"))
    }

    @Test
    fun `선점이 만료되면 아무도 요청하지 않아도 알린다`() {
        seatHoldService.strategy.hold(concertId, seats[2], userId, Duration.ofMillis(1500))
        val stream = Stream(port)
        assertThat(stream.next().statuses[seats[2]]).isEqualTo("HELD")

        assertThat(stream.next().statuses).isEqualTo(mapOf(seats[2] to "AVAILABLE"))
    }

    @Test
    fun `다른 서버에 붙은 구독자에게도 전달된다`() {
        startAnotherServer("--seat-stream.resync-interval=1h").use { other ->
            val stream = Stream(other.environment.getProperty("local.server.port", Int::class.java)!!)
            assertThat(stream.next().name).isEqualTo("snapshot")

            hold(seats[0])

            assertThat(stream.next().statuses).isEqualTo(mapOf(seats[0] to "HELD"))
            stream.close()
        }
    }

    @Test
    fun `알림을 놓쳐도 주기적인 전체 재확인으로 맞춰진다`() {
        startAnotherServer("--seat-stream.resync-interval=500ms").use { other ->
            val stream = Stream(other.environment.getProperty("local.server.port", Int::class.java)!!)
            assertThat(stream.next().name).isEqualTo("snapshot")

            // 전략을 직접 부르면 알림이 나가지 않는다.
            seatHoldService.strategy.hold(concertId, seats[1], userId, Duration.ofMinutes(5))

            assertThat(stream.next().statuses).isEqualTo(mapOf(seats[1] to "HELD"))
            stream.close()
        }
    }

    private fun startAnotherServer(vararg args: String): ConfigurableApplicationContext {
        val inherited = listOf("spring.datasource.url", "spring.data.redis.port", "seat-hold.strategy")
            .map { "--$it=${environment.getProperty(it)}" }
        return SpringApplicationBuilder(TicketRushApplication::class.java).run("--server.port=0", *inherited.toTypedArray(), *args)
    }

    @Test
    fun `구독이 커넥션 풀보다 많아도 DB 커넥션을 붙잡지 않는다`() {
        val opened = List(6) { Stream(port) }
        opened.forEach { assertThat(it.next().name).isEqualTo("snapshot") }

        hold(seats[0])

        opened.forEach { assertThat(it.next().statuses).isEqualTo(mapOf(seats[0] to "HELD")) }
    }

    @Test
    fun `없는 공연을 구독하면 404다`() {
        val response = http.send(
            HttpRequest.newBuilder(URI("http://localhost:$port/api/concerts/${Long.MAX_VALUE}/seats/stream")).header("Accept", "text/event-stream").build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertThat(response.statusCode()).isEqualTo(404)
    }
}
