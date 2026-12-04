package com.ticketrush.reservation.application

import com.ticketrush.common.exception.ConflictException
import com.ticketrush.common.exception.ForbiddenException
import com.ticketrush.concert.infrastructure.ConcertRepository
import com.ticketrush.reservation.domain.Reservation
import com.ticketrush.reservation.domain.ReservationStatus
import com.ticketrush.reservation.infrastructure.ReservationRepository
import com.ticketrush.reservation.presentation.ReservationResponse
import com.ticketrush.seat.application.hold.SeatHoldService
import com.ticketrush.seat.infrastructure.SeatRepository
import com.ticketrush.user.infrastructure.UserRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

/**
 * 선점 -> 예약 확정. 선점 상태(Redis 키 또는 DB 컬럼)와 DB 판매 상태를 아래 순서로 맞춘다.
 *
 * 1. 선점 전략에 현재 선점자를 물어, 요청한 사용자가 아니면 403 (선점한 사용자만 결제 단계로 진행)
 * 2. 한 트랜잭션에서
 *    - `UPDATE seats SET status='SOLD' WHERE id=? AND status<>'SOLD'` — 0행이면 이미 판매된 좌석이라 409
 *    - 예약 INSERT (active_seat_id 유니크) — 어떤 이유로든 같은 좌석의 유효 예약이 이미 있으면 여기서 막혀 409
 * 3. 커밋 후 선점을 해제한다 (Redis 키 삭제). 해제가 실패해도 좌석은 이미 SOLD라 다른 사용자가 선점할 수 없다.
 *
 * 1과 2 사이에 선점이 만료되어 다른 사용자가 선점하더라도, 2의 SOLD 조건부 UPDATE와 유니크 제약 때문에
 * 같은 좌석이 두 번 팔리지는 않는다 (먼저 확정한 쪽만 성공).
 */
@Service
class ReservationService(
    private val reservationRepository: ReservationRepository,
    private val seatRepository: SeatRepository,
    private val concertRepository: ConcertRepository,
    private val userRepository: UserRepository,
    private val seatHoldService: SeatHoldService,
    private val transactionTemplate: TransactionTemplate,
) {
    fun confirm(userId: Long, seatId: Long): ReservationResponse {
        val target = seatHoldService.findTarget(seatId)
        if (seatHoldService.holderOf(target) != userId) {
            throw ForbiddenException("좌석을 선점한 사용자만 결제 단계로 진행할 수 있습니다. (seatId=$seatId)")
        }

        val reservation = transactionTemplate.execute {
            if (seatRepository.markSold(seatId) != 1) throw ConflictException("이미 판매된 좌석입니다. (seatId=$seatId)")
            reservationRepository.saveAndFlush(
                Reservation(
                    user = userRepository.getReferenceById(userId),
                    seat = seatRepository.getReferenceById(seatId),
                    concert = concertRepository.getReferenceById(target.concertId),
                    status = ReservationStatus.CONFIRMED,
                    activeSeatId = seatId,
                ),
            )
        }!!

        seatHoldService.strategy.release(target.concertId, seatId, userId)
        return ReservationResponse(id = requireNotNull(reservation.id), seatId = seatId, userId = userId, status = reservation.status)
    }
}
