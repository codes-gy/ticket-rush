package com.ticketrush.reservation.infrastructure

import com.ticketrush.reservation.domain.Reservation
import com.ticketrush.reservation.domain.ReservationStatus
import org.springframework.data.domain.Limit
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface ReservationRepository : JpaRepository<Reservation, Long> {
    fun countBySeatId(seatId: Long): Long

    @Query("select r.user.id from Reservation r where r.id = :id")
    fun findOwnerId(@Param("id") id: Long): Long?

    /** 한 사용자의 예약과 결제를 최신순으로. 좌석, 공연, 결제를 한 번에 읽는다. */
    @Query("$SELECT_DETAIL where r.user.id = :userId order by r.id desc")
    fun findDetailsByUserId(@Param("userId") userId: Long, pageable: Pageable): List<ReservationDetail>

    @Query("$SELECT_DETAIL where r.id = :id")
    fun findDetail(@Param("id") id: Long): ReservationDetail?

    /** 이 사용자가 이 공연에서 산 좌석(취소가 끝나지 않은 것 포함). 1인당 선점 수에 포함한다. */
    @Query("select r.activeSeatId from Reservation r where r.user.id = :userId and r.concert.id = :concertId and r.activeSeatId is not null")
    fun findActiveSeatIds(@Param("userId") userId: Long, @Param("concertId") concertId: Long): List<Long>

    @Query("select r.activeSeatId from Reservation r where r.id = :id")
    fun findActiveSeatId(@Param("id") id: Long): Long?

    /** 취소 시작. 1이면 이 요청이 CONFIRMED를 CANCELLING으로 바꾼 것이다. */
    @Modifying(clearAutomatically = true)
    @Query("update Reservation r set r.status = :cancelling where r.id = :id and r.status = :confirmed")
    fun markCancelling(
        @Param("id") id: Long,
        @Param("cancelling") cancelling: ReservationStatus = ReservationStatus.CANCELLING,
        @Param("confirmed") confirmed: ReservationStatus = ReservationStatus.CONFIRMED,
    ): Int

    /** 취소 완료. 1일 때만 좌석을 다시 판매 가능으로 돌린다. 늦게 끝난 두 번째 시도가 이미 다시 팔린 좌석을 풀지 않게 한다. */
    @Modifying(clearAutomatically = true)
    @Query("update Reservation r set r.status = :cancelled, r.activeSeatId = null where r.id = :id and r.status = :cancelling")
    fun markCancelled(
        @Param("id") id: Long,
        @Param("cancelled") cancelled: ReservationStatus = ReservationStatus.CANCELLED,
        @Param("cancelling") cancelling: ReservationStatus = ReservationStatus.CANCELLING,
    ): Int

    @Query("select r.id from Reservation r where r.status = :status order by r.id")
    fun findIdsByStatus(@Param("status") status: ReservationStatus, limit: Limit): List<Long>

    companion object {
        const val SELECT_DETAIL =
            "select new com.ticketrush.reservation.infrastructure.ReservationDetail(" +
                "r.id, r.status, r.createdAt, c.id, c.title, c.venue, c.performedAt, " +
                "s.id, s.section, s.row, s.number, s.grade, s.price, p.status, p.amount, p.refundedAt) " +
                "from Reservation r join r.concert c join r.seat s left join Payment p on p.reservation = r"
    }
}
