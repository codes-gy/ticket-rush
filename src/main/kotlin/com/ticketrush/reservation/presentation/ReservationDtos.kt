package com.ticketrush.reservation.presentation

import com.ticketrush.reservation.domain.ReservationStatus

data class ReservationResponse(
    val id: Long,
    val seatId: Long,
    val userId: Long,
    val status: ReservationStatus,
)
