package com.ticketrush.payment

import com.ticketrush.common.exception.BadRequestException
import com.ticketrush.common.exception.ConflictException
import com.ticketrush.common.exception.ForbiddenException
import com.ticketrush.concert.domain.Concert
import com.ticketrush.concert.infrastructure.ConcertRepository
import com.ticketrush.payment.application.PaymentService
import com.ticketrush.payment.application.gateway.FakePaymentGateway
import com.ticketrush.payment.domain.PaymentStatus
import com.ticketrush.payment.infrastructure.PaymentRepository
import com.ticketrush.queue.infrastructure.QueueRedisKeys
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
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.redis.core.RedisTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 선점 -> 결제 요청 -> 결제 승인(가짜 PG) -> 예약 확정 흐름. 실제 PostgreSQL/Redis가 필요하다.
 * PG 타임아웃을 빨리 재현하려고 승인 타임아웃은 300ms, 가짜 PG의 지연 응답은 1초로 줄였다.
 */
@SpringBootTest(
    properties = [
        "payment.gateway-timeout=300ms",
        "payment.fake.timeout-delay=1s",
        "payment.request-ttl=1s",
        "payment.stale-sweep-interval-ms=3600000", // 정리 작업은 테스트에서 직접 부른다
    ],
)
class PaymentFlowTest {
    @Autowired lateinit var paymentService: PaymentService
    @Autowired lateinit var fakeGateway: FakePaymentGateway
    @Autowired lateinit var paymentRepository: PaymentRepository
    @Autowired lateinit var reservationRepository: ReservationRepository
    @Autowired lateinit var seatHoldService: SeatHoldService
    @Autowired lateinit var concertRepository: ConcertRepository
    @Autowired lateinit var seatRepository: SeatRepository
    @Autowired lateinit var userRepository: UserRepository
    @Autowired lateinit var redisTemplate: RedisTemplate<String, String>
    @Autowired lateinit var transactionTemplate: TransactionTemplate

    private val price = BigDecimal("150000")
    private var concertId = 0L
    private var seatId = 0L
    private var userId = 0L

    @BeforeEach
    fun setUp() {
        val concert = concertRepository.save(
            Concert(
                title = "pay-test", artist = "a", venue = "v",
                performedAt = LocalDateTime.now().plusDays(30),
                ticketOpenAt = LocalDateTime.now().minusMinutes(1),
            ),
        )
        concertId = concert.id!!
        seatId = seatRepository.save(
            Seat(concert = concert, section = "P", row = "1", number = 1, grade = SeatGrade.VIP, price = price),
        ).id!!
        userId = newUser()
    }

    private fun newUser(): Long =
        userRepository.save(User(email = "pay-${UUID.randomUUID()}@example.com", password = "x", name = "u")).id!!

    private fun holdSeat(user: Long = userId) {
        val token = UUID.randomUUID().toString()
        redisTemplate.opsForValue().set(QueueRedisKeys.entryTokenKey(token), "$concertId:$user", Duration.ofMinutes(5))
        seatHoldService.hold(seatId, user, token)
    }

    private fun key() = "idem-${UUID.randomUUID()}"

    @Test
    fun `결제 승인에 성공하면 좌석은 SOLD, 예약은 CONFIRMED가 되고 선점이 풀린다`() {
        holdSeat()
        val requested = paymentService.request(userId, seatId, price, FakePaymentGateway.METHOD_APPROVE, key())
        assertThat(requested.status).isEqualTo(PaymentStatus.PENDING)

        val approved = paymentService.approve(userId, requested.paymentId)

        assertThat(approved.status).isEqualTo(PaymentStatus.SUCCESS)
        assertThat(approved.reservationStatus).isEqualTo(ReservationStatus.CONFIRMED)
        assertThat(seatRepository.findById(seatId).get().status).isEqualTo(SeatStatus.SOLD)
        assertThat(seatHoldService.holderOf(seatHoldService.findTarget(seatId))).isNull()
        assertThat(fakeGateway.approveCalls(requested.paymentId)).isEqualTo(1)
    }

