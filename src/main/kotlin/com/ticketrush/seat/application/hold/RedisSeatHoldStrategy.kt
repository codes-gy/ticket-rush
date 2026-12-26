package com.ticketrush.seat.application.hold

import com.ticketrush.common.exception.ConflictException
import com.ticketrush.reservation.infrastructure.ReservationRepository
import com.ticketrush.seat.domain.Seat
import org.springframework.data.redis.core.RedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDateTime
import java.util.UUID

/**
 * 기본 전략. 좌석마다 Redis 키 하나(`seat:hold:{concertId}:{seatId}` = `{userId}:{holdId}`)를 SET NX PX로 만든다.
 * holdId는 선점할 때마다 새로 만든다. 이 값을 넣기 전 버전이 만든 키의 값은 userId뿐이다 (docs/adr/0014).
 * SET NX는 Redis에서 한 명령으로 원자적으로 실행되므로 같은 좌석에 동시에 들어온 요청 중 하나만 키를 만든다.
 * 선점 만료는 키 TTL이 처리하고, 해제는 값을 비교한 뒤 지우는 Lua 스크립트라 본인만 해제할 수 있다.
 *
 * 선점 키와 함께 아래 키를 같은 스크립트에서 갱신한다 (단일 Redis 전제, QueueRedisScripts와 같다).
 * - `seat:hold-user:{concertId}:{userId}`: 이 사용자가 선점 중인 좌석 ZSET(점수 = 만료 시각). 1인당 선점 수를 센다
 * - `seat:hold-epoch:{concertId}:{userId}`: 해제할 때마다 1씩 느는 값. DB에서 산 좌석을 읽은 뒤 확정이 끝난 경우를 잡아낸다
 * - `seat:hold-confirm:{concertId}:{seatId}`: 결제 승인이 진행 중이라는 표시. TTL(confirm-window) 동안 사용자의 해제를 막는다
 * - `seat:hold-expiry`: 전체 선점의 만료 시각 ZSET. 만료를 구독자에게 알리는 데만 쓴다. 만료 자체는 키 TTL이 정한다
 *
 * DB에는 선점 중에 아무것도 쓰지 않는다. DB의 좌석 상태는 결제 확정 때 AVAILABLE -> SOLD로만 바뀐다.
 */
