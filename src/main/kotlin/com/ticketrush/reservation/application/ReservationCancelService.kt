package com.ticketrush.reservation.application

import com.ticketrush.common.exception.ConflictException
import com.ticketrush.payment.application.PaymentProperties
import com.ticketrush.payment.application.PaymentService
import com.ticketrush.payment.domain.Payment
import com.ticketrush.payment.infrastructure.PaymentRepository
import com.ticketrush.reservation.domain.ReservationStatus
import com.ticketrush.reservation.infrastructure.ReservationRepository
import com.ticketrush.reservation.presentation.ReservationDetailResponse
import com.ticketrush.seat.application.stream.SeatChangePublisher
import com.ticketrush.seat.infrastructure.SeatRepository
import net.logstash.logback.argument.StructuredArguments.kv
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Limit
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeoutException

/**
 * 예약 취소 (docs/adr/0011).
 *
 * 1. 트랜잭션 1: 예약 CONFIRMED -> CANCELLING, 결제에 환불 시작 표시. 둘 다 조건부 UPDATE라 동시에 여러 번 와도 하나만 진행한다.
 * 2. 트랜잭션 밖: PG 취소. 결제마다 고정된 멱등성 키를 쓰므로 응답을 못 받아 다시 보내도 PG는 한 번만 환불한다.
 * 3. 트랜잭션 2: 예약 CANCELLED + 좌석 AVAILABLE + 결제 REFUNDED. 커밋 뒤 좌석 변경을 알린다.
 *
 * 환불이 끝나기 전에는 좌석이 SOLD로 남아 다른 사용자가 선점할 수 없다. 2가 실패하면 CANCELLING으로 남고,
 * 사용자가 다시 취소하거나 [retryCancelling]이 1부터 이어간다.
 */
@Service
class ReservationCancelService(
    private val reservationService: ReservationService,
    private val reservationRepository: ReservationRepository,
    private val paymentRepository: PaymentRepository,
    private val seatRepository: SeatRepository,
    private val paymentService: PaymentService,
    private val seatChangePublisher: SeatChangePublisher,
    private val paymentProperties: PaymentProperties,
    private val transactionTemplate: TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    init {
        require(paymentProperties.refundLease > paymentProperties.gatewayTimeout) { "payment.refund-lease는 payment.gateway-timeout보다 길어야 합니다." }
    }

    fun cancel(userId: Long, reservationId: Long): ReservationDetailResponse {
        val reservation = reservationService.findOne(userId, reservationId)
        when (reservation.status) {
            ReservationStatus.CANCELLED -> return reservation
            ReservationStatus.PENDING -> throw ConflictException("아직 확정되지 않은 예약입니다. (id=$reservationId)")
            ReservationStatus.CONFIRMED -> if (!reservation.performedAt.isAfter(LocalDateTime.now())) {
                throw ConflictException("공연이 시작된 뒤에는 취소할 수 없습니다. (id=$reservationId)")
            }
            ReservationStatus.CANCELLING -> Unit
        }
        proceed(reservationId)
        return reservationService.findOne(userId, reservationId)
    }

    /** 끝나지 않은 취소를 다시 시도한다. 여러 서버에서 돌아도 환불 시작 표시를 잡은 한 곳만 PG를 부른다. */
    @Scheduled(fixedDelayString = "\${payment.refund-retry-interval-ms:60000}")
    fun retryCancelling() {
        reservationRepository.findIdsByStatus(ReservationStatus.CANCELLING, Limit.of(RETRY_BATCH_SIZE)).forEach { id ->
            runCatching { proceed(id) }.onFailure {
                log.warn("예약 취소 재시도 실패", kv("event", "reservation_cancel_retry_failed"), kv("reservationId", id), it)
            }
        }
    }

    private fun proceed(reservationId: Long) {
        // PostgreSQL timestamp는 마이크로초까지라, 나중에 같은 값으로 비교하려고 미리 자른다.
        val startedAt = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS)
        val payment = transactionTemplate.execute {
            reservationRepository.markCancelling(reservationId)
            val payment = paymentRepository.findByReservationId(reservationId)
            if (payment == null) {
                complete(reservationId, null)
                return@execute null
            }
            val staleBefore = startedAt.minus(paymentProperties.refundLease)
            val cancelling = payment.reservation.status == ReservationStatus.CANCELLING
            payment.takeIf { cancelling && paymentRepository.markRefundStarted(it.id!!, startedAt, staleBefore) == 1 }
        }
        if (payment == null) {
            publishSeatChange(reservationId)
            return
        }

        val paymentId = payment.id!!
        try {
            paymentService.refund(payment)
        } catch (e: Exception) {
            // 응답이 늦은 것이면 아직 처리 중일 수 있어 시작 표시를 남긴다. refund-lease가 지나면 다시 시도한다.
            if (e !is TimeoutException) transactionTemplate.execute { paymentRepository.clearRefundStarted(paymentId, startedAt) }
            log.warn(
                "PG 환불 실패, 재시도 대기",
                kv("event", "reservation_refund_failed"), kv("reservationId", reservationId), kv("paymentId", paymentId), e,
            )
            return
        }

        transactionTemplate.execute { complete(reservationId, payment) }
        publishSeatChange(reservationId)
        log.info("예약 취소 완료", kv("event", "reservation_cancelled"), kv("reservationId", reservationId), kv("paymentId", paymentId))
    }

    private fun complete(reservationId: Long, payment: Payment?) {
        val seatId = reservationRepository.findActiveSeatId(reservationId)
        if (reservationRepository.markCancelled(reservationId) != 1) return
        if (seatId != null) seatRepository.releaseSold(seatId)
        if (payment != null) paymentRepository.markRefunded(payment.id!!, LocalDateTime.now())
    }

    private fun publishSeatChange(reservationId: Long) {
        val detail = reservationRepository.findDetail(reservationId) ?: return
        if (detail.status == ReservationStatus.CANCELLED) seatChangePublisher.publish(detail.concertId, listOf(detail.seatId))
    }

    companion object {
        private const val RETRY_BATCH_SIZE = 100
    }
}
