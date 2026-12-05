package com.ticketrush.queue.application

import com.ticketrush.queue.infrastructure.QueueRedisKeys
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.MultiGauge
import io.micrometer.core.instrument.Tags
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.RedisTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.atomic.AtomicInteger

/**
 * 대기열 길이 지표.
 * - ticketrush_queue_waiting{concertId}: 콘서트별 대기 인원 (ZCARD)
 * - ticketrush_queue_active_concerts: 대기열이 있는 콘서트 수
 *
 * 스크레이프마다 Redis를 부르지 않도록 주기적으로(기본 5초) 읽어 캐시한다. 읽기만 하므로 인스턴스마다 돌아도 된다.
 * 태그 값은 대기열이 있는 콘서트로만 한정돼(비면 다음 갱신 때 사라짐) 카디널리티가 커지지 않는다.
 */
@Component
class QueueMetrics(
    private val redisTemplate: RedisTemplate<String, String>,
    meterRegistry: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val waiting = MultiGauge.builder("ticketrush.queue.waiting").description("콘서트별 대기열 인원").register(meterRegistry)
    private val activeConcerts = AtomicInteger(0)

    init {
        Gauge.builder("ticketrush.queue.active.concerts", activeConcerts) { it.get().toDouble() }
            .description("대기열이 있는 콘서트 수").register(meterRegistry)
    }

    @Scheduled(fixedDelayString = "\${queue.metrics-refresh-interval-ms:5000}")
    fun refresh() {
        try {
            val ids = redisTemplate.opsForSet().members(QueueRedisKeys.ACTIVE_CONCERTS_KEY) ?: emptySet()
            val rows = ids.mapNotNull { raw ->
                val concertId = raw.toLongOrNull() ?: return@mapNotNull null
                val size = redisTemplate.opsForZSet().zCard(QueueRedisKeys.waitKey(concertId)) ?: 0L
                MultiGauge.Row.of(Tags.of("concertId", raw), size.toDouble())
            }
            waiting.register(rows, true)
            activeConcerts.set(rows.size)
        } catch (e: Exception) {
            log.warn("대기열 지표 갱신 실패", e)
        }
    }
}
