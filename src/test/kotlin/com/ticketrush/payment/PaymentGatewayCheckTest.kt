package com.ticketrush.payment

import com.ticketrush.concert.domain.Concert
import com.ticketrush.concert.infrastructure.ConcertRepository
import com.ticketrush.payment.application.PaymentGatewayCheckService
import com.ticketrush.payment.application.PaymentService
import com.ticketrush.payment.application.gateway.FakePaymentGateway
import com.ticketrush.payment.application.gateway.PaymentApproveRequest
import com.ticketrush.payment.application.gateway.PaymentGatewayStatus
import com.ticketrush.payment.domain.PaymentStatus
import com.ticketrush.payment.infrastructure.PaymentRepository
import com.ticketrush.queue.infrastructure.QueueRedisKeys
import com.ticketrush.reservation.domain.ReservationStatus
import com.ticketrush.seat.application.hold.SeatHoldService
import com.ticketrush.seat.domain.Seat
import com.ticketrush.seat.domain.SeatGrade
import com.ticketrush.seat.domain.SeatStatus
import com.ticketrush.seat.infrastructure.SeatRepository
import com.ticketrush.user.domain.User
import com.ticketrush.user.infrastructure.UserRepository
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.mock.mockito.SpyBean
import org.springframework.data.redis.core.RedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 결과를 모르는 결제의 확인. 실제 PostgreSQL/Redis가 필요하다. PG는 300ms까지 기다리고, FAKE_TIMEOUT 승인은 800ms 뒤에 끝난다.
 * 주기 작업은 테스트에서 직접 부르고, 시간이 지난 상태는 DB의 시각을 당겨서 만든다.
 */
@SpringBootTest(
    properties = [
        "payment.gateway-timeout=300ms",
        "payment.fake.timeout-delay=800ms",
        "payment.stale-sweep-interval-ms=3600000",
        "payment.unknown-sweep-interval-ms=3600000", // build.gradle.kts에서도 끈다. IDE에서 이 클래스만 돌릴 때를 위해 둔다
    ],
)
class PaymentGatewayCheckTest {
    @Autowired lateinit var paymentService: PaymentService
    @Autowired lateinit var checkService: PaymentGatewayCheckService
    @SpyBean lateinit var gateway: FakePaymentGateway
    @Autowired lateinit var paymentRepository: PaymentRepository
    @Autowired lateinit var seatHoldService: SeatHoldService
    @Autowired lateinit var concertRepository: ConcertRepository
    @Autowired lateinit var seatRepository: SeatRepository
    @Autowired lateinit var userRepository: UserRepository
    @Autowired lateinit var redisTemplate: RedisTemplate<String, String>
    @Autowired lateinit var jdbcTemplate: JdbcTemplate
    @Autowired lateinit var meterRegistry: MeterRegistry

    private val price = BigDecimal("150000")
    private var concertId = 0L
    private var seatId = 0L
    private var userId = 0L

    @BeforeEach
    fun setUp() {
        jdbcTemplate.update("update payments set gateway_next_check_at = null") // 다른 테스트가 남긴 확인 대상을 뺀다
        val concert = concertRepository.save(
            Concert(
                title = "check-test", artist = "a", venue = "v",
                performedAt = LocalDateTime.now().plusDays(30),
                ticketOpenAt = LocalDateTime.now().minusMinutes(1),
            ),
        )
        concertId = concert.id!!
        seatId = seatRepository.save(
            Seat(concert = concert, section = "G", row = "1", number = 1, grade = SeatGrade.VIP, price = price),
        ).id!!
        userId = newUser()
    }

    private fun newUser(): Long =
        userRepository.save(User(email = "check-${UUID.randomUUID()}@example.com", password = "x", name = "u")).id!!

    private fun hold(user: Long) {
        val token = UUID.randomUUID().toString()
        redisTemplate.opsForValue().set(QueueRedisKeys.entryTokenKey(token), "$concertId:$user", Duration.ofMinutes(5))
        seatHoldService.hold(seatId, user, token)
    }

