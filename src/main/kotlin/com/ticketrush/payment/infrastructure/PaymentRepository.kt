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
}
