package com.ticketrush.payment.infrastructure

import com.ticketrush.payment.domain.Payment
import com.ticketrush.payment.domain.PaymentStatus
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.LocalDateTime

interface PaymentRepository : JpaRepository<Payment, Long> {
    fun findByUserIdAndIdempotencyKey(userId: Long, idempotencyKey: String): Payment?

    /** 승인 시작 표시. 1이면 이 요청이 PG 승인을 호출할 권한을 얻은 것이다. 동시에 들어온 나머지는 0. */
    @Modifying(clearAutomatically = true)
    @Query(
        "update Payment p set p.approvalStartedAt = :now " +
            "where p.id = :id and p.status = :pending and p.approvalStartedAt is null",
    )
    fun markApprovalStarted(
        @Param("id") id: Long,
        @Param("now") now: LocalDateTime,
        @Param("pending") pending: PaymentStatus = PaymentStatus.PENDING,
    ): Int

    /** 승인 시작 후 [before]보다 오래 끝나지 않은 결제를 다시 잡는다 (서버가 승인 도중 죽은 경우). 1이면 정리 권한을 얻음. */
    @Modifying(clearAutomatically = true)
    @Query(
        "update Payment p set p.approvalStartedAt = :now " +
            "where p.id = :id and p.status = :pending and p.approvalStartedAt < :before",
    )
    fun reclaimStuckApproval(
        @Param("id") id: Long,
        @Param("before") before: LocalDateTime,
        @Param("now") now: LocalDateTime,
        @Param("pending") pending: PaymentStatus = PaymentStatus.PENDING,
    ): Int

    /** 승인 요청 없이 [before]보다 오래된 결제. */
    @Query("select p.id from Payment p where p.status = :pending and p.approvalStartedAt is null and p.createdAt < :before")
    fun findAbandonedIds(
        @Param("before") before: LocalDateTime,
        @Param("pending") pending: PaymentStatus = PaymentStatus.PENDING,
    ): List<Long>

    /** 승인을 시작했지만 [before]가 지나도록 끝나지 않은 결제. */
    @Query("select p.id from Payment p where p.status = :pending and p.approvalStartedAt < :before")
    fun findStuckApprovalIds(
        @Param("before") before: LocalDateTime,
        @Param("pending") pending: PaymentStatus = PaymentStatus.PENDING,
    ): List<Long>

    fun findByReservationId(reservationId: Long): Payment?

    /**
     * 환불 시작 표시. 1이면 이 요청이 PG 취소를 호출할 권한을 얻은 것이다.
     * [staleBefore]보다 먼저 시작한 시도는 도중에 끊긴 것으로 보고 다시 잡는다.
     */
    @Modifying(clearAutomatically = true)
    @Query(
        "update Payment p set p.refundStartedAt = :now where p.id = :id and p.status = :success " +
            "and (p.refundStartedAt is null or p.refundStartedAt < :staleBefore)",
    )
    fun markRefundStarted(
        @Param("id") id: Long,
        @Param("now") now: LocalDateTime,
        @Param("staleBefore") staleBefore: LocalDateTime,
        @Param("success") success: PaymentStatus = PaymentStatus.SUCCESS,
    ): Int

    /** PG가 취소에 실패했다. 시작 표시를 지워 바로 다시 시도할 수 있게 한다. 다른 시도가 이미 이어받았으면 건드리지 않는다. */
    @Modifying(clearAutomatically = true)
    @Query("update Payment p set p.refundStartedAt = null where p.id = :id and p.status = :success and p.refundStartedAt = :startedAt")
    fun clearRefundStarted(
        @Param("id") id: Long,
        @Param("startedAt") startedAt: LocalDateTime,
        @Param("success") success: PaymentStatus = PaymentStatus.SUCCESS,
    ): Int

    @Modifying(clearAutomatically = true)
    @Query("update Payment p set p.status = :refunded, p.refundedAt = :now where p.id = :id")
    fun markRefunded(
        @Param("id") id: Long,
        @Param("now") now: LocalDateTime,
        @Param("refunded") refunded: PaymentStatus = PaymentStatus.REFUNDED,
    ): Int
}
