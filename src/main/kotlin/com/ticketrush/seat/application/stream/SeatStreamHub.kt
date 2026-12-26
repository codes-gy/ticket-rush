package com.ticketrush.seat.application.stream

import com.ticketrush.seat.application.SeatService
import com.ticketrush.seat.domain.SeatStatus
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.data.redis.connection.Message
import org.springframework.data.redis.connection.MessageListener
import org.springframework.stereotype.Component
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 이 서버에 붙은 좌석 현황 구독자를 공연별로 관리한다 (docs/adr/0013).
 *
 * - 변경 알림이 오면 좌석 ID만 모아 두고, flush-interval마다 현재 상태를 한 번 읽어 바뀐 것만 보낸다.
 *   구독자가 많아도 읽기는 공연당 한 번이고, 같은 좌석이 여러 번 바뀌면 마지막 상태만 나간다.
 * - 읽기와 구독자 추가는 스레드 하나([worker])에서만 한다. 그래서 새 구독자는 항상 전체 상태를 먼저 받고 그 뒤의 변경을 순서대로 받는다.
 * - 느린 구독자는 [senders] 스레드에서만 기다리게 한다. 밀린 변경은 좌석별 마지막 상태로 합쳐져 좌석 수 이상 쌓이지 않는다.
 */
@Component
class SeatStreamHub(
    private val seatService: SeatService,
    private val properties: SeatStreamProperties,
) : MessageListener {
    private val log = LoggerFactory.getLogger(javaClass)
    private val rooms = ConcurrentHashMap<Long, Room>()
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "seat-stream").apply { isDaemon = true } }

    // SseEmitter.send는 synchronized 안에서 소켓에 쓴다. 가상 스레드를 쓰면 느린 클라이언트가 캐리어 스레드를 붙잡으므로 따로 둔다.
    private val senders = Executors.newFixedThreadPool(SENDER_THREADS) { Thread(it, "seat-stream-sender").apply { isDaemon = true } }

    init {
        val flushMs = properties.flushInterval.toMillis()
        worker.scheduleWithFixedDelay({ rooms.keys.forEach { id -> guarded { flush(id) } } }, flushMs, flushMs, TimeUnit.MILLISECONDS)
        val heartbeatMs = properties.heartbeatInterval.toMillis()
        worker.scheduleWithFixedDelay(
            { rooms.values.forEach { room -> guarded { room.subscribers.forEach { it.ping() } } } }, heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS,
        )
    }

    /** 예외가 밖으로 나가면 이후 주기 실행이 조용히 멈추므로, 공연 하나의 실패를 여기서 끝낸다. */
    private fun guarded(task: () -> Unit) {
        runCatching(task).onFailure { log.warn("좌석 현황 주기 작업 실패", it) }
    }

    fun subscribe(concertId: Long): SseEmitter {
        val emitter = SseEmitter(properties.timeout.toMillis())
        val subscriber = SeatStreamSubscriber(concertId, emitter, senders)
        rooms.compute(concertId) { _, room -> (room ?: Room()).apply { joining += subscriber } }
        worker.execute { flush(concertId) }
        return emitter
    }

    /** Redis Pub/Sub 수신. 좌석 ID만 적어 두고 바로 돌아간다. */
    override fun onMessage(message: Message, pattern: ByteArray?) {
        val (concertId, seatIds) = String(message.body).split(":")
        rooms[concertId.toLong()]?.changed?.addAll(seatIds.split(",").map { it.toLong() })
    }

    private fun flush(concertId: Long) {
        val room = rooms[concertId] ?: return
        room.subscribers.removeIf { it.closed }
        val changedIds = room.changed.toSet().also { room.changed.removeAll(it) }
        try {
            // 바뀐 좌석을 먼저 지우고 읽는다. 읽는 사이 또 바뀌면 다시 적혀 다음 번에 읽힌다.
            val resync = room.syncedAt?.let { System.nanoTime() - it >= properties.resyncInterval.toNanos() } ?: true
            val current = when {
                resync -> seatService.findStatuses(concertId).also { room.syncedAt = System.nanoTime() }
                changedIds.isNotEmpty() -> seatService.findStatuses(concertId, changedIds)
                else -> emptyMap()
            }
            val changes = current.filter { (seatId, status) -> room.known[seatId] != status }
            room.known.putAll(changes)
            if (changes.isNotEmpty()) room.subscribers.forEach { it.offer(changes) }
            while (true) {
                val joined = room.joining.poll() ?: break
                joined.offerSnapshot(room.known)
                room.subscribers += joined
            }
        } catch (e: Exception) {
            room.changed += changedIds // 다음 주기에 다시 읽는다
            log.warn("좌석 현황 읽기 실패 concertId={}", concertId, e)
        }
        rooms.computeIfPresent(concertId) { _, r -> r.takeUnless { it.subscribers.isEmpty() && it.joining.isEmpty() } }
    }

    @PreDestroy
    fun shutdown() {
        worker.shutdownNow()
        rooms.values.forEach { room -> (room.subscribers + room.joining).forEach { it.close() } }
        senders.shutdownNow()
    }

    private class Room {
        val changed: MutableSet<Long> = ConcurrentHashMap.newKeySet()
        val joining = ConcurrentLinkedQueue<SeatStreamSubscriber>()

        /** 여기부터는 worker 스레드만 바꾼다. */
        val subscribers: MutableSet<SeatStreamSubscriber> = ConcurrentHashMap.newKeySet()
        val known = HashMap<Long, SeatStatus>()
        var syncedAt: Long? = null
    }

    companion object {
        private const val SENDER_THREADS = 8
    }
}