    @Test
    fun `결제 금액이 좌석 가격과 다르면 400이고 결제가 만들어지지 않는다`() {
        holdSeat()
        assertThatThrownBy { paymentService.request(userId, seatId, BigDecimal("1000"), FakePaymentGateway.METHOD_APPROVE, key()) }
            .isInstanceOf(BadRequestException::class.java)
        assertThat(paymentRepository.findAll().none { it.seatId == seatId }).isTrue()
    }

    @Test
    fun `선점하지 않은 사용자는 결제를 요청할 수 없다`() {
        holdSeat()
        val other = newUser()
        assertThatThrownBy { paymentService.request(other, seatId, price, FakePaymentGateway.METHOD_APPROVE, key()) }
            .isInstanceOf(ForbiddenException::class.java)
    }

    @Test
    fun `같은 멱등성 키로 다시 요청하면 같은 결제를 돌려주고, 내용이 다르면 409다`() {
        holdSeat()
        val idem = key()
        val first = paymentService.request(userId, seatId, price, FakePaymentGateway.METHOD_APPROVE, idem)
        val again = paymentService.request(userId, seatId, price, FakePaymentGateway.METHOD_APPROVE, idem)

        assertThat(again.paymentId).isEqualTo(first.paymentId)
        assertThatThrownBy { paymentService.request(userId, seatId, price.add(BigDecimal.ONE), FakePaymentGateway.METHOD_APPROVE, idem) }
            .isInstanceOf(ConflictException::class.java)
    }

    @Test
    fun `같은 멱등성 키로 동시에 20번 요청해도 결제는 하나만 만들어진다`() {
        holdSeat()
        val idem = key()
        val ids = concurrently(20) { paymentService.request(userId, seatId, price, FakePaymentGateway.METHOD_APPROVE, idem).paymentId }

        assertThat(ids.filterIsInstance<Long>().toSet()).hasSize(1)
        assertThat(ids.filterNot { it is Long }).isEmpty()
        assertThat(paymentRepository.findAll().count { it.seatId == seatId }).isEqualTo(1)
    }

    @Test
    fun `결제 승인을 동시에 10번 호출해도 PG 승인은 한 번만 호출된다`() {
        holdSeat()
        val payment = paymentService.request(userId, seatId, price, FakePaymentGateway.METHOD_APPROVE, key())

        val results = concurrently(10) {
            try {
                paymentService.approve(userId, payment.paymentId).status.name
            } catch (e: ConflictException) {
                "IN_PROGRESS"
            }
        }

        assertThat(fakeGateway.approveCalls(payment.paymentId)).isEqualTo(1)
        assertThat(results).contains("SUCCESS")
        assertThat(results.filterNot { it == "SUCCESS" || it == "IN_PROGRESS" }).isEmpty()
        // 끝난 뒤 다시 호출하면 PG를 다시 부르지 않고 같은 결과를 돌려준다.
        assertThat(paymentService.approve(userId, payment.paymentId).status).isEqualTo(PaymentStatus.SUCCESS)
        assertThat(fakeGateway.approveCalls(payment.paymentId)).isEqualTo(1)
        assertThat(reservationRepository.countBySeatId(seatId)).isEqualTo(1)
    }

    @Test
    fun `PG가 결제를 거절하면 결제 FAILED, 예약 CANCELLED, 선점이 풀려 다른 사용자가 선점할 수 있다`() {
        holdSeat()
        val payment = paymentService.request(userId, seatId, price, FakePaymentGateway.METHOD_DECLINE, key())

        val result = paymentService.approve(userId, payment.paymentId)

        assertThat(result.status).isEqualTo(PaymentStatus.FAILED)
        assertThat(result.failureReason).startsWith("DECLINED")
        assertThat(result.reservationStatus).isEqualTo(ReservationStatus.CANCELLED)
        assertThat(seatRepository.findById(seatId).get().status).isNotEqualTo(SeatStatus.SOLD)
        assertThat(seatHoldService.holderOf(seatHoldService.findTarget(seatId))).isNull()
        holdSeat(newUser())
    }

