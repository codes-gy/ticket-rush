package com.ticketrush.payment.application

import com.ticketrush.payment.application.gateway.PaymentGatewayStatus
import com.ticketrush.payment.infrastructure.PaymentRepository
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import net.logstash.logback.argument.StructuredArguments.kv
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Limit
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 결과를 모르는 채로 실패 처리한 결제가 PG에 승인으로 남지 않았는지 확인한다 (docs/adr/0015).
 *
 * 예약 취소의 환불 재시도(ReservationCancelService)와 같은 구조다. 조건부 UPDATE로 권한을 잡은 한 서버만 트랜잭션 밖에서 PG를 부르고,
 * 도중에 죽으면 refund-lease가 지난 뒤 다른 서버가 이어받는다.
 *
 * - 승인: PG 취소를 보내고 다음 차례에 다시 조회한다
 * - 취소됨, 거래 없음: 늦은 승인이 올 수 있으므로 unknown-watch가 지난 뒤의 조회에서만 끝낸다
 * - 거절: 바로 끝낸다
 * - 조회나 취소 실패: 다음 차례에 다시 한다. 횟수 제한은 없다
 */
@Service
class PaymentGatewayCheckService(
    private val paymentRepository: PaymentRepository,
    private val paymentService: PaymentService,
    private val properties: PaymentProperties,
    private val transactionTemplate: TransactionTemplate,
    private val meterRegistry: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val unsettled = AtomicLong()
    private val oldestSeconds = AtomicLong()

    init {
        require(properties.refundLease > properties.gatewayTimeout.multipliedBy(2)) {
            "payment.refund-lease는 payment.gateway-timeout의 두 배보다 길어야 합니다."
        }
        RESULTS.forEach { counter(it) } // 0건이어도 지표가 보이도록 미리 등록
        Gauge.builder("ticketrush.payment.unsettled", unsettled) { it.get().toDouble() }
            .description("PG에 승인이 남았는지 확인 중인 결제 수").register(meterRegistry)
        Gauge.builder("ticketrush.payment.unsettled.oldest.seconds", oldestSeconds) { it.get().toDouble() }
            .description("확인 중인 결제 중 가장 오래된 것이 결과를 모르게 된 뒤 지난 시간(초)").register(meterRegistry)
    }

    @Scheduled(fixedDelayString = "\${payment.unknown-sweep-interval-ms:10000}")
    fun checkUnsettled() {
        paymentRepository.findDueGatewayCheckIds(LocalDateTime.now(), Limit.of(BATCH_SIZE)).forEach { id ->
            runCatching { check(id) }.onFailure {
                log.warn("PG 상태 확인 실패", kv("event", "payment_check_failed"), kv("paymentId", id), it)
            }
        }
        unsettled.set(paymentRepository.countByGatewayNextCheckAtIsNotNull())
        oldestSeconds.set(paymentRepository.findOldestUnsettledAt()?.let { Duration.between(it, LocalDateTime.now()).seconds } ?: 0)
    }

    /** 확인 권한을 [leaseUntil]까지 잡는다. 다른 서버가 잡았거나 아직 때가 아니면 false. */
    fun claim(paymentId: Long, now: LocalDateTime, leaseUntil: LocalDateTime): Boolean =
        transactionTemplate.execute { paymentRepository.claimGatewayCheck(paymentId, now, leaseUntil) } == 1

    private fun check(paymentId: Long) {
        // PostgreSQL timestamp는 마이크로초까지라, 나중에 같은 값으로 비교하려고 미리 자른다.
        val now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS)
        val leaseUntil = now.plus(properties.refundLease)
        if (!claim(paymentId, now, leaseUntil)) return

        val payment = paymentRepository.findById(paymentId).get()
        val watched = !now.isBefore(payment.gatewayUnknownAt!!.plus(properties.unknownWatch))
        val result = try {
            when (paymentService.lookup(payment)) {
                PaymentGatewayStatus.APPROVED -> {
                    paymentService.refund(payment, payment.failureReason ?: "UNKNOWN_RESULT")
                    log.warn("PG에 남아 있던 승인을 취소", kv("event", "payment_late_approval_cancelled"), kv("paymentId", paymentId))
                    CANCELLED
                }
                PaymentGatewayStatus.DECLINED -> SETTLED
                PaymentGatewayStatus.CANCELLED, PaymentGatewayStatus.NOT_FOUND -> if (watched) SETTLED else WAITING
            }
        } catch (e: Exception) {
            val args = arrayOf(kv("event", "payment_check_failed"), kv("paymentId", paymentId), kv("unknownSince", payment.gatewayUnknownAt.toString()), e)
            // 지켜보는 시간이 지났는데도 확인하지 못하면 사람이 봐야 한다.
            if (watched) log.error("PG 상태 확인이 계속 실패", *args) else log.warn("PG 상태 확인 실패, 재시도 대기", *args)
            ERROR
        }

        val next = if (result == SETTLED) null else LocalDateTime.now().plus(properties.unknownCheckInterval)
        if (transactionTemplate.execute { paymentRepository.finishGatewayCheck(paymentId, leaseUntil, next) } != 1) {
            log.warn("PG 상태 확인이 유효 시간을 넘겨 다른 서버가 이어받음", kv("event", "payment_check_lease_lost"), kv("paymentId", paymentId))
            return
        }
        counter(result).increment()
        if (result == SETTLED) log.info("PG에 남은 승인 없음을 확인", kv("event", "payment_check_settled"), kv("paymentId", paymentId))
    }

    private fun counter(result: String): Counter =
        Counter.builder("ticketrush.payment.gateway.check").description("결과를 모르는 결제의 PG 확인 결과")
            .tag("result", result).register(meterRegistry)

    companion object {
        private const val BATCH_SIZE = 100
        private const val CANCELLED = "cancelled"
        private const val WAITING = "waiting"
        private const val SETTLED = "settled"
        private const val ERROR = "error"
        private val RESULTS = listOf(CANCELLED, WAITING, SETTLED, ERROR)
    }
}