    private fun holder() = seatHoldService.holderOf(seatHoldService.findTarget(seatId))

    private fun requestPayment(method: String): Long {
        hold(userId)
        return paymentService.request(userId, seatId, price, method, "idem-${UUID.randomUUID()}").paymentId
    }

    private fun payment(id: Long) = paymentRepository.findById(id).get()

    private fun atGateway(id: Long) = paymentService.lookup(payment(id))

    private fun pending(id: Long) = paymentService.approve(userId, id).cancelPending

    /** 다음 확인 시각이 된 상태로 만든다. */
    private fun makeDue(id: Long) =
        jdbcTemplate.update("update payments set gateway_next_check_at = gateway_next_check_at - interval '1 hour' where id = ?", id)

    /** 결과를 모르게 된 지 payment.unknown-watch(10분)가 넘은 상태로 만든다. */
    private fun makeWatched(id: Long) =
        jdbcTemplate.update("update payments set gateway_unknown_at = gateway_unknown_at - interval '1 hour' where id = ?", id)

    private fun check(id: Long) {
        makeDue(id)
        checkService.checkUnsettled()
    }

    private fun waitForLateApproval(id: Long) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (atGateway(id) != PaymentGatewayStatus.APPROVED && System.nanoTime() < deadline) Thread.sleep(20)
        assertThat(atGateway(id)).isEqualTo(PaymentGatewayStatus.APPROVED)
    }

    private fun timedOutThenApproved(): Long {
        val id = requestPayment(FakePaymentGateway.METHOD_TIMEOUT)
        assertThat(paymentService.approve(userId, id).failureReason).isEqualTo("PG_TIMEOUT")
        waitForLateApproval(id)
        return id
    }

    @Test
    fun `취소보다 늦게 끝난 PG 승인을 찾아 취소하고, 취소된 것을 다시 확인한 뒤 끝낸다`() {
        val id = requestPayment(FakePaymentGateway.METHOD_TIMEOUT)

        val response = paymentService.approve(userId, id)

        assertThat(response.status).isEqualTo(PaymentStatus.FAILED)
        assertThat(response.reservationStatus).isEqualTo(ReservationStatus.CANCELLED)
        assertThat(response.cancelPending).isTrue()
        assertThat(holder()).isNull()
        assertThat(gateway.cancelCalls(id)).isEqualTo(1)
        waitForLateApproval(id)

        makeWatched(id)
        check(id)
        assertThat(atGateway(id)).isEqualTo(PaymentGatewayStatus.CANCELLED)
        assertThat(gateway.cancelCalls(id)).isEqualTo(2)
        assertThat(pending(id)).isTrue()

        check(id)
        assertThat(pending(id)).isFalse()
        assertThat(gateway.cancelCalls(id)).isEqualTo(2)
        assertThat(payment(id).status).isEqualTo(PaymentStatus.FAILED)
    }

    @Test
    fun `거래 없음은 지켜보는 시간이 지난 뒤에만 끝난 것으로 본다`() {
        doThrow(IllegalStateException("연결 끊김")).`when`(gateway).approve(anyRequest())
        val id = requestPayment(FakePaymentGateway.METHOD_APPROVE)
        assertThat(paymentService.approve(userId, id).failureReason).isEqualTo("PG_ERROR")

        check(id)
        assertThat(pending(id)).isTrue()

        makeWatched(id)
        check(id)
        assertThat(pending(id)).isFalse()
        assertThat(atGateway(id)).isEqualTo(PaymentGatewayStatus.NOT_FOUND)
    }

    @Test
    fun `확인할 때가 되지 않은 결제는 조회하지 않는다`() {
        val id = timedOutThenApproved()
        clearInvocations(gateway)

        checkService.checkUnsettled()

        verify(gateway, times(0)).lookup(anyString())
        assertThat(pending(id)).isTrue()
    }

    @Test
    fun `여러 서버가 같은 결제를 동시에 확인해도 조회와 취소는 한 번이다`() {
        val id = timedOutThenApproved()
        makeDue(id)
        clearInvocations(gateway)

        concurrently(10) { checkService.checkUnsettled() }

        verify(gateway, times(1)).lookup(anyString())
        verify(gateway, times(1)).cancel(anyString(), anyString())
        assertThat(atGateway(id)).isEqualTo(PaymentGatewayStatus.CANCELLED)
    }

    @Test
    fun `확인하다가 서버가 죽으면 다른 서버가 유효 시간이 지난 뒤 이어받는다`() {
        val id = timedOutThenApproved()
        makeDue(id)
        // 확인 권한만 잡고 끝내지 못한 상태
        val now = LocalDateTime.now()
        assertThat(checkService.claim(id, now, now.plusMinutes(1))).isTrue()

        checkService.checkUnsettled()
        assertThat(atGateway(id)).isEqualTo(PaymentGatewayStatus.APPROVED)

        check(id)
        assertThat(atGateway(id)).isEqualTo(PaymentGatewayStatus.CANCELLED)
    }

    @Test
    fun `승인 도중 서버가 죽은 결제도 정리된 뒤 PG에 남은 승인이 취소된다`() {
        val id = requestPayment(FakePaymentGateway.METHOD_APPROVE)
        gateway.approve(PaymentApproveRequest(id, "ticketrush-payment-$id", price, FakePaymentGateway.METHOD_APPROVE))
        jdbcTemplate.update("update payments set approval_started_at = localtimestamp - interval '1 hour' where id = ?", id)
        doThrow(IllegalStateException("PG 장애")).doCallRealMethod().`when`(gateway).cancel(anyString(), anyString())

        paymentService.expireStalePayments()

        assertThat(payment(id).failureReason).isEqualTo("APPROVAL_STUCK")
        assertThat(atGateway(id)).isEqualTo(PaymentGatewayStatus.APPROVED)
        check(id)
        assertThat(atGateway(id)).isEqualTo(PaymentGatewayStatus.CANCELLED)
    }

    @Test
    fun `정리 작업이 먼저 실패로 끝낸 결제는 늦게 돌아온 승인으로 확정되지 않는다`() {
        val id = requestPayment(FakePaymentGateway.METHOD_APPROVE)
        // PG 응답을 기다리는 사이에 정리 작업이 이 결제를 멈춘 승인으로 보고 실패 처리한다.
        doAnswer {
            jdbcTemplate.update("update payments set approval_started_at = localtimestamp - interval '1 hour' where id = ?", id)
            paymentService.expireStalePayments()
            it.callRealMethod()
        }.`when`(gateway).approve(anyRequest())

        val result = paymentService.approve(userId, id)

        assertThat(result.status).isEqualTo(PaymentStatus.FAILED)
        assertThat(result.failureReason).isEqualTo("APPROVAL_STUCK")
        assertThat(seatRepository.findById(seatId).get().status).isNotEqualTo(SeatStatus.SOLD)
        check(id)
        assertThat(atGateway(id)).isEqualTo(PaymentGatewayStatus.CANCELLED)
    }

    @Test
    fun `PG 취소가 응답하지 않아도 정해진 시간 안에 돌려주고 좌석은 먼저 풀린다`() {
        var holderDuringCancel: Long? = -1
        doAnswer {
            holderDuringCancel = holder()
            Thread.sleep(5000)
        }.`when`(gateway).cancel(anyString(), anyString())
        val id = requestPayment(FakePaymentGateway.METHOD_TIMEOUT)

        val startedAt = System.nanoTime()
        val response = paymentService.approve(userId, id)

        assertThat((System.nanoTime() - startedAt) / 1_000_000).isLessThan(2000) // 승인 300ms + 취소 300ms
        assertThat(response.status).isEqualTo(PaymentStatus.FAILED)
        assertThat(response.cancelPending).isTrue()
        assertThat(holderDuringCancel).isNull()
    }

    @Test
    fun `조회나 취소가 계속 실패하면 끝내지 않고 남은 수와 가장 오래된 시간을 지표로 보인다`() {
        val id = timedOutThenApproved()
        makeWatched(id)
        doThrow(IllegalStateException("PG 장애")).doCallRealMethod().`when`(gateway).lookup(anyString())
        val errorsBefore = checks("error")
        check(id)
        assertThat(pending(id)).isTrue()

        doThrow(IllegalStateException("PG 장애")).doCallRealMethod().`when`(gateway).cancel(anyString(), anyString())
        check(id)
        assertThat(pending(id)).isTrue()
        assertThat(checks("error") - errorsBefore).isEqualTo(2.0)
        assertThat(gauge("ticketrush.payment.unsettled")).isEqualTo(1.0)
        assertThat(gauge("ticketrush.payment.unsettled.oldest.seconds")).isBetween(3600.0, 3700.0)

        check(id)
        check(id)
        assertThat(pending(id)).isFalse()
        assertThat(gauge("ticketrush.payment.unsettled")).isZero()
        assertThat(gauge("ticketrush.payment.unsettled.oldest.seconds")).isZero()
    }

    @Test
    fun `확인이 너무 오래 걸려 다른 서버가 이어받았으면 결과를 저장하지도 세지도 않는다`() {
        val id = timedOutThenApproved()
        gateway.cancel("ticketrush-payment-$id", "test")
        makeWatched(id)
        // 조회하는 사이 유효 시간이 지나 다른 서버가 권한을 새로 잡은 상태
        doAnswer {
            jdbcTemplate.update("update payments set gateway_next_check_at = localtimestamp + interval '2 hours' where id = ?", id)
            it.callRealMethod()
        }.doCallRealMethod().`when`(gateway).lookup(anyString())
        val settledBefore = checks("settled")

        check(id)

        assertThat(checks("settled")).isEqualTo(settledBefore)
        assertThat(payment(id).gatewayNextCheckAt).isAfter(LocalDateTime.now().plusMinutes(90))
    }

    @Test
    fun `PG가 거절한 것으로 확인되면 지켜보는 시간을 기다리지 않고 끝낸다`() {
        val id = requestPayment(FakePaymentGateway.METHOD_DECLINE)
        gateway.approve(PaymentApproveRequest(id, "ticketrush-payment-$id", price, FakePaymentGateway.METHOD_DECLINE))
        jdbcTemplate.update("update payments set approval_started_at = localtimestamp - interval '1 hour' where id = ?", id)
        paymentService.expireStalePayments()
        assertThat(pending(id)).isTrue()

        check(id)

        assertThat(pending(id)).isFalse()
    }

    @Test
    fun `성공한 결제와 PG가 거절한 결제는 확인 대상이 아니다`() {
        val declined = requestPayment(FakePaymentGateway.METHOD_DECLINE)
        assertThat(paymentService.approve(userId, declined).cancelPending).isFalse()
        val approved = requestPayment(FakePaymentGateway.METHOD_APPROVE)
        assertThat(paymentService.approve(userId, approved).cancelPending).isFalse()

        checkService.checkUnsettled()

        assertThat(atGateway(approved)).isEqualTo(PaymentGatewayStatus.APPROVED)
    }

    private fun checks(result: String): Double =
        meterRegistry.find("ticketrush.payment.gateway.check").tag("result", result).counter()?.count() ?: 0.0

    private fun gauge(name: String): Double = meterRegistry.get(name).gauge().value()

    /** Kotlin의 null 불가 인자에 쓸 수 있는 any(). */
    private fun anyRequest(): PaymentApproveRequest =
        org.mockito.ArgumentMatchers.any(PaymentApproveRequest::class.java) ?: PaymentApproveRequest(0, "", BigDecimal.ZERO, "")

    private fun concurrently(n: Int, task: () -> Unit) {
        val pool = Executors.newFixedThreadPool(n)
        val ready = CountDownLatch(n)
        val start = CountDownLatch(1)
        try {
            val futures = (1..n).map { pool.submit(Callable { ready.countDown(); start.await(); task() }) }
            ready.await(10, TimeUnit.SECONDS)
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}
