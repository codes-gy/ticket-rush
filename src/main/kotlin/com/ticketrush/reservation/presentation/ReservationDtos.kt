package com.ticketrush.reservation.presentation

import com.ticketrush.payment.domain.PaymentStatus
import com.ticketrush.reservation.domain.ReservationStatus
import com.ticketrush.reservation.infrastructure.ReservationDetail
import com.ticketrush.seat.domain.SeatGrade
import java.math.BigDecimal
import java.time.LocalDateTime

data class ReservationResponse(
    val id: Long,
    val seatId: Long,
    val userId: Long,
    val status: ReservationStatus,
)

data class ReservationSeatResponse(
    val seatId: Long,
    val section: String,
    val row: String,
    val number: Int,
    val grade: SeatGrade,
    val price: BigDecimal,
)

/** 내 예약 목록과 상세, 취소 결과가 함께 쓴다. */
data class ReservationDetailResponse(
    val reservationId: Long,
    /** CANCELLING이면 환불이 아직 끝나지 않은 상태다. 서버가 다시 시도한다. */
    val status: ReservationStatus,
    val createdAt: LocalDateTime,
    val concertId: Long,
    val concertTitle: String,
    val venue: String,
    val performedAt: LocalDateTime,
    val seat: ReservationSeatResponse,
    val paymentStatus: PaymentStatus?,
    val paidAmount: BigDecimal?,
    val refundedAt: LocalDateTime?,
) {
    companion object {
        fun from(d: ReservationDetail) = ReservationDetailResponse(
            reservationId = d.reservationId,
            status = d.status,
            createdAt = d.createdAt,
            concertId = d.concertId,
            concertTitle = d.concertTitle,
            venue = d.venue,
            performedAt = d.performedAt,
            seat = ReservationSeatResponse(d.seatId, d.section, d.row, d.number, d.grade, d.price),
            paymentStatus = d.paymentStatus,
            paidAmount = d.paidAmount,
            refundedAt = d.refundedAt,
        )
    }
}
