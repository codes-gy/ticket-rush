package com.ticketrush.reservation.presentation

import com.ticketrush.reservation.application.ReservationCancelService
import com.ticketrush.reservation.application.ReservationService
import com.ticketrush.reservation.domain.ReservationStatus
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** 내 예약 조회와 취소. 로그인 필요, 본인 예약만. 예약을 만드는 API는 없다 (결제 승인이 예약을 확정한다). */
@RestController
@RequestMapping("/api/reservations")
class ReservationController(
    private val reservationService: ReservationService,
    private val reservationCancelService: ReservationCancelService,
) {
    @GetMapping
    fun findMine(
        @AuthenticationPrincipal userId: Long,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ): ResponseEntity<List<ReservationDetailResponse>> =
        ResponseEntity.ok(reservationService.findMine(userId, page, size))

    @GetMapping("/{reservationId}")
    fun findOne(
        @AuthenticationPrincipal userId: Long,
        @PathVariable reservationId: Long,
    ): ResponseEntity<ReservationDetailResponse> =
        ResponseEntity.ok(reservationService.findOne(userId, reservationId))

    /** 취소가 끝났으면 200, 환불을 처리 중이거나 PG 실패로 재시도를 기다리면 202(CANCELLING). 다시 불러도 환불은 한 번이다. */
    @PostMapping("/{reservationId}/cancel")
    fun cancel(
        @AuthenticationPrincipal userId: Long,
        @PathVariable reservationId: Long,
    ): ResponseEntity<ReservationDetailResponse> {
        val result = reservationCancelService.cancel(userId, reservationId)
        val status = if (result.status == ReservationStatus.CANCELLED) HttpStatus.OK else HttpStatus.ACCEPTED
        return ResponseEntity.status(status).body(result)
    }
}
