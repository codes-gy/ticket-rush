package com.ticketrush.seat.application

import com.ticketrush.concert.application.ConcertService
import com.ticketrush.seat.application.hold.SeatHoldService
import com.ticketrush.seat.domain.Seat
import com.ticketrush.seat.domain.SeatStatus
import com.ticketrush.seat.infrastructure.SeatRepository
import com.ticketrush.seat.presentation.SeatBulkCreateRequest
import com.ticketrush.seat.presentation.SeatResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class SeatService(
    private val seatRepository: SeatRepository,
    private val concertService: ConcertService,
    private val seatHoldService: SeatHoldService,
) {
    @Transactional
    fun createBulk(concertId: Long, request: SeatBulkCreateRequest): List<SeatResponse> {
        val concert = concertService.getConcertOrThrow(concertId)
        val seats = request.seats.map { item ->
            Seat(
                concert = concert,
                section = item.section,
                row = item.row,
                number = item.number,
                grade = item.grade,
                price = item.price,
            )
        }
        return seatRepository.saveAll(seats).map { SeatResponse.from(it) }
    }

    @Transactional(readOnly = true)
    fun findByConcertId(concertId: Long): List<SeatResponse> {
        concertService.getConcertOrThrow(concertId) // 존재하지 않는 콘서트면 여기서 404
        return toResponses(concertId, seatRepository.findByConcertId(concertId))
    }

    /** 좌석의 현재 상태. [seatIds]가 null이면 공연의 전체 좌석. */
    @Transactional(readOnly = true)
    fun findStatuses(concertId: Long, seatIds: Collection<Long>? = null): Map<Long, SeatStatus> {
        val seats = if (seatIds == null) seatRepository.findByConcertId(concertId) else seatRepository.findAllById(seatIds)
        return toResponses(concertId, seats).associate { it.id to it.status }
    }

    private fun toResponses(concertId: Long, seats: List<Seat>): List<SeatResponse> {
        val heldIds = seatHoldService.heldSeatIds(concertId, seats)
        return seats.map { SeatResponse.from(it, held = it.id in heldIds) }
    }
}
