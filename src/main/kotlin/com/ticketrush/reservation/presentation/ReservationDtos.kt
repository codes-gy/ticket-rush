package com.ticketrush.reservation.presentation

import com.ticketrush.reservation.domain.ReservationStatus
import jakarta.validation.constraints.NotNull

data class ReservationCreateRequest(
    @field:NotNull(message = "좌석 ID는 필수입니다.")
    val seatId: Long,
)

data class ReservationResponse(
    val id: Long,
    val seatId: Long,
    val userId: Long,
    val status: ReservationStatus,
)
