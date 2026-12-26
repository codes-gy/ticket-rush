package com.ticketrush.seat.infrastructure

import com.ticketrush.seat.domain.Seat
import com.ticketrush.seat.domain.SeatStatus
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.LocalDateTime

/** 좌석 선점/확정에 필요한 최소 정보. 엔티티 전체(지연 로딩되는 concert 포함)를 읽지 않으려고 따로 둔다. */
data class SeatHoldTarget(val seatId: Long, val concertId: Long, val status: SeatStatus)

interface SeatRepository : JpaRepository<Seat, Long> {
    fun findByConcertId(concertId: Long): List<Seat>

    @Query(
        "select new com.ticketrush.seat.infrastructure.SeatHoldTarget(s.id, s.concert.id, s.status) " +
            "from Seat s where s.id = :seatId",
    )
    fun findHoldTarget(@Param("seatId") seatId: Long): SeatHoldTarget?

    /**
     * DB 조건부 UPDATE 선점. "비어 있거나 선점이 만료된 좌석"일 때만 한 행이 바뀐다.
     * 행 잠금은 UPDATE 한 문장 동안만 잡히므로, 같은 좌석에 동시에 들어온 요청 중 첫 번째만 1을 받고
     * 나머지는 커밋된 결과를 다시 평가해 0을 받는다 (PostgreSQL READ COMMITTED의 재평가 동작).
     */
    @Modifying(clearAutomatically = true)
    @Query(
        "update Seat s set s.status = :held, s.heldByUserId = :userId, s.holdId = :holdId, s.holdExpiresAt = :expiresAt, " +
            "s.holdConfirmingUntil = null, s.version = s.version + 1 " +
            "where s.id = :seatId and (s.status = :available or (s.status = :held and s.holdExpiresAt < :now))",
    )
    fun tryHold(
        @Param("seatId") seatId: Long,
        @Param("userId") userId: Long,
        @Param("holdId") holdId: String,
        @Param("now") now: LocalDateTime,
        @Param("expiresAt") expiresAt: LocalDateTime,
        @Param("available") available: SeatStatus = SeatStatus.AVAILABLE,
        @Param("held") held: SeatStatus = SeatStatus.HELD,
    ): Int

    /** 결제 금액 검증용 좌석 가격. */
    @Query("select s.price from Seat s where s.id = :seatId")
    fun findPrice(@Param("seatId") seatId: Long): java.math.BigDecimal?

    /**
     * 확정 전 선점 확인 + 연장 + 승인 중 표시. [holdId]까지 같은 유효한 선점일 때만 바뀐다. 남은 시간이 [until]보다 길면 줄이지 않는다.
     * [holdId]가 null이면 고유 값이 없던 버전의 선점만 해당한다.
     */
    @Modifying(clearAutomatically = true)
    @Query(
        "update Seat s set s.holdExpiresAt = case when s.holdExpiresAt < :until then :until else s.holdExpiresAt end, " +
            "s.holdConfirmingUntil = :until, s.version = s.version + 1 " +
            "where s.id = :seatId and s.status = :held and s.heldByUserId = :userId " +
            "and s.holdId is not distinct from :holdId and s.holdExpiresAt > :now",
    )
    fun claimHold(
        @Param("seatId") seatId: Long,
        @Param("userId") userId: Long,
        @Param("holdId") holdId: String?,
        @Param("now") now: LocalDateTime,
        @Param("until") until: LocalDateTime,
        @Param("held") held: SeatStatus = SeatStatus.HELD,
    ): Int

    /** 사용자의 해제. 선점한 본인이고 결제 승인이 진행 중이 아닐 때만 바뀐다. */
    @Modifying(clearAutomatically = true)
    @Query(
        "update Seat s set s.status = :available, $CLEAR_HOLD, s.version = s.version + 1 " +
            "where s.id = :seatId and s.status = :held and s.heldByUserId = :userId " +
            "and (s.holdConfirmingUntil is null or s.holdConfirmingUntil <= :now)",
    )
    fun releaseHoldByUser(
        @Param("seatId") seatId: Long,
        @Param("userId") userId: Long,
        @Param("now") now: LocalDateTime,
        @Param("available") available: SeatStatus = SeatStatus.AVAILABLE,
        @Param("held") held: SeatStatus = SeatStatus.HELD,
    ): Int

