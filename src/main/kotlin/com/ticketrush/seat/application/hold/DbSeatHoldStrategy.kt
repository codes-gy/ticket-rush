package com.ticketrush.seat.application.hold

import com.ticketrush.seat.domain.Seat
import com.ticketrush.seat.domain.SeatStatus
import com.ticketrush.seat.infrastructure.SeatRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.LocalDateTime

/**
 * 비교 기준(baseline) 전략. 별도 락 없이 조건부 UPDATE 한 문장으로 선점한다.
 *
 * `UPDATE seats SET status='HELD', held_by_user_id=?, hold_expires_at=? WHERE id=? AND (status='AVAILABLE' OR
 * (status='HELD' AND hold_expires_at < now))` — 바뀐 행이 1이면 성공, 0이면 이미 누가 선점했거나 판매된 좌석이다.
 * 만료 판단에 쓰는 now는 애플리케이션 시각이다 (여러 인스턴스 사이 시계 오차만큼 만료가 앞뒤로 흔들릴 수 있다).
 */
@Component
class DbSeatHoldStrategy(
    private val seatRepository: SeatRepository,
) : SeatHoldStrategy {
    override val name: String = NAME

    @Transactional
    override fun hold(concertId: Long, seatId: Long, userId: Long, ttl: Duration): LocalDateTime? {
        val now = LocalDateTime.now()
        val expiresAt = now.plus(ttl)
        if (seatRepository.tryHold(seatId, userId, now, expiresAt) == 1) return expiresAt

        // 0행: 다른 사람이 선점했거나, 본인이 이미 선점 중이다. 본인이면 기존 만료 시각을 그대로 돌려준다 (멱등).
        val seat = seatRepository.findById(seatId).orElse(null) ?: return null
        return seat.holdExpiresAt?.takeIf { seat.isActivelyHeldBy(userId, now) }
    }

    @Transactional
    override fun release(concertId: Long, seatId: Long, userId: Long): Boolean =
        seatRepository.releaseHold(seatId, userId) == 1

    @Transactional(readOnly = true)
    override fun holderOf(concertId: Long, seatId: Long): Long? {
        val seat = seatRepository.findById(seatId).orElse(null) ?: return null
        return seat.heldByUserId?.takeIf { seat.isActivelyHeldBy(it, LocalDateTime.now()) }
    }

    override fun heldSeatIds(concertId: Long, seats: List<Seat>): Set<Long> {
        val now = LocalDateTime.now()
        return seats.filter { seat -> seat.heldByUserId?.let { seat.isActivelyHeldBy(it, now) } == true }
            .mapNotNull { it.id }
            .toSet()
    }

    @Transactional
    override fun releaseExpired(): Int = seatRepository.releaseExpiredHolds(LocalDateTime.now())

    private fun Seat.isActivelyHeldBy(userId: Long, now: LocalDateTime): Boolean =
        status == SeatStatus.HELD && heldByUserId == userId && holdExpiresAt?.isAfter(now) == true

    companion object {
        const val NAME = "db"
    }
}
