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
 * 1인당 선점 수는 사용자와 공연별 advisory lock으로 같은 사용자의 요청만 한 줄로 세운 뒤 센다.
 * 만료 판단에 쓰는 now는 애플리케이션 시각이다 (여러 인스턴스 사이 시계 오차만큼 만료가 앞뒤로 흔들릴 수 있다).
 */
@Component
class DbSeatHoldStrategy(
    private val seatRepository: SeatRepository,
    private val properties: SeatHoldProperties,
) : SeatHoldStrategy {
    override val name: String = NAME

    @Transactional
    override fun hold(concertId: Long, seatId: Long, userId: Long, ttl: Duration): LocalDateTime? {
        seatRepository.lockUserHolds("seat-hold:$concertId:$userId")
        val now = LocalDateTime.now()
        val expiresAt = now.plus(ttl)
        if (seatRepository.tryHold(seatId, userId, now, expiresAt) == 1) {
            // 방금 잡은 좌석까지 센다. 넘으면 예외로 트랜잭션을 되돌려 선점을 취소한다.
            if (seatRepository.countHeldAndBought(concertId, userId, now) > properties.maxPerUser) {
                throw SeatHoldLimitExceededException(properties.maxPerUser)
            }
            return expiresAt
        }

        // 0행: 다른 사람이 선점했거나, 본인이 이미 선점 중이다. 본인이면 기존 만료 시각을 그대로 돌려준다 (멱등).
        val seat = seatRepository.findById(seatId).orElse(null) ?: return null
        return seat.holdExpiresAt?.takeIf { seat.isActivelyHeldBy(userId, now) }
    }

    @Transactional
    override fun release(concertId: Long, seatId: Long, userId: Long): Boolean =
        seatRepository.releaseHold(seatId, userId) == 1

    /**
     * `UPDATE ... SET hold_expires_at = :until WHERE id=? AND status='HELD' AND held_by_user_id=? AND hold_expires_at > now
     * AND hold_expires_at < :until` 한 문장으로 확인과 연장을 같이 한다. 0행이면 선점자가 아니거나 이미 [window]보다 오래 남은 경우라,
     * 같은 트랜잭션에서 다시 읽어 구분한다 (남은 시간이 window 이상이면 그 사이 만료될 수 없다).
     */
    @Transactional
    override fun claimForConfirm(concertId: Long, seatId: Long, userId: Long, window: Duration): Boolean {
        val now = LocalDateTime.now()
        if (seatRepository.extendHold(seatId, userId, now, now.plus(window)) == 1) return true
        val seat = seatRepository.findById(seatId).orElse(null) ?: return false
        return seat.isActivelyHeldBy(userId, now)
    }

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
    override fun releaseExpired(): List<ExpiredHold> = seatRepository.releaseExpiredHolds(LocalDateTime.now())
        .map { (concertId, seatId) -> ExpiredHold((concertId as Number).toLong(), (seatId as Number).toLong()) }

    private fun Seat.isActivelyHeldBy(userId: Long, now: LocalDateTime): Boolean =
        status == SeatStatus.HELD && heldByUserId == userId && holdExpiresAt?.isAfter(now) == true

    companion object {
        const val NAME = "db"
    }
}
