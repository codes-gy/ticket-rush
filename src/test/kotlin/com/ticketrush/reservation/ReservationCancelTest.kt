package com.ticketrush.reservation

import com.ticketrush.common.exception.BadRequestException
import com.ticketrush.common.exception.ConflictException
import com.ticketrush.common.exception.ForbiddenException
import com.ticketrush.common.exception.NotFoundException
import com.ticketrush.common.security.JwtTokenProvider
import com.ticketrush.concert.domain.Concert
import com.ticketrush.concert.infrastructure.ConcertRepository
import com.ticketrush.payment.application.PaymentService
import com.ticketrush.payment.application.gateway.FakePaymentGateway
import com.ticketrush.payment.domain.PaymentStatus
import com.ticketrush.payment.infrastructure.PaymentRepository
import com.ticketrush.queue.infrastructure.QueueRedisKeys
import com.ticketrush.reservation.application.ReservationCancelService
import com.ticketrush.reservation.application.ReservationService
import com.ticketrush.reservation.domain.ReservationStatus
import com.ticketrush.reservation.infrastructure.ReservationRepository
import com.ticketrush.seat.application.hold.SeatHoldService
import com.ticketrush.seat.domain.Seat
import com.ticketrush.seat.domain.SeatGrade
import com.ticketrush.seat.domain.SeatStatus
import com.ticketrush.seat.infrastructure.SeatRepository
import com.ticketrush.user.domain.User
import com.ticketrush.user.infrastructure.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doThrow
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.mock.mockito.SpyBean
import org.springframework.data.redis.core.RedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 내 예약 조회와 취소. 실제 PostgreSQL/Redis가 필요하다. PG 장애는 가짜 PG의 cancel을 바꿔 재현한다. */
@SpringBootTest(
    properties = [
        "payment.gateway-timeout=300ms",
        "payment.refund-retry-interval-ms=3600000", // 재시도 작업은 테스트에서 직접 부른다
    ],
)
@AutoConfigureMockMvc
class ReservationCancelTest {
    @Autowired lateinit var cancelService: ReservationCancelService
    @Autowired lateinit var reservationService: ReservationService
    @Autowired lateinit var paymentService: PaymentService
    @SpyBean lateinit var gateway: FakePaymentGateway
    @Autowired lateinit var paymentRepository: PaymentRepository
    @Autowired lateinit var reservationRepository: ReservationRepository
    @Autowired lateinit var seatHoldService: SeatHoldService
    @Autowired lateinit var concertRepository: ConcertRepository
    @Autowired lateinit var seatRepository: SeatRepository
    @Autowired lateinit var userRepository: UserRepository
    @Autowired lateinit var redisTemplate: RedisTemplate<String, String>
    @Autowired lateinit var jdbcTemplate: JdbcTemplate
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwtTokenProvider: JwtTokenProvider

    private val price = BigDecimal("150000")
    private var concertId = 0L
    private var seatId = 0L
    private var userId = 0L

    @BeforeEach
    fun setUp() {
        val concert = concertRepository.save(
            Concert(
                title = "cancel-test", artist = "a", venue = "v",
                performedAt = LocalDateTime.now().plusDays(30),
                ticketOpenAt = LocalDateTime.now().minusMinutes(1),
            ),
        )
        concertId = concert.id!!
        seatId = newSeat(1)
        userId = newUser()
    }

    private fun newSeat(number: Int): Long = seatRepository.save(
        Seat(
            concert = concertRepository.getReferenceById(concertId),
            section = "C", row = "1", number = number, grade = SeatGrade.VIP, price = price,
        ),
    ).id!!

    private fun newUser(): Long =
        userRepository.save(User(email = "cancel-${UUID.randomUUID()}@example.com", password = "x", name = "u")).id!!

    private fun hold(user: Long, seat: Long = seatId) {
        val token = UUID.randomUUID().toString()
        redisTemplate.opsForValue().set(QueueRedisKeys.entryTokenKey(token), "$concertId:$user", Duration.ofMinutes(5))
        seatHoldService.hold(seat, user, token)
    }

    private data class Bought(val reservationId: Long, val paymentId: Long)

    private fun buy(user: Long = userId, seat: Long = seatId): Bought {
        hold(user, seat)
        val payment = paymentService.request(user, seat, price, FakePaymentGateway.METHOD_APPROVE, "idem-${UUID.randomUUID()}")
        assertThat(paymentService.approve(user, payment.paymentId).status).isEqualTo(PaymentStatus.SUCCESS)
        return Bought(payment.reservationId, payment.paymentId)
    }

    private fun seatStatus() = seatRepository.findById(seatId).get().status

