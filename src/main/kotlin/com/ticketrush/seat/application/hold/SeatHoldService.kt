package com.ticketrush.seat.application.hold

import com.ticketrush.common.exception.ConflictException
import com.ticketrush.common.exception.NotFoundException
import com.ticketrush.queue.application.QueueService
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
 * 3. 전략으로 선점 시도 — 같은 좌석 동시 요청 중 하나만 성공, 나머지는 409
 */
@Service
class SeatHoldService(
    private val seatRepository: SeatRepository,
    private val queueService: QueueService,
    private val properties: SeatHoldProperties,
    strategies: List<SeatHoldStrategy>,
    private val meterRegistry: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    val strategy: SeatHoldStrategy = strategies.firstOrNull { it.name == properties.strategy }
        ?: throw IllegalStateException(
            "알 수 없는 seat-hold.strategy=${properties.strategy} (가능한 값: ${strategies.joinToString { it.name }})",
        )

    /** 선점 결과 지표 ticketrush_seat_hold_total{result=success|conflict|sold, strategy}. */
    private val holdSuccess = holdCounter("success")
    private val holdConflict = holdCounter("conflict")
    private val holdSold = holdCounter("sold")

    private fun holdCounter(result: String): Counter =
        Counter.builder("ticketrush.seat.hold").description("좌석 선점 시도 결과")
            .tag("result", result).tag("strategy", strategy.name).register(meterRegistry)

    fun hold(seatId: Long, userId: Long, entryToken: String?): SeatHoldResponse {
        val target = findTarget(seatId)
        if (target.status == SeatStatus.SOLD) {
            holdSold.increment()
            throw ConflictException("이미 판매된 좌석입니다. (seatId=$seatId)")
        }
        queueService.verifyEntryToken(target.concertId, userId, entryToken)

        val expiresAt = strategy.hold(target.concertId, seatId, userId, properties.ttl)
        if (expiresAt == null) {
            holdConflict.increment()
            throw ConflictException("다른 사용자가 선점 중인 좌석입니다. (seatId=$seatId)")
        }
        holdSuccess.increment()
        return SeatHoldResponse(seatId = seatId, concertId = target.concertId, userId = userId, expiresAt = expiresAt)
    }

    fun release(seatId: Long, userId: Long) {
        val target = findTarget(seatId)
        if (!strategy.release(target.concertId, seatId, userId)) {
            throw ConflictException("본인이 선점한 좌석이 아니거나 선점이 이미 만료되었습니다. (seatId=$seatId)")
        }
    }

    /** 확정 직전 선점 확인 + 연장 ([SeatHoldStrategy.claimForConfirm]). 선점자가 아니면 false. */
    fun claimForConfirm(target: SeatHoldTarget, userId: Long): Boolean =
        strategy.claimForConfirm(target.concertId, target.seatId, userId, properties.confirmWindow)

    fun holderOf(target: SeatHoldTarget): Long? = strategy.holderOf(target.concertId, target.seatId)

    fun heldSeatIds(concertId: Long, seats: List<Seat>): Set<Long> = strategy.heldSeatIds(concertId, seats)

    fun findTarget(seatId: Long): SeatHoldTarget =
        seatRepository.findHoldTarget(seatId) ?: throw NotFoundException("존재하지 않는 좌석입니다. (id=$seatId)")

    /** 만료된 선점 정리 (DB 전략만 해당, Redis 전략은 TTL이 처리하므로 아무것도 하지 않는다). */
    @Scheduled(fixedDelayString = "\${seat-hold.expiry-sweep-interval-ms:10000}")
    fun releaseExpired() {
        val released = strategy.releaseExpired()
        if (released > 0) log.info("만료된 좌석 선점 {}건 해제", released)
    }
}
