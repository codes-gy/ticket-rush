package com.ticketrush.seat.hold

import com.ticketrush.common.exception.ConflictException
import com.ticketrush.common.exception.ForbiddenException
import com.ticketrush.concert.domain.Concert
import com.ticketrush.concert.infrastructure.ConcertRepository
import com.ticketrush.queue.infrastructure.QueueRedisKeys
import com.ticketrush.reservation.application.ReservationCancelService
import com.ticketrush.reservation.application.ReservationService
import com.ticketrush.reservation.domain.Reservation
import com.ticketrush.reservation.domain.ReservationStatus
import com.ticketrush.reservation.infrastructure.ReservationRepository
import com.ticketrush.seat.application.hold.SeatHoldLimitExceededException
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
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.redis.core.RedisTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionCallback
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
 * 좌석 선점 시나리오. 같은 시나리오를 전략별 하위 클래스(seat-hold.strategy=redis / db)에서 각각 실행한다.
 * 실제 PostgreSQL/Redis가 필요하다 (로컬: docker compose up -d, CI: 서비스 컨테이너).
 */
abstract class SeatHoldScenarioTest {
    @Autowired lateinit var seatHoldService: SeatHoldService
    @Autowired lateinit var reservationService: ReservationService
    @Autowired lateinit var reservationCancelService: ReservationCancelService
    @Autowired lateinit var concertRepository: ConcertRepository
    @Autowired lateinit var seatRepository: SeatRepository
    @Autowired lateinit var userRepository: UserRepository
    @Autowired lateinit var reservationRepository: ReservationRepository
    @Autowired lateinit var redisTemplate: RedisTemplate<String, String>
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    abstract val expectedStrategy: String

    protected var concertId: Long = 0
    private var seatId: Long = 0

    @BeforeEach
    fun setUp() {
        assertThat(seatHoldService.strategy.name).isEqualTo(expectedStrategy)
        val concert = concertRepository.save(
            Concert(
                title = "hold-test",
                artist = "a",
                venue = "v",
                performedAt = LocalDateTime.now().plusDays(30),
                ticketOpenAt = LocalDateTime.now().minusMinutes(1),
            ),
        )
        concertId = concert.id!!
        seatId = seatRepository.save(
            Seat(concert = concert, section = "A", row = "1", number = 1, grade = SeatGrade.VIP, price = BigDecimal("150000")),
        ).id!!
    }

    /** 대기열을 통과했을 때와 같은 역방향 키(queue:entry-token:{token} = "concertId:userId")를 만든다. */
    private fun admit(userId: Long, concert: Long = concertId): String {
        val token = UUID.randomUUID().toString()
        redisTemplate.opsForValue().set(QueueRedisKeys.entryTokenKey(token), "$concert:$userId", Duration.ofMinutes(5))
        return token
    }

    protected fun newUser(): Long =
        userRepository.save(User(email = "hold-${UUID.randomUUID()}@example.com", password = "x", name = "u")).id!!

