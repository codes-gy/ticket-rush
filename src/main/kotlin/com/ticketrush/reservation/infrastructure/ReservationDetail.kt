package com.ticketrush.reservation.infrastructure

import com.ticketrush.payment.domain.PaymentStatus
import com.ticketrush.reservation.domain.ReservationStatus
import com.ticketrush.seat.domain.SeatGrade
import java.math.BigDecimal
import java.time.LocalDateTime

/** 예약 조회 화면에 필요한 값만 한 번에 읽는 조회 전용 모델. 결제 없이 확정된 예약은 결제 값이 null이다. */
data class ReservationDetail(
    val reservationId: Long,
    val status: ReservationStatus,
    val createdAt: LocalDateTime,
    val concertId: Long,
    val concertTitle: String,
    val venue: String,
    val performedAt: LocalDateTime,
    val seatId: Long,
    val section: String,
    val row: String,
    val number: Int,
    val grade: SeatGrade,
    val price: BigDecimal,
    val paymentStatus: PaymentStatus?,
    val paidAmount: BigDecimal?,
    val refundedAt: LocalDateTime?,
)
