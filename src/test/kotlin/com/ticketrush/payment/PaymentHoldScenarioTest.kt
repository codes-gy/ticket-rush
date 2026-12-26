package com.ticketrush.payment

import com.ticketrush.common.exception.ConflictException
import com.ticketrush.concert.domain.Concert
import com.ticketrush.concert.infrastructure.ConcertRepository
import com.ticketrush.payment.application.PaymentService
import com.ticketrush.payment.application.gateway.FakePaymentGateway
import com.ticketrush.payment.domain.PaymentStatus
import com.ticketrush.queue.application.QueueService
import com.ticketrush.queue.infrastructure.QueueRedisKeys
import com.ticketrush.reservation.application.ReservationService
import com.ticketrush.seat.application.hold.RedisSeatHoldStrategy
import com.ticketrush.seat.application.hold.SeatHoldProperties
import com.ticketrush.seat.application.hold.SeatHoldService
import com.ticketrush.seat.application.hold.SeatHoldStrategy
import com.ticketrush.seat.application.stream.SeatChangePublisher
import com.ticketrush.seat.domain.Seat
import com.ticketrush.seat.domain.SeatGrade
import com.ticketrush.seat.domain.SeatStatus
import com.ticketrush.seat.infrastructure.SeatRepository
import com.ticketrush.user.domain.User
import com.ticketrush.user.infrastructure.UserRepository
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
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

/** 결제와 선점이 어긋나는 순서들. 같은 시나리오를 redis, db 전략에서 각각 실행한다. 실제 PostgreSQL/Redis가 필요하다. */
abstract class PaymentHoldScenarioTest {
    @Autowired lateinit var paymentService: PaymentService
    @Autowired lateinit var fakeGateway: FakePaymentGateway
    @Autowired lateinit var reservationService: ReservationService
    @Autowired lateinit var seatHoldService: SeatHoldService
    @Autowired lateinit var queueService: QueueService
    @Autowired lateinit var seatHoldProperties: SeatHoldProperties
    @Autowired lateinit var meterRegistry: MeterRegistry
    @Autowired lateinit var seatChangePublisher: SeatChangePublisher
    @Autowired lateinit var concertRepository: ConcertRepository
    @Autowired lateinit var seatRepository: SeatRepository
    @Autowired lateinit var userRepository: UserRepository
    @Autowired lateinit var redisTemplate: RedisTemplate<String, String>
    @Autowired lateinit var jdbcTemplate: JdbcTemplate

    private val price = BigDecimal("150000")
    private var concertId = 0L
    private var seatId = 0L
    private var userId = 0L

    @BeforeEach
    fun setUp() {
        val concert = concertRepository.save(
            Concert(
                title = "pay-hold-test", artist = "a", venue = "v",
                performedAt = LocalDateTime.now().plusDays(30),
                ticketOpenAt = LocalDateTime.now().minusMinutes(1),
            ),
        )
        concertId = concert.id!!
        seatId = seatRepository.save(
            Seat(concert = concert, section = "H", row = "1", number = 1, grade = SeatGrade.VIP, price = price),
        ).id!!
        userId = newUser()
    }

    private fun newUser(): Long =
        userRepository.save(User(email = "ph-${UUID.randomUUID()}@example.com", password = "x", name = "u")).id!!

    private fun admit(user: Long): String {
        val token = UUID.randomUUID().toString()
        redisTemplate.opsForValue().set(QueueRedisKeys.entryTokenKey(token), "$concertId:$user", Duration.ofMinutes(5))
        return token
    }

    private fun hold(user: Long = userId) = seatHoldService.hold(seatId, user, admit(user))

    private fun holder() = seatHoldService.holderOf(seatHoldService.findTarget(seatId))

    private fun requestPayment(method: String = FakePaymentGateway.METHOD_APPROVE) =
        paymentService.request(userId, seatId, price, method, "idem-${UUID.randomUUID()}").paymentId

    private fun makeOld(paymentId: Long) =
        jdbcTemplate.update("update payments set created_at = created_at - interval '1 hour' where id = ?", paymentId)

    @Test
    fun `옛 결제가 EXPIRED로 정리돼도 같은 사용자가 새로 잡은 선점은 남는다`() {
        hold()
        val old = requestPayment()
        seatHoldService.release(seatId, userId)
        hold()
        val current = requestPayment()
        makeOld(old)

        paymentService.expireStalePayments()

        assertThat(paymentService.approve(userId, old).failureReason).isEqualTo("EXPIRED")
        assertThat(holder()).isEqualTo(userId)
        assertThat(paymentService.approve(userId, current).status).isEqualTo(PaymentStatus.SUCCESS)
    }

    @Test
    fun `옛 선점으로 만든 결제는 새 선점으로 승인되지 않고 새 선점도 풀지 않는다`() {
        hold()
        val old = requestPayment()
        seatHoldService.release(seatId, userId)
        hold()

        val result = paymentService.approve(userId, old)

        assertThat(result.failureReason).isEqualTo("HOLD_EXPIRED")
        assertThat(fakeGateway.approveCalls(old)).isZero()
        assertThat(holder()).isEqualTo(userId)
    }

