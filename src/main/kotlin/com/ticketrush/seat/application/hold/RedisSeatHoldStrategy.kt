package com.ticketrush.seat.application.hold

import com.ticketrush.seat.domain.Seat
import org.springframework.data.redis.core.RedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDateTime

/**
 * 기본 전략. 좌석마다 Redis 키 하나(`seat:hold:{concertId}:{seatId}` = userId)를 SET NX PX로 만든다.
 * SET NX는 Redis에서 한 명령으로 원자적으로 실행되므로 같은 좌석에 동시에 들어온 요청 중 하나만 키를 만든다.
 * 선점 만료는 키 TTL이 처리하고, 해제는 값(userId)을 비교한 뒤 지우는 Lua 스크립트라 본인만 해제할 수 있다.
 *
 * DB에는 선점 중에 아무것도 쓰지 않는다. DB의 좌석 상태는 결제 확정 때 AVAILABLE -> SOLD로만 바뀐다.
 */
@Component
class RedisSeatHoldStrategy(
    private val redisTemplate: RedisTemplate<String, String>,
) : SeatHoldStrategy {
    override val name: String = NAME

    override fun hold(concertId: Long, seatId: Long, userId: Long, ttl: Duration): LocalDateTime? {
        val now = LocalDateTime.now()
        val remainingMs = redisTemplate.execute(HOLD, listOf(key(concertId, seatId)), userId.toString(), ttl.toMillis().toString())
        return if (remainingMs != null && remainingMs >= 0) now.plusNanos(remainingMs * 1_000_000) else null
    }

    override fun release(concertId: Long, seatId: Long, userId: Long): Boolean =
        redisTemplate.execute(RELEASE, listOf(key(concertId, seatId)), userId.toString()) == 1L

    override fun claimForConfirm(concertId: Long, seatId: Long, userId: Long, window: Duration): Boolean =
        redisTemplate.execute(CLAIM, listOf(key(concertId, seatId)), userId.toString(), window.toMillis().toString()) == 1L

    override fun holderOf(concertId: Long, seatId: Long): Long? =
        redisTemplate.opsForValue().get(key(concertId, seatId))?.toLongOrNull()

    override fun heldSeatIds(concertId: Long, seats: List<Seat>): Set<Long> {
        val ids = seats.mapNotNull { it.id }
        if (ids.isEmpty()) return emptySet()
        val values = redisTemplate.opsForValue().multiGet(ids.map { key(concertId, it) }) ?: return emptySet()
        return ids.zip(values).filter { (_, holder) -> holder != null }.map { it.first }.toSet()
    }

    companion object {
        const val NAME = "redis"

        fun key(concertId: Long, seatId: Long) = "seat:hold:$concertId:$seatId"

        /**
         * KEYS[1]=선점 키, ARGV[1]=userId, ARGV[2]=TTL(ms)
         * 반환: 남은 TTL(ms). 새로 잡았으면 ARGV[2], 이미 본인이 잡고 있으면 현재 PTTL. 다른 사람이 잡고 있으면 -1.
         */
        private val HOLD = DefaultRedisScript(
            """
            if redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', ARGV[2]) then
              return tonumber(ARGV[2])
            end
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('PTTL', KEYS[1])
            end
            return -1
            """.trimIndent(),
            Long::class.java,
        )

        /**
         * 확정 전 선점 확인 + 연장. KEYS[1]=선점 키, ARGV[1]=userId, ARGV[2]=최소 유지 시간(ms).
         * 본인 선점이면 남은 TTL이 ARGV[2]보다 짧을 때만 늘리고 1, 아니면 0.
         */
        private val CLAIM = DefaultRedisScript(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              if redis.call('PTTL', KEYS[1]) < tonumber(ARGV[2]) then
                redis.call('PEXPIRE', KEYS[1], ARGV[2])
              end
              return 1
            end
            return 0
            """.trimIndent(),
            Long::class.java,
        )

        /** compare-and-delete. KEYS[1]=선점 키, ARGV[1]=userId. 본인 선점이면 지우고 1, 아니면 0. */
        private val RELEASE = DefaultRedisScript(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """.trimIndent(),
            Long::class.java,
        )
    }
}