    @Test
    fun `PG 응답이 타임아웃되면 결제를 실패 처리하고 PG에 취소를 보내고 선점을 푼다`() {
        holdSeat()
        val payment = paymentService.request(userId, seatId, price, FakePaymentGateway.METHOD_TIMEOUT, key())

        val startedAt = System.nanoTime()
        val result = paymentService.approve(userId, payment.paymentId)
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertThat(result.status).isEqualTo(PaymentStatus.FAILED)
        assertThat(result.failureReason).isEqualTo("PG_TIMEOUT")
        assertThat(elapsedMs).isLessThan(1000) // PG 지연(1초)을 기다리지 않는다
        assertThat(fakeGateway.cancelCalls(payment.paymentId)).isEqualTo(1)
        assertThat(seatHoldService.holderOf(seatHoldService.findTarget(seatId))).isNull()
        assertThat(seatRepository.findById(seatId).get().status).isNotEqualTo(SeatStatus.SOLD)
    }

    @Test
    fun `승인 전에 선점이 만료됐으면 PG를 부르지 않고 실패 처리한다`() {
        holdSeat()
        val payment = paymentService.request(userId, seatId, price, FakePaymentGateway.METHOD_APPROVE, key())
        seatHoldService.release(seatId, userId) // 만료와 같은 상태

        val result = paymentService.approve(userId, payment.paymentId)

        assertThat(result.status).isEqualTo(PaymentStatus.FAILED)
        assertThat(result.failureReason).isEqualTo("HOLD_EXPIRED")
        assertThat(fakeGateway.approveCalls(payment.paymentId)).isEqualTo(0)
    }

    @Test
    fun `다른 사용자의 결제는 승인할 수 없다`() {
        holdSeat()
        val payment = paymentService.request(userId, seatId, price, FakePaymentGateway.METHOD_APPROVE, key())
        assertThatThrownBy { paymentService.approve(newUser(), payment.paymentId) }.isInstanceOf(ForbiddenException::class.java)
        assertThat(fakeGateway.approveCalls(payment.paymentId)).isEqualTo(0)
    }

    @Test
    fun `승인 요청 없이 request-ttl이 지난 결제는 정리 작업이 EXPIRED로 실패 처리하고 선점을 푼다`() {
        holdSeat()
        val payment = paymentService.request(userId, seatId, price, FakePaymentGateway.METHOD_APPROVE, key())
        Thread.sleep(1200)

        paymentService.expireStalePayments()

        val after = paymentRepository.findById(payment.paymentId).get()
        assertThat(after.status).isEqualTo(PaymentStatus.FAILED)
        assertThat(after.failureReason).isEqualTo("EXPIRED")
        assertThat(seatHoldService.holderOf(seatHoldService.findTarget(seatId))).isNull()
        // 정리된 뒤 승인을 부르면 PG를 부르지 않고 실패 결과를 그대로 돌려준다.
        assertThat(paymentService.approve(userId, payment.paymentId).status).isEqualTo(PaymentStatus.FAILED)
        assertThat(fakeGateway.approveCalls(payment.paymentId)).isEqualTo(0)
    }

    @Test
    fun `승인을 시작한 채 끝나지 않은 결제는 정리 작업이 APPROVAL_STUCK으로 실패 처리한다`() {
        holdSeat()
        val payment = paymentService.request(userId, seatId, price, FakePaymentGateway.METHOD_APPROVE, key())
        // 승인 도중 서버가 죽은 상태: 승인 시작 표시만 남고 결과가 없다.
        transactionTemplate.execute { paymentRepository.markApprovalStarted(payment.paymentId, LocalDateTime.now().minusSeconds(5)) }
        assertThatThrownBy { paymentService.approve(userId, payment.paymentId) }.isInstanceOf(ConflictException::class.java)

        paymentService.expireStalePayments()

        val after = paymentRepository.findById(payment.paymentId).get()
        assertThat(after.status).isEqualTo(PaymentStatus.FAILED)
        assertThat(after.failureReason).isEqualTo("APPROVAL_STUCK")
        assertThat(seatHoldService.holderOf(seatHoldService.findTarget(seatId))).isNull()
    }

    private fun <T> concurrently(n: Int, task: () -> T): List<Any?> {
        val pool = Executors.newFixedThreadPool(n)
        val ready = CountDownLatch(n)
        val start = CountDownLatch(1)
        try {
            val futures = (1..n).map {
                pool.submit(
                    Callable<Any?> {
                        ready.countDown()
                        start.await()
                        try {
                            task()
                        } catch (e: Exception) {
                            "ERROR:${e.javaClass.simpleName}:${e.message}"
                        }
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
