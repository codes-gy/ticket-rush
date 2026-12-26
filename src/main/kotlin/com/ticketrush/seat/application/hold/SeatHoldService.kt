package com.ticketrush.seat.application.hold

import com.ticketrush.common.exception.ConflictException
import com.ticketrush.common.exception.NotFoundException
import com.ticketrush.queue.application.QueueService
import com.ticketrush.seat.application.stream.SeatChangePublisher
import com.ticketrush.seat.domain.Seat
import com.ticketrush.seat.domain.SeatStatus
import com.ticketrush.seat.infrastructure.SeatHoldTarget
import com.ticketrush.seat.infrastructure.SeatRepository
import com.ticketrush.seat.presentation.SeatHoldResponse
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

/**
 * 좌석 선점 흐름(PLANNING.md 4.3). 동시성 제어 자체는 설정으로 고른 [SeatHoldStrategy]에 맡긴다.
 *
 * 1. 좌석 존재/판매 여부 확인 (SOLD면 409)
 * 2. 대기열 입장 토큰 확인 — 그 콘서트 대기열을 통과한 본인만 선점 가능 (아니면 403)
 * 3. 전략으로 선점 시도 — 같은 좌석 동시 요청 중 하나만 성공, 나머지는 409. 1인당 선점 수를 넘어도 409
 * 4. 선점한 뒤 판매 여부를 다시 확인 (1과 3 사이에 다른 사용자의 확정이 끝났으면 풀고 409)
 * 5. 상태가 바뀌었으면 (커밋 뒤에) 구독자에게 알린다 ([SeatChangePublisher])
 */
@Service
class SeatHoldService(
    private val seatRepository: SeatRepository,
    private val queueService: QueueService,
    private val properties: SeatHoldProperties,
    strategies: List<SeatHoldStrategy>,
    private val meterRegistry: MeterRegistry,
    private val seatChangePublisher: SeatChangePublisher,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    val strategy: SeatHoldStrategy = strategies.firstOrNull { it.name == properties.strategy }
        ?: throw IllegalStateException(
            "알 수 없는 seat-hold.strategy=${properties.strategy} (가능한 값: ${strategies.joinToString { it.name }})",
        )

    init {
        require(properties.maxPerUser >= 1) { "seat-hold.max-per-user는 1 이상이어야 합니다. (${properties.maxPerUser})" }
    }

    /** 선점 결과 지표 ticketrush_seat_hold_total{result=success|conflict|sold|limit, strategy}. */
    private val holdSuccess = holdCounter("success")
    private val holdConflict = holdCounter("conflict")
    private val holdSold = holdCounter("sold")
    private val holdLimit = holdCounter("limit")

    private fun holdCounter(result: String): Counter =
        Counter.builder("ticketrush.seat.hold").description("좌석 선점 시도 결과")
            .tag("result", result).tag("strategy", strategy.name).register(meterRegistry)

    fun hold(seatId: Long, userId: Long, entryToken: String?): SeatHoldResponse {
        val target = findTarget(seatId)
        if (target.status == SeatStatus.SOLD) throw alreadySold(seatId)
        queueService.verifyEntryToken(target.concertId, userId, entryToken)

        val expiresAt = try {
            strategy.hold(target.concertId, seatId, userId, properties.ttl)
        } catch (e: SeatHoldLimitExceededException) {
            holdLimit.increment()
            throw e
        }
        if (expiresAt == null) {
            holdConflict.increment()
            throw ConflictException("다른 사용자가 선점 중인 좌석입니다. (seatId=$seatId)")
        }
        // 구매자의 선점은 확정이 커밋된 뒤에 풀린다. 그 자리를 이어 잡았다면 여기서는 반드시 SOLD가 보인다.
        if (findTarget(seatId).status == SeatStatus.SOLD) {
            strategy.release(target.concertId, seatId, userId)
            throw alreadySold(seatId)
        }
        holdSuccess.increment()
        seatChangePublisher.publish(target.concertId, listOf(seatId))
        return SeatHoldResponse(seatId = seatId, concertId = target.concertId, userId = userId, expiresAt = expiresAt)
    }

    private fun alreadySold(seatId: Long): ConflictException {
        holdSold.increment()
        return ConflictException("이미 판매된 좌석입니다. (seatId=$seatId)")
    }

    fun release(seatId: Long, userId: Long) {
        val target = findTarget(seatId)
        when (strategy.release(target.concertId, seatId, userId)) {
            ReleaseResult.RELEASED -> Unit
            ReleaseResult.NOT_HOLDER -> throw ConflictException("본인이 선점한 좌석이 아니거나 선점이 이미 만료되었습니다. (seatId=$seatId)")
            ReleaseResult.CONFIRMING -> throw ConflictException("결제 승인을 처리하고 있어 선점을 풀 수 없습니다. (seatId=$seatId)")
        }
        seatChangePublisher.publish(target.concertId, listOf(seatId))
    }

    /** 결제가 끝난 뒤(성공, 실패 모두) 그 결제의 선점을 정리한다. 이미 풀렸거나 새 선점으로 바뀌었으면 건드리지 않는다. 판매됐을 수 있으므로 항상 알린다. */
    fun releaseAfterPayment(target: SeatHoldTarget, hold: SeatHold) {
        strategy.releaseHold(target.concertId, target.seatId, hold)
        seatChangePublisher.publish(target.concertId, listOf(target.seatId))
    }

    /** 확정 직전 선점 확인 + 연장 ([SeatHoldStrategy.claimForConfirm]). 같은 선점이 아니면 false. */
    fun claimForConfirm(target: SeatHoldTarget, hold: SeatHold): Boolean =
        strategy.claimForConfirm(target.concertId, target.seatId, hold, properties.confirmWindow)

    fun currentHold(target: SeatHoldTarget): SeatHold? = strategy.currentHold(target.concertId, target.seatId)

    fun holderOf(target: SeatHoldTarget): Long? = strategy.holderOf(target.concertId, target.seatId)

    fun heldSeatIds(concertId: Long, seats: List<Seat>): Set<Long> = strategy.heldSeatIds(concertId, seats)

    fun findTarget(seatId: Long): SeatHoldTarget =
        seatRepository.findHoldTarget(seatId) ?: throw NotFoundException("존재하지 않는 좌석입니다. (id=$seatId)")

    /** 만료된 선점을 정리하고 알린다. 여러 서버에서 돌아도 좌석마다 한 서버만 정리한다. */
    @Scheduled(fixedDelayString = "\${seat-hold.expiry-sweep-interval-ms:1000}")
    fun releaseExpired() {
        val released = strategy.releaseExpired()
        released.groupBy({ it.concertId }, { it.seatId }).forEach { (concertId, seatIds) -> seatChangePublisher.publish(concertId, seatIds) }
        if (released.isNotEmpty()) log.info("만료된 좌석 선점 {}건 해제", released.size)
    }
}