    @Test
    fun `취소하면 결제가 환불되고 다른 사용자가 같은 좌석을 다시 살 수 있다`() {
        val bought = buy()

        val cancelled = cancelService.cancel(userId, bought.reservationId)

        assertThat(cancelled.status).isEqualTo(ReservationStatus.CANCELLED)
        assertThat(cancelled.paymentStatus).isEqualTo(PaymentStatus.REFUNDED)
        assertThat(cancelled.refundedAt).isNotNull()
        assertThat(seatStatus()).isEqualTo(SeatStatus.AVAILABLE)
        assertThat(gateway.cancelCalls(bought.paymentId)).isEqualTo(1)
        buy(newUser())
        assertThat(seatStatus()).isEqualTo(SeatStatus.SOLD)
    }

    @Test
    fun `동시에 20번 취소해도 환불은 한 번이고 끝난 뒤 다시 취소하면 같은 결과다`() {
        val bought = buy()

        val results = concurrently(20) { cancelService.cancel(userId, bought.reservationId).status }

        assertThat(results).allMatch { it == ReservationStatus.CANCELLED || it == ReservationStatus.CANCELLING }
        assertThat(gateway.cancelCalls(bought.paymentId)).isEqualTo(1)
        assertThat(cancelService.cancel(userId, bought.reservationId).status).isEqualTo(ReservationStatus.CANCELLED)
        assertThat(gateway.cancelCalls(bought.paymentId)).isEqualTo(1)
    }

    @Test
    fun `취소와 새 구매가 겹쳐도 환불은 한 번, 유효 예약은 하나다`() {
        repeat(5) {
            val bought = buy()
            val buyers = List(8) { newUser() }
            val turn = AtomicInteger()

            concurrently(12) {
                val n = turn.getAndIncrement()
                if (n < 4) cancelService.cancel(userId, bought.reservationId) else retryBuy(buyers[n - 4])
            }

            assertThat(gateway.cancelCalls(bought.paymentId)).isEqualTo(1)
            val active = jdbcTemplate.queryForList(
                "select user_id from reservations where active_seat_id = ?", Long::class.java, seatId,
            )
            assertThat(active).hasSize(1)
            assertThat(active.single()).isIn(buyers)
            assertThat(seatStatus()).isEqualTo(SeatStatus.SOLD)
            seatId = newSeat(100 + it)
        }
    }

    /** 좌석이 풀릴 때까지 짧게 다시 시도한다. 다른 사람이 먼저 사면 끝난다. */
    private fun retryBuy(user: Long) {
        val deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos()
        while (System.nanoTime() < deadline) {
            try {
                buy(user)
                return
            } catch (e: ConflictException) {
                Thread.sleep(5)
            }
        }
    }

    @Test
    fun `PG 취소가 실패하면 CANCELLING으로 남아 좌석을 팔지 않고, 다시 시도하면 끝난다`() {
        val bought = buy()
        doThrow(IllegalStateException("PG 장애")).doCallRealMethod().`when`(gateway).cancel(anyString(), anyString())

        val failed = cancelService.cancel(userId, bought.reservationId)

        assertThat(failed.status).isEqualTo(ReservationStatus.CANCELLING)
        assertThat(failed.paymentStatus).isEqualTo(PaymentStatus.SUCCESS)
        assertThat(seatStatus()).isEqualTo(SeatStatus.SOLD)
        assertThatThrownBy { hold(newUser()) }.isInstanceOf(ConflictException::class.java)

        cancelService.retryCancelling()

        assertThat(cancelService.cancel(userId, bought.reservationId).status).isEqualTo(ReservationStatus.CANCELLED)
        assertThat(gateway.cancelCalls(bought.paymentId)).isEqualTo(1)
        assertThat(seatStatus()).isEqualTo(SeatStatus.AVAILABLE)
    }

    @Test
    fun `PG 응답이 늦으면 기다리지 않고, 앞선 시도의 유효 시간이 지난 뒤에만 다시 부른다`() {
        val bought = buy()
        doAnswer { Thread.sleep(1000) }.doCallRealMethod().`when`(gateway).cancel(anyString(), anyString())

        val startedAt = System.nanoTime()
        assertThat(cancelService.cancel(userId, bought.reservationId).status).isEqualTo(ReservationStatus.CANCELLING)
        assertThat((System.nanoTime() - startedAt) / 1_000_000).isLessThan(1000)

        cancelService.retryCancelling()
        assertThat(gateway.cancelCalls(bought.paymentId)).isZero()

        // 앞선 시도가 오래전에 끊긴 것으로 만든다 (취소 도중 서버가 죽은 경우와 같은 상태).
        jdbcTemplate.update("update payments set refund_started_at = refund_started_at - interval '1 hour' where id = ?", bought.paymentId)
        cancelService.retryCancelling()
        assertThat(gateway.cancelCalls(bought.paymentId)).isEqualTo(1)
        assertThat(reservationRepository.findById(bought.reservationId).get().status).isEqualTo(ReservationStatus.CANCELLED)
    }