    @Test
    fun `같은 좌석에 동시 요청 1000건이면 정확히 1건만 성공하고 선점자는 한 명뿐이다`() {
        val requests = 1000
        val userIds = (1L..requests).map { 1_000_000L + it }
        val tokens = userIds.associateWith { admit(it) }
        val pool = Executors.newFixedThreadPool(200)
        val ready = CountDownLatch(requests)
        val start = CountDownLatch(1)
        try {
            val futures = userIds.map { userId ->
                pool.submit(
                    Callable {
                        ready.countDown()
                        start.await()
                        try {
                            seatHoldService.hold(seatId, userId, tokens[userId])
                            "SUCCESS:$userId"
                        } catch (e: ConflictException) {
                            "CONFLICT"
                        } catch (e: Exception) {
                            "ERROR:${e.javaClass.simpleName}:${e.message}"
                        }
                    },
                )
            }
            ready.await(30, TimeUnit.SECONDS)
            val startedAt = System.nanoTime()
            start.countDown()
            val results = futures.map { it.get(60, TimeUnit.SECONDS) }
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

            val successes = results.filter { it.startsWith("SUCCESS") }
            val errors = results.filter { it.startsWith("ERROR") }
            println("[$expectedStrategy] 동시 선점 ${requests}건: 성공 ${successes.size}, 충돌(409) ${results.count { it == "CONFLICT" }}, 오류 ${errors.size}, 소요 ${elapsedMs}ms")

            assertThat(errors).isEmpty()
            assertThat(successes).hasSize(1)
            val winner = successes.single().substringAfter(":").toLong()
            // 중복 0건: 저장소에 남은 선점자도 성공 응답을 받은 그 한 명뿐이다.
            assertThat(seatHoldService.holderOf(seatHoldService.findTarget(seatId))).isEqualTo(winner)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `입장 토큰이 없거나 남의 토큰이거나 다른 콘서트 토큰이면 403이다`() {
        assertThatThrownBy { seatHoldService.hold(seatId, 1, null) }.isInstanceOf(ForbiddenException::class.java)
        assertThatThrownBy { seatHoldService.hold(seatId, 1, "nope") }.isInstanceOf(ForbiddenException::class.java)
        assertThatThrownBy { seatHoldService.hold(seatId, 1, admit(2)) }.isInstanceOf(ForbiddenException::class.java)
        assertThatThrownBy { seatHoldService.hold(seatId, 1, admit(1, concert = concertId + 10_000)) }
            .isInstanceOf(ForbiddenException::class.java)
        assertThat(seatHoldService.holderOf(seatHoldService.findTarget(seatId))).isNull()
    }

    @Test
    fun `같은 사용자가 다시 선점하면 성공하고 만료 시각은 늘어나지 않는다`() {
        val token = admit(1)
        val first = seatHoldService.hold(seatId, 1, token)
        Thread.sleep(20)
        val again = seatHoldService.hold(seatId, 1, token)

        assertThat(again.expiresAt).isBeforeOrEqualTo(first.expiresAt.plusNanos(5_000_000))
        assertThatThrownBy { seatHoldService.hold(seatId, 2, admit(2)) }.isInstanceOf(ConflictException::class.java)
    }

    @Test
    fun `선점이 만료되면 다른 사용자가 선점할 수 있다`() {
        val strategy = seatHoldService.strategy
        assertThat(strategy.hold(concertId, seatId, 1, Duration.ofMillis(300))).isNotNull()
        assertThat(strategy.hold(concertId, seatId, 2, Duration.ofMinutes(5))).isNull()

        Thread.sleep(600)

        assertThat(strategy.holderOf(concertId, seatId)).isNull()
        assertThat(strategy.hold(concertId, seatId, 2, Duration.ofMinutes(5))).isNotNull()
        assertThat(strategy.holderOf(concertId, seatId)).isEqualTo(2)
    }

    @Test
    fun `선점은 본인만 해제할 수 있다`() {
        seatHoldService.hold(seatId, 1, admit(1))

        assertThatThrownBy { seatHoldService.release(seatId, 2) }.isInstanceOf(ConflictException::class.java)
        assertThat(seatHoldService.holderOf(seatHoldService.findTarget(seatId))).isEqualTo(1)

        seatHoldService.release(seatId, 1)
        assertThat(seatHoldService.holderOf(seatHoldService.findTarget(seatId))).isNull()
        seatHoldService.hold(seatId, 2, admit(2))
    }

    @Test
    fun `선점한 사용자만 예약을 확정할 수 있고, 확정된 좌석은 다시 선점할 수 없다`() {
        val holder = newUser()
        val other = newUser()
        seatHoldService.hold(seatId, holder, admit(holder))

        assertThatThrownBy { reservationService.confirm(other, seatId) }.isInstanceOf(ForbiddenException::class.java)

        val reservation = reservationService.confirm(holder, seatId)

        assertThat(reservation.status).isEqualTo(ReservationStatus.CONFIRMED)
        assertThat(seatRepository.findById(seatId).get().status).isEqualTo(SeatStatus.SOLD)
        assertThat(seatHoldService.holderOf(seatHoldService.findTarget(seatId))).isNull() // 확정 후 선점 해제
        assertThatThrownBy { seatHoldService.hold(seatId, other, admit(other)) }.isInstanceOf(ConflictException::class.java)
        assertThat(reservationRepository.countBySeatId(seatId)).isEqualTo(1)
    }

    @Test
    fun `선점 상태와 DB가 어긋나도 같은 좌석의 두 번째 유효 예약은 유니크 제약에서 막힌다`() {
        // 어긋난 상태를 만든다: 좌석은 AVAILABLE인데 이미 유효 예약이 있다 (예: 장애 복구 중 수동 처리 실수).
        val first = newUser()
        val second = newUser()
        reservationRepository.saveAndFlush(
            Reservation(
                user = userRepository.getReferenceById(first),
                seat = seatRepository.getReferenceById(seatId),
                concert = concertRepository.getReferenceById(concertId),
                status = ReservationStatus.CONFIRMED,
                activeSeatId = seatId,
            ),
        )
        seatHoldService.hold(seatId, second, admit(second))

        assertThatThrownBy { reservationService.confirm(second, seatId) }
            .isInstanceOf(DataIntegrityViolationException::class.java)

        assertThat(reservationRepository.countBySeatId(seatId)).isEqualTo(1)
        assertThat(seatRepository.findById(seatId).get().status).isNotEqualTo(SeatStatus.SOLD) // 트랜잭션 롤백
    }

    protected fun newSeats(count: Int): List<Long> = (1..count).map {
        seatRepository.save(
            Seat(
                concert = concertRepository.getReferenceById(concertId),
                section = "L", row = "1", number = it, grade = SeatGrade.R, price = BigDecimal("1000"),
            ),
        ).id!!
    }

    /** 좌석마다 동시에 선점을 시도하고 성공한 좌석만 돌려준다. 한도 초과(409)가 아닌 오류는 그대로 던진다. */
    private fun holdConcurrently(userId: Long, seatIds: List<Long>, before: () -> Unit = {}): List<Long> {
        val token = admit(userId)
        val pool = Executors.newFixedThreadPool(seatIds.size + 1)
        val start = CountDownLatch(1)
        try {
            val other = pool.submit { start.await(); before() }
            val futures = seatIds.map { id ->
                pool.submit(
                    Callable {
                        start.await()
                        try {
                            seatHoldService.hold(id, userId, token)
                            id
                        } catch (e: SeatHoldLimitExceededException) {
                            null
                        }
                    },
                )
            }
            start.countDown()
            other.get(30, TimeUnit.SECONDS)
            return futures.mapNotNull { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `한 사용자가 서로 다른 좌석 20개를 동시에 선점해도 공연당 4개까지만 성공한다`() {
        val seats = newSeats(20)
        val user = newUser()

        val held = holdConcurrently(user, seats)

        assertThat(held).hasSize(4)
        assertThat(seats.filter { seatHoldService.holderOf(seatHoldService.findTarget(it)) == user }).hasSameElementsAs(held)
        // 한도에 걸린 좌석은 다른 사용자가 바로 선점할 수 있고, 이미 선점한 좌석을 다시 요청하면 그대로 성공한다.
        seatHoldService.hold((seats - held.toSet()).first(), 2, admit(2))
        seatHoldService.hold(held.first(), user, admit(user))
    }

    @Test
    fun `해제하거나 만료되면 선점 수가 줄고 다른 공연의 선점은 세지 않는다`() {
        val seats = newSeats(6)
        val user = newUser()
        val token = admit(user)
        seats.take(3).forEach { seatHoldService.hold(it, user, token) }
        assertThat(seatHoldService.strategy.hold(concertId, seats[3], user, Duration.ofMillis(300))).isNotNull()
        assertThatThrownBy { seatHoldService.hold(seats[4], user, token) }.isInstanceOf(SeatHoldLimitExceededException::class.java)

        Thread.sleep(600) // seats[3] 만료
        seatHoldService.hold(seats[4], user, token)
        assertThatThrownBy { seatHoldService.hold(seats[5], user, token) }.isInstanceOf(SeatHoldLimitExceededException::class.java)

        seatHoldService.release(seats[0], user)
        seatHoldService.hold(seats[5], user, token)

        setUp() // 새 공연
        seatHoldService.hold(seatId, user, admit(user))
    }

    @Test
    fun `확정한 좌석은 계속 세고 취소하면 줄어든다`() {
        val seats = newSeats(6)
        val user = newUser()
        val token = admit(user)
        seats.take(4).forEach { seatHoldService.hold(it, user, token) }
        val reservation = reservationService.confirm(user, seats[0])
        assertThatThrownBy { seatHoldService.hold(seats[4], user, token) }.isInstanceOf(SeatHoldLimitExceededException::class.java)

        reservationCancelService.cancel(user, reservation.id)

        seatHoldService.hold(seats[4], user, token)
        assertThatThrownBy { seatHoldService.hold(seats[5], user, token) }.isInstanceOf(SeatHoldLimitExceededException::class.java)
    }

    @Test
    fun `확정하는 순간에 선점을 몰아 요청해도 확정한 좌석까지 합쳐 4개를 넘지 않는다`() {
        repeat(10) { round ->
            setUp()
            val seats = newSeats(12)
            val user = newUser()
            val token = admit(user)
            seats.take(3).forEach { seatHoldService.hold(it, user, token) }

            holdConcurrently(user, seats.drop(3)) { reservationService.confirm(user, seats[0]) }

            val held = seats.count { seatHoldService.holderOf(seatHoldService.findTarget(it)) == user }
            val sold = seats.count { seatHoldService.findTarget(it).status == SeatStatus.SOLD }
            assertThat(sold).isEqualTo(1)
            assertThat(held + sold).describedAs("round $round").isEqualTo(4)
        }
    }

    @Test
    fun `확정 도중에 선점이 만료되어 다른 사용자가 선점하는 일은 없다`() {
        val holder = newUser()
        val other = newUser()
        val strategy = seatHoldService.strategy
        // 만료 직전에 확정을 시작한 상황: 선점자 확인은 통과했지만 DB 트랜잭션 전에 원래 TTL이 지난다.
        assertThat(strategy.hold(concertId, seatId, holder, Duration.ofMillis(500))).isNotNull()

        var otherHold: LocalDateTime? = null
        val racingTx = object : TransactionTemplate(transactionManager) {
            override fun <T : Any?> execute(action: TransactionCallback<T>): T? {
                Thread.sleep(800) // 원래 선점 TTL(500ms)이 지난다
                otherHold = strategy.hold(concertId, seatId, other, Duration.ofMinutes(5))
                return super.execute(action)
            }
        }
        val racingService = ReservationService(
            reservationRepository, seatRepository, concertRepository, userRepository, seatHoldService, racingTx,
        )

        val confirmed = runCatching { racingService.confirm(holder, seatId) }

        // 확정이 성공했다면 그 사이 다른 사용자는 선점에 성공하지 못했어야 한다 (선점 보장이 확정 끝까지 유지).
        if (confirmed.isSuccess) {
            assertThat(otherHold).describedAs("확정 중 다른 사용자의 선점 성공").isNull()
        } else {
            assertThat(strategy.holderOf(concertId, seatId)).isEqualTo(other)
            assertThat(seatRepository.findById(seatId).get().status).isNotEqualTo(SeatStatus.SOLD)
        }
    }
}
