package com.ticketrush.concert.domain

import com.ticketrush.common.BaseTimeEntity
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.LocalDateTime

@Entity
@Table(name = "concerts")
class Concert(
    @Column(nullable = false)
    var title: String,

    @Column(nullable = false)
    var artist: String,

    @Column(nullable = false)
    var venue: String,

    @Column(nullable = false)
    var performedAt: LocalDateTime,

    /** 대기열 오픈 및 예매 시작 시각. 이 시각 전에는 대기열에 등록할 수 없다 ([isQueueOpen]). */
    @Column(nullable = false)
    var ticketOpenAt: LocalDateTime,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: ConcertStatus = ConcertStatus.SCHEDULED,
) : BaseTimeEntity() {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    /** 티켓 오픈 시각이 지났고 아직 판매 중일 수 있는 상태(매진/종료가 아님)일 때만 대기열 진입을 허용한다. */
    fun isQueueOpen(now: LocalDateTime): Boolean =
        !now.isBefore(ticketOpenAt) && status != ConcertStatus.SOLD_OUT && status != ConcertStatus.CLOSED
}

enum class ConcertStatus { SCHEDULED, ON_SALE, SOLD_OUT, CLOSED }
