package com.ticketrush.seat.presentation

import com.ticketrush.concert.application.ConcertService
import com.ticketrush.seat.application.stream.SeatStreamHub
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/**
 * 실시간 좌석 현황 (SSE). 좌석 조회와 같이 로그인 없이 볼 수 있다.
 * 처음에 `snapshot`(전체 좌석), 그 뒤로 `seats`(바뀐 좌석만) 이벤트를 보낸다. 다시 연결하면 `snapshot`부터 다시 받는다.
 */
@RestController
@RequestMapping("/api/concerts/{concertId}/seats/stream")
class SeatStreamController(
    private val concertService: ConcertService,
    private val seatStreamHub: SeatStreamHub,
) {
    @GetMapping(produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun stream(@PathVariable concertId: Long): ResponseEntity<SseEmitter> {
        concertService.getConcertOrThrow(concertId) // 존재하지 않는 콘서트면 여기서 404
        return ResponseEntity.ok().header("X-Accel-Buffering", "no").body(seatStreamHub.subscribe(concertId))
    }
}
