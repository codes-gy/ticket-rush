package com.ticketrush.seat.presentation

import com.ticketrush.seat.application.hold.SeatHoldService
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 좌석 선점/해제. 로그인 필요 (SecurityConfig의 anyRequest().authenticated()).
 * 선점에는 대기열에서 받은 입장 토큰을 `X-Entry-Token` 헤더로 보내야 한다.
 */
@RestController
@RequestMapping("/api/seats/{seatId}/hold")
class SeatHoldController(
    private val seatHoldService: SeatHoldService,
) {
    @PostMapping
    fun hold(
        @PathVariable seatId: Long,
        @AuthenticationPrincipal userId: Long,
        @RequestHeader(ENTRY_TOKEN_HEADER, required = false) entryToken: String?,
    ): ResponseEntity<SeatHoldResponse> =
        ResponseEntity.ok(seatHoldService.hold(seatId, userId, entryToken))

    @DeleteMapping
    fun release(
        @PathVariable seatId: Long,
        @AuthenticationPrincipal userId: Long,
    ): ResponseEntity<Void> {
        seatHoldService.release(seatId, userId)
        return ResponseEntity.noContent().build()
    }

    companion object {
        const val ENTRY_TOKEN_HEADER = "X-Entry-Token"
    }
}