@Component
class RedisSeatHoldStrategy(
    private val redisTemplate: RedisTemplate<String, String>,
    private val reservationRepository: ReservationRepository,
    private val properties: SeatHoldProperties,
) : SeatHoldStrategy {
    override val name: String = NAME

    /**
     * 선점 수 = Redis의 선점 + DB의 산 좌석. 두 저장소를 한 번에 읽을 수 없으므로 [epoch 읽기 -> DB 읽기 -> 스크립트에서 epoch 비교] 순서로 한다.
     * 확정은 DB 커밋 뒤에 선점을 해제하므로, 그 사이 해제가 끼어들었으면 epoch가 달라져 다시 읽는다. 해제 전이면 아직 선점으로 세어진다.
     */
    override fun hold(concertId: Long, seatId: Long, userId: Long, ttl: Duration): LocalDateTime? {
        val hold = SeatHold(userId, UUID.randomUUID().toString())
        repeat(MAX_ATTEMPTS) {
            val (holder, epoch) = redisTemplate.opsForValue()
                .multiGet(listOf(key(concertId, seatId), epochKey(concertId, userId)))!!
            if (holder != null && parse(holder)?.userId != userId) return null // 인기 좌석의 대부분은 여기서 끝나 DB를 읽지 않는다

            val boughtSeatIds = reservationRepository.findActiveSeatIds(userId, concertId)
            val now = LocalDateTime.now()
            val result = redisTemplate.execute(
                HOLD,
                listOf(key(concertId, seatId), userKey(concertId, userId), EXPIRY_KEY, epochKey(concertId, userId)),
                userId.toString(), value(hold), ttl.toMillis().toString(), seatId.toString(), expiryMember(concertId, seatId),
                properties.maxPerUser.toString(), epoch ?: "0", *boughtSeatIds.map { it.toString() }.toTypedArray(),
            )
            when {
                result >= 0 -> return now.plusNanos(result * 1_000_000)
                result == HELD_BY_OTHER -> return null
                result == OVER_LIMIT -> throw SeatHoldLimitExceededException(properties.maxPerUser)
            }
        }
        throw ConflictException("요청이 겹쳐 선점하지 못했습니다. 다시 시도해주세요. (seatId=$seatId)")
    }

    override fun release(concertId: Long, seatId: Long, userId: Long): ReleaseResult =
        when (redisTemplate.execute(RELEASE_BY_USER, releaseKeys(concertId, seatId, userId), userId.toString(), seatId.toString(), expiryMember(concertId, seatId))) {
            1L -> ReleaseResult.RELEASED
            CONFIRMING -> ReleaseResult.CONFIRMING
            else -> ReleaseResult.NOT_HOLDER
        }

    override fun releaseHold(concertId: Long, seatId: Long, hold: SeatHold) {
        redisTemplate.execute(RELEASE, releaseKeys(concertId, seatId, hold.userId), value(hold), seatId.toString(), expiryMember(concertId, seatId))
    }

    private fun releaseKeys(concertId: Long, seatId: Long, userId: Long) =
        listOf(key(concertId, seatId), userKey(concertId, userId), EXPIRY_KEY, epochKey(concertId, userId), confirmKey(concertId, seatId))

    override fun claimForConfirm(concertId: Long, seatId: Long, hold: SeatHold, window: Duration): Boolean =
        redisTemplate.execute(
            CLAIM,
            listOf(key(concertId, seatId), userKey(concertId, hold.userId), EXPIRY_KEY, confirmKey(concertId, seatId)),
            value(hold), window.toMillis().toString(), seatId.toString(), expiryMember(concertId, seatId),
        ) == 1L

    override fun releaseExpired(): List<ExpiredHold> =
        redisTemplate.execute(POP_EXPIRED, listOf(EXPIRY_KEY)).map { member ->
            val (concertId, seatId) = member.toString().split(":")
            ExpiredHold(concertId.toLong(), seatId.toLong())
        }

    override fun currentHold(concertId: Long, seatId: Long): SeatHold? =
        redisTemplate.opsForValue().get(key(concertId, seatId))?.let { parse(it) }

    override fun heldSeatIds(concertId: Long, seats: List<Seat>): Set<Long> {
        val ids = seats.mapNotNull { it.id }
        if (ids.isEmpty()) return emptySet()
        val values = redisTemplate.opsForValue().multiGet(ids.map { key(concertId, it) }) ?: return emptySet()
        return ids.zip(values).filter { (_, holder) -> holder != null }.map { it.first }.toSet()
    }

    companion object {
        const val NAME = "redis"

        fun key(concertId: Long, seatId: Long) = "seat:hold:$concertId:$seatId"

        private fun userKey(concertId: Long, userId: Long) = "seat:hold-user:$concertId:$userId"

        private fun epochKey(concertId: Long, userId: Long) = "seat:hold-epoch:$concertId:$userId"

        private fun confirmKey(concertId: Long, seatId: Long) = "seat:hold-confirm:$concertId:$seatId"

        /** 선점 키의 값. 고유 값이 없던 버전의 선점은 userId뿐이다. */
        private fun value(hold: SeatHold) = if (hold.holdId == null) "${hold.userId}" else "${hold.userId}:${hold.holdId}"

        private fun parse(value: String): SeatHold? =
            value.substringBefore(':').toLongOrNull()?.let { SeatHold(it, value.substringAfter(':', "").ifEmpty { null }) }

        private const val EXPIRY_KEY = "seat:hold-expiry"

        private fun expiryMember(concertId: Long, seatId: Long) = "$concertId:$seatId"

        private const val MAX_ATTEMPTS = 10
        private const val HELD_BY_OTHER = -1L
        private const val OVER_LIMIT = -2L
        private const val CONFIRMING = -1L

        private const val NOW_MS = "local t = redis.call('TIME') local now = t[1] * 1000 + math.floor(t[2] / 1000)"

        /**
         * KEYS: 선점 키, 사용자 선점 ZSET, 만료 ZSET, epoch
         * ARGV: userId, 새 선점 값, TTL(ms), seatId, 만료 ZSET 멤버, 상한, 읽어 둔 epoch, 산 좌석 ID...
         * 반환: 남은 TTL(ms). 새로 잡았으면 ARGV[3], 이미 본인이 잡고 있으면 현재 PTTL.
         * 다른 사람이 잡고 있으면 -1, 상한을 넘으면 -2, epoch가 바뀌었으면 -3(다시 시도).
         */
        private val HOLD = DefaultRedisScript(
            """
            local holder = redis.call('GET', KEYS[1])
            if holder and string.match(holder, '^[^:]+') == ARGV[1] then
              return redis.call('PTTL', KEYS[1])
            end
            if holder then
              return -1
            end
            if (redis.call('GET', KEYS[4]) or '0') ~= ARGV[7] then
              return -3
            end
            $NOW_MS
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', '(' .. now)
            local count = redis.call('ZCARD', KEYS[2])
            for i = 8, #ARGV do
              if not redis.call('ZSCORE', KEYS[2], ARGV[i]) then
                count = count + 1
              end
            end
            if count >= tonumber(ARGV[6]) then
              return -2
            end
            local ttl = tonumber(ARGV[3])
            redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
            redis.call('ZADD', KEYS[2], now + ttl, ARGV[4])
            redis.call('ZADD', KEYS[3], now + ttl, ARGV[5])
            if redis.call('PTTL', KEYS[2]) < ttl then
              redis.call('PEXPIRE', KEYS[2], ttl)
            end
            return ttl
            """.trimIndent(),
            Long::class.java,
        )

        /**
         * 확정 전 선점 확인 + 연장. KEYS: 선점 키, 사용자 선점 ZSET, 만료 ZSET, 승인 중 표시. ARGV: 선점 값, 최소 유지 시간(ms), seatId, 만료 ZSET 멤버.
         * 같은 선점이면 남은 TTL이 ARGV[2]보다 짧을 때만 늘리고, 승인 중 표시를 ARGV[2]만큼 남기고 1. 아니면 0.
         * 표시는 선점보다 오래 남지 않으므로 다음 선점의 해제를 막지 않는다.
         */
        private val CLAIM = DefaultRedisScript(
            """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then
              return 0
            end
            local window = tonumber(ARGV[2])
            if redis.call('PTTL', KEYS[1]) < window then
              $NOW_MS
              redis.call('PEXPIRE', KEYS[1], window)
              redis.call('ZADD', KEYS[2], now + window, ARGV[3])
              redis.call('ZADD', KEYS[3], now + window, ARGV[4])
              if redis.call('PTTL', KEYS[2]) < window then
                redis.call('PEXPIRE', KEYS[2], window)
              end
            end
            redis.call('SET', KEYS[4], ARGV[1], 'PX', ARGV[2])
            return 1
            """.trimIndent(),
            Long::class.java,
        )

        private const val DELETE_HOLD = """
            redis.call('DEL', KEYS[1], KEYS[5])
            redis.call('ZREM', KEYS[2], ARGV[2])
            redis.call('ZREM', KEYS[3], ARGV[3])
            redis.call('INCR', KEYS[4])
            redis.call('EXPIRE', KEYS[4], 86400)
            return 1
        """

        /**
         * compare-and-delete. KEYS: 선점 키, 사용자 선점 ZSET, 만료 ZSET, epoch, 승인 중 표시. ARGV: 선점 값, seatId, 만료 ZSET 멤버.
         * 같은 선점이면 지우고 1, 아니면 0.
         */
        private val RELEASE = DefaultRedisScript(
            """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then
              return 0
            end
            $DELETE_HOLD
            """.trimIndent(),
            Long::class.java,
        )

        /** 사용자의 해제. KEYS와 ARGV는 [RELEASE]와 같고 ARGV[1]만 userId다. 지웠으면 1, 본인 선점이 아니면 0, 결제 승인 중이면 -1. */
        private val RELEASE_BY_USER = DefaultRedisScript(
            """
            local holder = redis.call('GET', KEYS[1])
            if not holder or string.match(holder, '^[^:]+') ~= ARGV[1] then
              return 0
            end
            if redis.call('EXISTS', KEYS[5]) == 1 then
              return -1
            end
            $DELETE_HOLD
            """.trimIndent(),
            Long::class.java,
        )

        /** 만료 시각이 지난 선점을 꺼낸다. 키가 실제로 사라진 뒤에 꺼내도록 10ms 여유를 둔다. KEYS[1]=만료 ZSET */
        @Suppress("UNCHECKED_CAST")
        private val POP_EXPIRED = DefaultRedisScript(
            """
            $NOW_MS
            local members = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', now - 10, 'LIMIT', 0, 500)
            if #members > 0 then
              redis.call('ZREM', KEYS[1], unpack(members))
            end
            return members
            """.trimIndent(),
            List::class.java as Class<List<Any>>,
        )
    }
}