    @Test
    fun `결제 기록이 없는 확정 예약은 PG를 부르지 않고 취소된다`() {
        hold(userId)
        val reservation = reservationService.confirm(userId, seatId)

        val cancelled = cancelService.cancel(userId, reservation.id)

        assertThat(cancelled.status).isEqualTo(ReservationStatus.CANCELLED)
        assertThat(cancelled.paymentStatus).isNull()
        assertThat(seatStatus()).isEqualTo(SeatStatus.AVAILABLE)
    }

    @Test
    fun `남의 예약, 없는 예약, 결제 전 예약, 공연이 시작된 예약은 취소할 수 없다`() {
        hold(userId)
        val pending = paymentService.request(userId, seatId, price, FakePaymentGateway.METHOD_APPROVE, "idem-${UUID.randomUUID()}")
        assertThatThrownBy { cancelService.cancel(userId, pending.reservationId) }.isInstanceOf(ConflictException::class.java)

        paymentService.approve(userId, pending.paymentId)
        assertThatThrownBy { cancelService.cancel(newUser(), pending.reservationId) }.isInstanceOf(ForbiddenException::class.java)
        assertThatThrownBy { cancelService.cancel(userId, Long.MAX_VALUE) }.isInstanceOf(NotFoundException::class.java)

        jdbcTemplate.update("update concerts set performed_at = now() - interval '1 day' where id = ?", concertId)
        assertThatThrownBy { cancelService.cancel(userId, pending.reservationId) }.isInstanceOf(ConflictException::class.java)
        assertThat(gateway.cancelCalls(pending.paymentId)).isZero()
        assertThat(seatStatus()).isEqualTo(SeatStatus.SOLD)
    }

    @Test
    fun `내 예약만 최신순으로 나눠 조회되고 남의 예약 상세는 403이다`() {
        val first = buy()
        val second = buy(seat = newSeat(2))
        val other = newUser()
        val othersReservation = buy(other, newSeat(3))

        assertThat(reservationService.findMine(userId, 0, 20).map { it.reservationId })
            .containsExactly(second.reservationId, first.reservationId)
        assertThat(reservationService.findMine(userId, 1, 1).map { it.reservationId }).containsExactly(first.reservationId)
        assertThatThrownBy { reservationService.findMine(userId, -1, 20) }.isInstanceOf(BadRequestException::class.java)
        assertThatThrownBy { reservationService.findMine(userId, 0, 101) }.isInstanceOf(BadRequestException::class.java)

        val token = "Bearer ${jwtTokenProvider.createAccessToken(userId, "USER")}"
        mockMvc.perform(get("/api/reservations").header("Authorization", token))
            .andExpect(status().isOk).andExpect(jsonPath("$.length()").value(2))
        mockMvc.perform(get("/api/reservations/${first.reservationId}").header("Authorization", token))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("CONFIRMED"))
            .andExpect(jsonPath("$.concertTitle").value("cancel-test"))
            .andExpect(jsonPath("$.seat.number").value(1))
            .andExpect(jsonPath("$.paymentStatus").value("SUCCESS"))
        mockMvc.perform(get("/api/reservations/${othersReservation.reservationId}").header("Authorization", token))
            .andExpect(status().isForbidden)
        mockMvc.perform(get("/api/reservations")).andExpect(status().is4xxClientError)
    }

    @Test
    fun `취소 API는 끝나면 200, PG 실패로 남으면 202를 준다`() {
        val token = "Bearer ${jwtTokenProvider.createAccessToken(userId, "USER")}"
        val bought = buy()
        doThrow(IllegalStateException("PG 장애")).doCallRealMethod().`when`(gateway).cancel(anyString(), anyString())

        mockMvc.perform(post("/api/reservations/${bought.reservationId}/cancel").header("Authorization", token))
            .andExpect(status().isAccepted).andExpect(jsonPath("$.status").value("CANCELLING"))
        mockMvc.perform(post("/api/reservations/${bought.reservationId}/cancel").header("Authorization", token))
            .andExpect(status().isOk).andExpect(jsonPath("$.status").value("CANCELLED"))
    }

    private fun <T> concurrently(n: Int, task: () -> T): List<T> {
        val pool = Executors.newFixedThreadPool(n)
        val ready = CountDownLatch(n)
        val start = CountDownLatch(1)
        try {
            val futures = (1..n).map {
                pool.submit(
                    Callable {
                        ready.countDown()
                        start.await()
                        task()
                    },
                )
            }
            ready.await(10, TimeUnit.SECONDS)
            start.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}
