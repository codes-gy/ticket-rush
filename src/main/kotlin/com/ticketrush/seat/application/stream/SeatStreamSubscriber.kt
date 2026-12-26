package com.ticketrush.seat.application.stream

import com.ticketrush.seat.domain.SeatStatus
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.concurrent.Executor

data class SeatStatusItem(val seatId: Long, val status: SeatStatus)

/** SSE 본문. 누가 선점하거나 샀는지는 넣지 않는다. */
data class SeatStreamMessage(val concertId: Long, val seats: List<SeatStatusItem>)

/**
 * SSE 연결 하나. 보낼 상태를 좌석별 마지막 값으로 모아 두고, 한 번에 스레드 하나만 전송한다.
 * 앞선 전송이 막혀 있는 동안 들어온 변경은 합쳐져 다음 이벤트 하나로 나간다.
 */
class SeatStreamSubscriber(
    private val concertId: Long,
    private val emitter: SseEmitter,
    private val senders: Executor,
) {
    @Volatile
    var closed = false
        private set

    private val lock = Any()
    private val pending = LinkedHashMap<Long, SeatStatus>()
    private var snapshot = false
    private var ping = false
    private var sending = false

    init {
        emitter.onCompletion { closed = true }
        emitter.onError { closed = true }
        emitter.onTimeout { close() }
    }

    fun offerSnapshot(statuses: Map<Long, SeatStatus>) = enqueue { pending.putAll(statuses); snapshot = true }

    fun offer(statuses: Map<Long, SeatStatus>) = enqueue { pending.putAll(statuses) }

    fun ping() = enqueue { ping = true }

    fun close() {
        closed = true
        emitter.complete()
    }

    private fun enqueue(change: () -> Unit) {
        synchronized(lock) {
            change()
            if (sending || closed) return
            sending = true
        }
        senders.execute(::drain)
    }

    private fun drain() {
        try {
            while (true) emitter.send(nextEvent() ?: return)
        } catch (e: Exception) {
            // 클라이언트가 끊었거나 이미 끝난 연결이다. 정리는 컨테이너가 하고, 허브는 다음 주기에 뺀다.
            closed = true
        }
    }

    private fun nextEvent(): SseEmitter.SseEventBuilder? = synchronized(lock) {
        when {
            snapshot || pending.isNotEmpty() -> {
                val message = SeatStreamMessage(concertId, pending.map { (seatId, status) -> SeatStatusItem(seatId, status) })
                val name = if (snapshot) "snapshot" else "seats"
                pending.clear()
                snapshot = false
                ping = false
                SseEmitter.event().name(name).data(message)
            }
            ping -> {
                ping = false
                SseEmitter.event().comment("ping")
            }
            else -> {
                sending = false
                null
            }
        }
    }
}
