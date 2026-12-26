package com.ticketrush.payment.application

import com.ticketrush.common.exception.BadRequestException
import com.ticketrush.common.exception.ConflictException
import com.ticketrush.common.exception.ForbiddenException
import com.ticketrush.common.exception.NotFoundException
import com.ticketrush.concert.infrastructure.ConcertRepository
import com.ticketrush.payment.application.gateway.PaymentApproveRequest
import com.ticketrush.payment.application.gateway.PaymentGateway
import com.ticketrush.payment.application.gateway.PaymentGatewayResult
import com.ticketrush.payment.application.gateway.PaymentGatewayStatus
import com.ticketrush.payment.domain.Payment
import com.ticketrush.payment.domain.PaymentStatus
import com.ticketrush.payment.infrastructure.PaymentRepository
import com.ticketrush.payment.presentation.PaymentResponse
import com.ticketrush.reservation.domain.Reservation
import com.ticketrush.reservation.domain.ReservationStatus
import com.ticketrush.reservation.infrastructure.ReservationRepository
import com.ticketrush.seat.application.hold.SeatHold
import com.ticketrush.seat.application.hold.SeatHoldService
import com.ticketrush.seat.domain.SeatStatus
import com.ticketrush.seat.infrastructure.SeatRepository
import com.ticketrush.user.infrastructure.UserRepository
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import jakarta.annotation.PreDestroy
import net.logstash.logback.argument.StructuredArguments.kv
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 결제 흐름 (docs/adr/0008).
 *
 * 1. 결제 요청 [request]: 선점자 확인, 금액 = 좌석 가격 확인, 예약(PENDING) + 결제(PENDING) 생성.
 *    (user_id, Idempotency-Key) 유니크로 재시도해도 결제는 하나다.
 * 2. 결제 승인 [approve]:
 *    - approval_started_at을 조건부 UPDATE로 채운 요청만 진행 (동시 승인 요청에도 PG 호출은 1번)
 *    - 이 결제를 만든 선점이 그대로인지 확인 + 연장(claimForConfirm). 아니면 PG를 부르지 않고 실패. 승인 중에는 사용자가 선점을 풀 수 없다
 *    - 금액 재확인 후 PG 승인 호출 (타임아웃 payment.gateway-timeout)
 *    - 승인: 한 트랜잭션에서 좌석 SOLD + 예약 CONFIRMED(active_seat_id) + 결제 SUCCESS, 커밋 후 선점 해제
 *    - 거절, 타임아웃, 오류, 확정 실패: 결제 FAILED + 예약 CANCELLED + 선점 해제
 *    - 그중 PG에 승인이 남았을 수 있는 경우(타임아웃, 오류, 승인 후 확정 실패)는 확인 대상으로 표시하고 PG 취소를 보낸다.
 *      취소가 승인보다 먼저 도착할 수 있어 [PaymentGatewayCheckService]가 PG에 남은 승인이 없을 때까지 확인한다 (docs/adr/0015)
 */
