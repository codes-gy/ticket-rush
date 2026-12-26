package com.ticketrush.payment.infrastructure

import com.ticketrush.payment.domain.Payment
import com.ticketrush.payment.domain.PaymentStatus
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Limit
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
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

    /** 결과를 저장하기 전에 행을 잠그고 읽는다. 승인 요청과 정리 작업이 같은 결제를 서로 다른 결과로 덮어쓰지 않게 한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    fun findForUpdate(@Param("id") id: Long): Payment

    /** PG 상태를 확인할 때가 된 결제. 오래 기다린 것부터라 계속 실패하는 결제가 다른 결제를 막지 않는다. */
    @Query("select p.id from Payment p where p.gatewayNextCheckAt <= :now order by p.gatewayNextCheckAt")
    fun findDueGatewayCheckIds(@Param("now") now: LocalDateTime, limit: Limit): List<Long>

    /** PG 확인 권한을 [leaseUntil]까지 잡는다. 1이면 이 요청이 확인한다. 동시에 들어온 나머지는 0. */
    @Modifying(clearAutomatically = true)
    @Query(
        "update Payment p set p.gatewayNextCheckAt = :leaseUntil " +
            "where p.id = :id and p.status = :failed and p.gatewayNextCheckAt <= :now",
    )
    fun claimGatewayCheck(
        @Param("id") id: Long,
        @Param("now") now: LocalDateTime,
        @Param("leaseUntil") leaseUntil: LocalDateTime,
        @Param("failed") failed: PaymentStatus = PaymentStatus.FAILED,
    ): Int

    /** 확인을 마치고 다음 확인 시각을 정한다. null이면 끝난 것이다. 그 사이 다른 서버가 이어받았으면 건드리지 않는다. */
    @Modifying(clearAutomatically = true)
    @Query("update Payment p set p.gatewayNextCheckAt = :next where p.id = :id and p.gatewayNextCheckAt = :leaseUntil")
    fun finishGatewayCheck(
        @Param("id") id: Long,
        @Param("leaseUntil") leaseUntil: LocalDateTime,
        @Param("next") next: LocalDateTime?,
    ): Int

    fun countByGatewayNextCheckAtIsNotNull(): Long

    @Query("select min(p.gatewayUnknownAt) from Payment p where p.gatewayNextCheckAt is not null")
    fun findOldestUnsettledAt(): LocalDateTime?
}
