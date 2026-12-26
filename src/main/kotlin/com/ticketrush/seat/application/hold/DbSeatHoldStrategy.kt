package com.ticketrush.seat.application.hold

import com.ticketrush.seat.domain.Seat
import com.ticketrush.seat.domain.SeatStatus
import com.ticketrush.seat.infrastructure.SeatRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.LocalDateTime
import java.util.UUID

/**
 * 비교 기준(baseline) 전략. 별도 락 없이 조건부 UPDATE 한 문장으로 선점한다.
 *
 * `UPDATE seats SET status='HELD', held_by_user_id=?, hold_id=?, hold_expires_at=? WHERE id=? AND (status='AVAILABLE' OR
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
        if (seatRepository.tryHold(seatId, userId, UUID.randomUUID().toString(), now, expiresAt) == 1) {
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
    override fun release(concertId: Long, seatId: Long, userId: Long): ReleaseResult {
        val now = LocalDateTime.now()
        if (seatRepository.releaseHoldByUser(seatId, userId, now) == 1) return ReleaseResult.RELEASED
        val seat = seatRepository.findById(seatId).orElse(null)
        return if (seat?.isActivelyHeldBy(userId, now) == true) ReleaseResult.CONFIRMING else ReleaseResult.NOT_HOLDER
    }

    @Transactional
    override fun releaseHold(concertId: Long, seatId: Long, hold: SeatHold) {
        seatRepository.releaseHold(seatId, hold.userId, hold.holdId)
    }

    /** 확인, 연장, 승인 중 표시를 UPDATE 한 문장으로 한다. 0행이면 같은 선점이 아니거나 이미 만료된 것이다. */
    @Transactional
    override fun claimForConfirm(concertId: Long, seatId: Long, hold: SeatHold, window: Duration): Boolean {
        val now = LocalDateTime.now()
        return seatRepository.claimHold(seatId, hold.userId, hold.holdId, now, now.plus(window)) == 1
    }

    @Transactional(readOnly = true)
    override fun currentHold(concertId: Long, seatId: Long): SeatHold? {
        val seat = seatRepository.findById(seatId).orElse(null) ?: return null
        val userId = seat.heldByUserId ?: return null
        return if (seat.isActivelyHeldBy(userId, LocalDateTime.now())) SeatHold(userId, seat.holdId) else null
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