@Service
class PaymentService(
    private val paymentRepository: PaymentRepository,
    private val reservationRepository: ReservationRepository,
    private val seatRepository: SeatRepository,
    private val concertRepository: ConcertRepository,
    private val userRepository: UserRepository,
    private val seatHoldService: SeatHoldService,
    private val gateway: PaymentGateway,
    private val properties: PaymentProperties,
    private val transactionTemplate: TransactionTemplate,
    private val meterRegistry: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** PG 호출을 요청 스레드와 분리해 타임아웃을 건다. 대부분 I/O 대기라 가상 스레드를 쓴다. */
    private val gatewayExecutor = Executors.newVirtualThreadPerTaskExecutor()

    init {
        RESULTS.forEach { resultCounter(it) } // 0건이어도 지표가 보이도록 미리 등록
    }

    @PreDestroy
    fun shutdown() {
        gatewayExecutor.shutdownNow()
    }

    fun request(userId: Long, seatId: Long, amount: BigDecimal, method: String, idempotencyKey: String): PaymentResponse {
        val key = idempotencyKey.trim()
        if (key.isEmpty() || key.length > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw BadRequestException("Idempotency-Key는 1~${MAX_IDEMPOTENCY_KEY_LENGTH}자여야 합니다.")
        }
        if (!gateway.supports(method)) throw BadRequestException("지원하지 않는 결제 수단입니다. (method=$method)")

        paymentRepository.findByUserIdAndIdempotencyKey(userId, key)?.let { return replay(it, seatId, amount, method) }

        val target = seatHoldService.findTarget(seatId)
        if (target.status == SeatStatus.SOLD) throw ConflictException("이미 판매된 좌석입니다. (seatId=$seatId)")
        val price = seatRepository.findPrice(seatId) ?: throw NotFoundException("존재하지 않는 좌석입니다. (id=$seatId)")
        if (amount.compareTo(price) != 0) {
            throw BadRequestException("결제 금액이 좌석 가격과 다릅니다. (요청 $amount, 좌석 가격 $price)")
        }
        val hold = seatHoldService.currentHold(target)
        if (hold?.userId != userId) {
            throw ForbiddenException("좌석을 선점한 사용자만 결제를 요청할 수 있습니다. (seatId=$seatId)")
        }

        val paymentId = try {
            transactionTemplate.execute {
                val reservation = reservationRepository.save(
                    Reservation(
                        user = userRepository.getReferenceById(userId),
                        seat = seatRepository.getReferenceById(seatId),
                        concert = concertRepository.getReferenceById(target.concertId),
                        status = ReservationStatus.PENDING,
                        activeSeatId = null, // 확정될 때만 채운다. 버려진 결제 요청이 좌석을 막지 않게 한다.
                    ),
                )
                paymentRepository.saveAndFlush(
                    Payment(
                        reservation = reservation,
                        amount = price,
                        method = method,
                        userId = userId,
                        seatId = seatId,
                        idempotencyKey = key,
                        holdId = hold.holdId,
                    ),
                ).id!!
            }!!
        } catch (e: DataIntegrityViolationException) {
            // 같은 키로 동시에 들어온 요청 중 다른 쪽이 먼저 저장했다. 그 결제를 돌려준다.
            val existing = paymentRepository.findByUserIdAndIdempotencyKey(userId, key) ?: throw e
            return replay(existing, seatId, amount, method)
        }
        log.info("결제 요청 생성", kv("event", "payment_requested"), kv("paymentId", paymentId), kv("userId", userId), kv("seatId", seatId))
        return load(paymentId)
    }

    fun approve(userId: Long, paymentId: Long): PaymentResponse {
        val payment = paymentRepository.findById(paymentId).orElse(null)
            ?: throw NotFoundException("존재하지 않는 결제입니다. (id=$paymentId)")
        if (payment.userId != userId) throw ForbiddenException("본인의 결제만 승인할 수 있습니다.")

        if (transactionTemplate.execute { paymentRepository.markApprovalStarted(paymentId, LocalDateTime.now()) } != 1) {
            val current = load(paymentId)
            if (current.status == PaymentStatus.PENDING) {
                throw ConflictException("결제 승인을 처리하고 있습니다. 잠시 후 결과를 다시 조회해주세요. (paymentId=$paymentId)")
            }
            return current // SUCCESS/FAILED/REFUNDED: 처음 결과를 그대로 돌려준다 (멱등)
        }

        val target = seatHoldService.findTarget(payment.seatId)
        if (!seatHoldService.claimForConfirm(target, holdOf(payment))) return fail(payment, "HOLD_EXPIRED", cancelAtGateway = false)

        val price = seatRepository.findPrice(payment.seatId)
        if (price == null || payment.amount.compareTo(price) != 0) return fail(payment, "AMOUNT_MISMATCH", cancelAtGateway = false)

        val request = PaymentApproveRequest(paymentId, gatewayKey(payment), payment.amount, payment.method)
        val future = CompletableFuture.supplyAsync({ gateway.approve(request) }, gatewayExecutor)
        val result = try {
            future.get(properties.gatewayTimeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            return fail(payment, "PG_TIMEOUT", cancelAtGateway = true)
        } catch (e: ExecutionException) {
            log.warn("PG 승인 호출 오류", kv("event", "payment_gateway_error"), kv("paymentId", paymentId), e.cause)
            return fail(payment, "PG_ERROR", cancelAtGateway = true)
        }

        return when (result) {
            is PaymentGatewayResult.Declined -> fail(payment, "DECLINED:${result.reason}", cancelAtGateway = false)
            is PaymentGatewayResult.Approved -> {
                if (result.approvedAmount.compareTo(payment.amount) != 0) {
                    return fail(payment, "PG_AMOUNT_MISMATCH", cancelAtGateway = true)
                }
                try {
                    transactionTemplate.execute {
                        // 응답이 너무 늦어 정리 작업이 먼저 실패로 끝냈으면 확정하지 않는다.
                        if (paymentRepository.findForUpdate(paymentId).status != PaymentStatus.PENDING) throw ConflictException("이미 끝난 결제입니다.")
                        if (seatRepository.markSold(payment.seatId) != 1) throw ConflictException("이미 판매된 좌석입니다.")
                        val p = paymentRepository.findById(paymentId).get()
                        p.reservation.status = ReservationStatus.CONFIRMED
                        p.reservation.activeSeatId = payment.seatId
                        p.status = PaymentStatus.SUCCESS
                        p.pgTransactionId = result.transactionId
                        paymentRepository.flush()
                    }
                } catch (e: ConflictException) {
                    return fail(payment, "ALREADY_SOLD", cancelAtGateway = true)
                } catch (e: DataIntegrityViolationException) {
                    return fail(payment, "ALREADY_SOLD", cancelAtGateway = true)
                }
                seatHoldService.releaseAfterPayment(target, holdOf(payment))
                resultCounter("success").increment()
                log.info(
                    "결제 승인, 예약 확정",
                    kv("event", "payment_succeeded"), kv("paymentId", paymentId), kv("userId", userId), kv("seatId", payment.seatId),
                )
                load(paymentId)
            }
        }
    }

    /**
     * 결제를 PG에서 취소한다. 트랜잭션 밖에서 부르고, 실패나 타임아웃이면 예외를 던진다. 우리 쪽 상태는 바꾸지 않는다.
     * 언제 부르고 결과를 어떻게 남길지는 부르는 쪽(예약 취소 ReservationCancelService, 결과를 모르는 결제 확인 PaymentGatewayCheckService)이 정한다.
     */
    fun refund(payment: Payment, reason: String = "USER_CANCEL") {
        callGateway { gateway.cancel(gatewayKey(payment), reason) }
    }

    /** 결제가 PG에 어떤 상태로 남아 있는지 조회한다. [refund]와 같이 트랜잭션 밖에서 부르고, 실패나 타임아웃이면 예외를 던진다. */
    fun lookup(payment: Payment): PaymentGatewayStatus = callGateway { gateway.lookup(gatewayKey(payment)) }

    /** PG를 부르고 payment.gateway-timeout까지만 기다린다. */
    private fun <T> callGateway(call: () -> T): T =
        CompletableFuture.supplyAsync(call, gatewayExecutor).get(properties.gatewayTimeout.toMillis(), TimeUnit.MILLISECONDS)

    /**
     * 오래된 결제를 실패로 정리한다.
     * - 승인 요청 없이 request-ttl이 지난 결제: 승인 시작 표시를 먼저 잡아(동시에 들어온 승인과 겹치지 않게) EXPIRED
     * - 승인을 시작했지만 request-ttl이 지나도록 끝나지 않은 결제(승인 도중 서버 종료 등): 다시 잡아 PG 취소 후 APPROVAL_STUCK
     */
    @Scheduled(fixedDelayString = "\${payment.stale-sweep-interval-ms:60000}")
    fun expireStalePayments() {
        val now = LocalDateTime.now()
        val before = now.minus(properties.requestTtl)
        paymentRepository.findAbandonedIds(before).forEach { id ->
            if (transactionTemplate.execute { paymentRepository.markApprovalStarted(id, now) } == 1) {
                paymentRepository.findById(id).ifPresent { fail(it, "EXPIRED", cancelAtGateway = false) }
            }
        }
        paymentRepository.findStuckApprovalIds(before).forEach { id ->
            if (transactionTemplate.execute { paymentRepository.reclaimStuckApproval(id, before, now) } == 1) {
                paymentRepository.findById(id).ifPresent { fail(it, "APPROVAL_STUCK", cancelAtGateway = true) }
            }
        }
    }

    /**
     * 결제를 실패로 끝낸다. [cancelAtGateway]는 PG에 승인이 남았을 수 있다는 뜻이다.
     * 실패와 확인 대상 표시를 먼저 저장하고 좌석을 푼 뒤에 PG 취소를 보낸다. 취소가 실패하거나 그 전에 서버가 죽어도 확인 작업이 이어간다.
     */
    private fun fail(payment: Payment, reason: String, cancelAtGateway: Boolean): PaymentResponse {
        val paymentId = payment.id!!
        // 첫 취소는 이 요청이 보낸다. 그동안 확인 작업이 같은 결제를 잡지 않도록 다음 확인을 refund-lease만큼 미룬다.
        // PostgreSQL timestamp는 마이크로초까지라, 나중에 같은 값으로 비교하려고 미리 자른다.
        val now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS)
        val leaseUntil = now.plus(properties.refundLease)
        val failed = transactionTemplate.execute {
            val p = paymentRepository.findForUpdate(paymentId)
            if (p.status != PaymentStatus.PENDING) return@execute false
            p.status = PaymentStatus.FAILED
            p.failureReason = reason.take(MAX_REASON_LENGTH)
            p.reservation.status = ReservationStatus.CANCELLED
            p.reservation.activeSeatId = null
            if (cancelAtGateway) {
                p.gatewayUnknownAt = now
                p.gatewayNextCheckAt = leaseUntil
            }
            true
        }!!
        if (!failed) return load(paymentId) // 승인 요청과 정리 작업 중 다른 쪽이 먼저 끝냈다

        seatHoldService.releaseAfterPayment(seatHoldService.findTarget(payment.seatId), holdOf(payment))
        resultCounter(reason.substringBefore(':').lowercase()).increment()
        log.info(
            "결제 실패, 선점 해제",
            kv("event", "payment_failed"), kv("paymentId", paymentId), kv("userId", payment.userId),
            kv("seatId", payment.seatId), kv("reason", reason),
        )
        if (cancelAtGateway) {
            runCatching { refund(payment, reason) }.onFailure {
                log.warn("PG 취소 실패, 확인 작업이 이어감", kv("event", "payment_cancel_failed"), kv("paymentId", paymentId), it)
            }
            transactionTemplate.execute {
                paymentRepository.finishGatewayCheck(paymentId, leaseUntil, LocalDateTime.now().plus(properties.unknownCheckInterval))
            }
        }
        return load(paymentId)
    }

    private fun replay(existing: Payment, seatId: Long, amount: BigDecimal, method: String): PaymentResponse {
        if (existing.seatId != seatId || existing.amount.compareTo(amount) != 0 || existing.method != method) {
            throw ConflictException("같은 Idempotency-Key로 내용이 다른 결제 요청이 이미 있습니다.")
        }
        return load(existing.id!!)
    }

    private fun load(paymentId: Long): PaymentResponse = transactionTemplate.execute {
        val p = paymentRepository.findById(paymentId).get()
        PaymentResponse(
            paymentId = p.id!!,
            seatId = p.seatId,
            reservationId = p.reservation.id!!,
            amount = p.amount,
            status = p.status,
            reservationStatus = p.reservation.status,
            failureReason = p.failureReason,
            pgTransactionId = p.pgTransactionId,
            cancelPending = p.gatewayNextCheckAt != null,
        )
    }!!

    private fun holdOf(payment: Payment) = SeatHold(payment.userId, payment.holdId)

    /** PG 쪽 멱등성 키. 결제마다 하나로 고정해, 우리 쪽에서 재시도해도 PG가 두 번 승인하지 않게 한다. */
    private fun gatewayKey(payment: Payment) = "ticketrush-payment-${payment.id}"

    private fun resultCounter(result: String): Counter =
        Counter.builder("ticketrush.payment").description("결제 승인 결과").tag("result", result).register(meterRegistry)

    companion object {
        const val MAX_IDEMPOTENCY_KEY_LENGTH = 100
        private const val MAX_REASON_LENGTH = 250
        private val RESULTS = listOf("success", "declined", "pg_timeout", "pg_error", "hold_expired", "amount_mismatch", "already_sold", "expired", "approval_stuck")
    }
}