    /** 결제가 끝난 뒤의 해제. [holdId]까지 같은 선점일 때만 바뀐다. */
    @Modifying(clearAutomatically = true)
    @Query(
        "update Seat s set s.status = :available, $CLEAR_HOLD, s.version = s.version + 1 " +
            "where s.id = :seatId and s.status = :held and s.heldByUserId = :userId and s.holdId is not distinct from :holdId",
    )
    fun releaseHold(
        @Param("seatId") seatId: Long,
        @Param("userId") userId: Long,
        @Param("holdId") holdId: String?,
        @Param("available") available: SeatStatus = SeatStatus.AVAILABLE,
        @Param("held") held: SeatStatus = SeatStatus.HELD,
    ): Int

    /**
     * 만료된 DB 선점을 AVAILABLE로 되돌리고 되돌린 좌석의 [공연 ID, 좌석 ID]를 돌려준다.
     * 선점 시점에도 만료 여부를 보지만, 만료를 구독자에게 알리고 통계를 맞추려고 주기적으로 정리한다.
     */
    @Query(
        "update seats set status = 'AVAILABLE', held_by_user_id = null, hold_id = null, hold_expires_at = null, " +
            "hold_confirming_until = null, version = version + 1 " +
            "where status = 'HELD' and hold_expires_at < :now returning concert_id, id",
        nativeQuery = true,
    )
    fun releaseExpiredHolds(@Param("now") now: LocalDateTime): List<Array<Any>>

    /** 같은 사용자의 같은 공연 선점을 트랜잭션이 끝날 때까지 한 줄로 세운다. 다른 사용자는 기다리지 않는다. */
    @Query("select cast(pg_advisory_xact_lock(hashtextextended(:key, 0)) as text)", nativeQuery = true)
    fun lockUserHolds(@Param("key") key: String): String

    /** 유효한 선점과 산 좌석(취소가 끝나지 않은 것 포함)의 합. 한 문장으로 세어 확정 도중에도 빠지거나 겹치지 않는다. */
    @Query(
        "select (select count(*) from seats where status = 'HELD' and held_by_user_id = :userId " +
            "and concert_id = :concertId and hold_expires_at > :now) " +
            "+ (select count(*) from reservations where user_id = :userId and concert_id = :concertId and active_seat_id is not null)",
        nativeQuery = true,
    )
    fun countHeldAndBought(@Param("concertId") concertId: Long, @Param("userId") userId: Long, @Param("now") now: LocalDateTime): Long

    /** 결제 확정. 이미 SOLD면 0을 돌려줘 이중 판매를 막는다. 선점 정보도 함께 지운다. */
    @Modifying(clearAutomatically = true)
    @Query(
        "update Seat s set s.status = :sold, $CLEAR_HOLD, s.version = s.version + 1 " +
            "where s.id = :seatId and s.status <> :sold",
    )
    fun markSold(@Param("seatId") seatId: Long, @Param("sold") sold: SeatStatus = SeatStatus.SOLD): Int

    /** 예약 취소. 판매된 좌석을 다시 판매 가능으로 돌린다. */
    @Modifying(clearAutomatically = true)
    @Query("update Seat s set s.status = :available, s.version = s.version + 1 where s.id = :seatId and s.status = :sold")
    fun releaseSold(
        @Param("seatId") seatId: Long,
        @Param("available") available: SeatStatus = SeatStatus.AVAILABLE,
        @Param("sold") sold: SeatStatus = SeatStatus.SOLD,
    ): Int

    companion object {
        const val CLEAR_HOLD = "s.heldByUserId = null, s.holdId = null, s.holdExpiresAt = null, s.holdConfirmingUntil = null"
    }
}
