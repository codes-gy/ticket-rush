package com.ticketrush.reservation.presentation

import com.ticketrush.reservation.application.ReservationService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/reservations")
class ReservationController(
    private val reservationService: ReservationService,
) {
    /** 선점한 좌석 예약 확정. 결제 모듈(PLANNING.md 4.4)이 아직 없어, 지금은 결제 성공으로 간주하고 바로 확정한다. */
    @PostMapping
    fun confirm(
        @AuthenticationPrincipal userId: Long,
        @Valid @RequestBody request: ReservationCreateRequest,
    ): ResponseEntity<ReservationResponse> =
        ResponseEntity.status(HttpStatus.CREATED).body(reservationService.confirm(userId, request.seatId))
}