    @Test
    fun `승인이 PG를 기다리는 동안에는 본인도 선점을 풀 수 없고, 끝나면 풀린다`() {
        hold()
        val payment = requestPayment(FakePaymentGateway.METHOD_TIMEOUT) // PG가 응답하지 않아 gateway-timeout(700ms) 동안 기다린다
        val pool = Executors.newSingleThreadExecutor()
        try {
            val approval = pool.submit(Callable { paymentService.approve(userId, payment) })
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (fakeGateway.approveCalls(payment) == 0 && System.nanoTime() < deadline) Thread.sleep(5)

            assertThatThrownBy { seatHoldService.release(seatId, userId) }.isInstanceOf(ConflictException::class.java)
            assertThatThrownBy { hold(newUser()) }.isInstanceOf(ConflictException::class.java)
            assertThat(approval.isDone).isFalse()

            assertThat(approval.get(10, TimeUnit.SECONDS).status).isEqualTo(PaymentStatus.FAILED)
        } finally {
            pool.shutdownNow()
        }
        // 다시 선점하면 앞선 승인 표시가 남아 있지 않아 바로 풀 수 있다.
        hold()
        seatHoldService.release(seatId, userId)
        assertThat(holder()).isNull()
    }

    @Test
    fun `승인과 해제와 다른 사용자의 선점이 겹쳐도 선점에 성공한 다른 사용자가 좌석을 잃지 않는다`() {
        val other = newUser()
        repeat(30) { round ->
            setUp()
            hold()
            val payment = requestPayment()
            val token = admit(other)

            val results = concurrently(
                { paymentService.approve(userId, payment).status },
                { runCatching { seatHoldService.release(seatId, userId) }.isSuccess },
                {
                    (1..20).any {
                        try {
                            seatHoldService.hold(seatId, other, token)
                            true
                        } catch (e: ConflictException) {
                            false
                        }
                    }
                },
            )

            val sold = seatRepository.findById(seatId).get().status == SeatStatus.SOLD
            assertThat(sold).isEqualTo(results[0] == PaymentStatus.SUCCESS)
            assertThat(sold && results[2] == true).describedAs("round $round $results").isFalse()
            if (results[2] == true) assertThat(holder()).isEqualTo(other)
        }
    }

    @Test
    fun `좌석 상태를 읽은 뒤 다른 사용자의 확정이 끝나면 선점하지 못하고 선점도 남지 않는다`() {
        val buyer = newUser()
        hold(buyer)
        // 판매 여부를 읽은 다음, 선점을 시도하기 직전에 구매자의 확정이 커밋되고 선점까지 풀린 순서를 만든다.
        val strategy = seatHoldService.strategy
        val racing = SeatHoldService(
            seatRepository, queueService, seatHoldProperties,
            listOf(
                object : SeatHoldStrategy by strategy {
                    override fun hold(concertId: Long, seatId: Long, userId: Long, ttl: Duration): LocalDateTime? {
                        reservationService.confirm(buyer, seatId)
                        return strategy.hold(concertId, seatId, userId, ttl)
                    }
                },
            ),
            meterRegistry, seatChangePublisher,
        )

        assertThatThrownBy { racing.hold(seatId, userId, admit(userId)) }.isInstanceOf(ConflictException::class.java)

        assertThat(holder()).isNull()
        assertThat(seatRepository.findById(seatId).get().status).isEqualTo(SeatStatus.SOLD)
    }

    @Test
    fun `배포 전에 만든 고유 값 없는 결제와 선점도 승인되고 해제된다`() {
        makeLegacyHold()
        val payment = requestPayment()
        assertThat(jdbcTemplate.queryForObject("select hold_id from payments where id = ?", String::class.java, payment)).isNull()
        hold() // 이미 본인이 선점 중이면 그대로 성공한다
        assertThat(paymentService.approve(userId, payment).status).isEqualTo(PaymentStatus.SUCCESS)
        assertThat(holder()).isNull()

        setUp()
        makeLegacyHold()
        seatHoldService.release(seatId, userId)
        assertThat(holder()).isNull()
    }

    @Test
    fun `고유 값 없는 옛 결제가 정리돼도 배포 뒤에 새로 잡은 선점은 남는다`() {
        makeLegacyHold()
        val old = requestPayment()
        seatHoldService.release(seatId, userId)
        hold()
        makeOld(old)

        paymentService.expireStalePayments()

        assertThat(paymentService.approve(userId, old).failureReason).isEqualTo("EXPIRED")
        assertThat(holder()).isEqualTo(userId)
    }

    /** 이전 버전이 남긴 선점: Redis 값은 userId뿐이고, DB 행에는 hold_id가 없다. */
    private fun makeLegacyHold() {
        if (seatHoldService.strategy.name == RedisSeatHoldStrategy.NAME) {
            redisTemplate.opsForValue().set(RedisSeatHoldStrategy.key(concertId, seatId), "$userId", Duration.ofMinutes(5))
        } else {
            jdbcTemplate.update(
                "update seats set status = 'HELD', held_by_user_id = ?, hold_expires_at = ? where id = ?",
                userId, LocalDateTime.now().plusMinutes(5), seatId,
            )
        }
    }

    private fun concurrently(vararg tasks: () -> Any?): List<Any?> {
        val pool = Executors.newFixedThreadPool(tasks.size)
        val ready = CountDownLatch(tasks.size)
        val start = CountDownLatch(1)
        try {
            val futures = tasks.map { task ->
                pool.submit(Callable { ready.countDown(); start.await(); task() })
            }
            ready.await(10, TimeUnit.SECONDS)
            start.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}

@SpringBootTest(
    properties = [
        "seat-hold.strategy=redis", "payment.gateway-timeout=700ms", "payment.fake.timeout-delay=2s",
        "payment.stale-sweep-interval-ms=3600000",
    ],
)
class RedisPaymentHoldTest : PaymentHoldScenarioTest()

@SpringBootTest(
    properties = [
        "seat-hold.strategy=db", "payment.gateway-timeout=700ms", "payment.fake.timeout-delay=2s",
        "payment.stale-sweep-interval-ms=3600000",
    ],
)
class DbPaymentHoldTest : PaymentHoldScenarioTest()
