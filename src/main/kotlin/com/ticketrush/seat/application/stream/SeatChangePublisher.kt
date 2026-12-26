package com.ticketrush.seat.application.stream

import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.RedisTemplate
import org.springframework.stereotype.Component

/**
 * "이 좌석이 바뀌었다"를 모든 서버에 알린다 (Redis Pub/Sub). 상태를 바꾼 트랜잭션이 커밋된 뒤에 불러야 한다.
 *
 * 메시지에는 공연 ID와 좌석 ID만 싣는다. 상태를 실으면 여러 서버가 보낸 메시지의 순서가 뒤바뀔 때 옛 상태가 마지막에 남는다.
 * 받는 쪽([SeatStreamHub])이 현재 상태를 다시 읽는다. 알림이 실패해도 선점이나 결제는 이미 끝났으므로 오류로 만들지 않는다.
 */
@Component
class SeatChangePublisher(
    private val redisTemplate: RedisTemplate<String, String>,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun publish(concertId: Long, seatIds: Collection<Long>) {
        runCatching { redisTemplate.convertAndSend(CHANNEL, "$concertId:${seatIds.joinToString(",")}") }
            .onFailure { log.warn("좌석 변경 알림 실패 concertId={}", concertId, it) }
    }

    companion object {
        const val CHANNEL = "seat:changed"
    }
}
