package com.ticketrush.reservation.application

import com.ticketrush.common.exception.BadRequestException
import com.ticketrush.common.exception.ConflictException
import com.ticketrush.common.exception.ForbiddenException
import com.ticketrush.common.exception.NotFoundException
import com.ticketrush.concert.infrastructure.ConcertRepository
import com.ticketrush.reservation.domain.Reservation
import com.ticketrush.reservation.domain.ReservationStatus
import com.ticketrush.reservation.infrastructure.ReservationRepository
import com.ticketrush.reservation.presentation.ReservationDetailResponse
import com.ticketrush.reservation.presentation.ReservationResponse
import com.ticketrush.seat.application.hold.SeatHoldService
import com.ticketrush.seat.infrastructure.SeatRepository
import com.ticketrush.user.infrastructure.UserRepository
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

/**
 * 선점 -> 예약 확정. 선점 상태(Redis 키 또는 DB 컬럼)와 DB 판매 상태를 아래 순서로 맞춘다.
 *
 * 1. 선점 전략에 "요청자가 현재 선점자인지 확인 + 선점을 confirm-window(기본 30초) 이상 남도록 연장"을 한 번에 요청한다.
 *    선점자가 아니면 403. 연장하기 때문에 확인과 2 사이에 선점이 만료돼 다른 사용자가 선점하는 일이 없다.
 * 2. 한 트랜잭션에서
 *    - `UPDATE seats SET status='SOLD' WHERE id=? AND status<>'SOLD'` — 0행이면 이미 판매된 좌석이라 409
 *    - 예약 INSERT (active_seat_id 유니크) — 어떤 이유로든 같은 좌석의 유효 예약이 이미 있으면 여기서 막혀 409
 * 3. 커밋 후 선점을 해제한다 (Redis 키 삭제). 해제가 실패해도 좌석은 이미 SOLD라 다른 사용자가 선점할 수 없다.
 *
 * 확정이 confirm-window보다 오래 걸리거나 Redis 키가 유실되는 경우에도, 2의 SOLD 조건부 UPDATE와 유니크 제약 때문에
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
        val hold = seatHoldService.currentHold(target)
        if (hold?.userId != userId || !seatHoldService.claimForConfirm(target, hold)) {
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

        seatHoldService.releaseAfterPayment(target, hold)
        return ReservationResponse(id = requireNotNull(reservation.id), seatId = seatId, userId = userId, status = reservation.status)
    }

    fun findMine(userId: Long, page: Int, size: Int): List<ReservationDetailResponse> {
        if (page < 0 || size !in 1..MAX_PAGE_SIZE) throw BadRequestException("page는 0 이상, size는 1~${MAX_PAGE_SIZE}이어야 합니다.")
        return reservationRepository.findDetailsByUserId(userId, PageRequest.of(page, size)).map { ReservationDetailResponse.from(it) }
    }

    fun findOne(userId: Long, reservationId: Long): ReservationDetailResponse {
        val ownerId = reservationRepository.findOwnerId(reservationId)
            ?: throw NotFoundException("존재하지 않는 예약입니다. (id=$reservationId)")
        if (ownerId != userId) throw ForbiddenException("본인의 예약만 볼 수 있습니다.")
        return ReservationDetailResponse.from(reservationRepository.findDetail(reservationId)!!)
    }

    companion object {
        private const val MAX_PAGE_SIZE = 100
    }
}
