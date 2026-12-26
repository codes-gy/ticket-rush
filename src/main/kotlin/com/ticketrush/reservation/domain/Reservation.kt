package com.ticketrush.reservation.domain

import com.ticketrush.common.BaseTimeEntity
import com.ticketrush.concert.domain.Concert
import com.ticketrush.seat.domain.Seat
import com.ticketrush.user.domain.User
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table

@Entity
@Table(name = "reservations")
class Reservation(
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    val user: User,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "seat_id", nullable = false)
    val seat: Seat,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "concert_id", nullable = false)
    val concert: Concert,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: ReservationStatus = ReservationStatus.PENDING,

    /**
     * 한 좌석에 유효한 예약은 하나뿐이어야 한다는 최종 안전망. 유효한(취소되지 않은) 예약이면 seat_id와 같은 값,
     * 취소되면 null로 둔다. PostgreSQL 유니크 제약은 NULL끼리는 겹쳐도 되므로, 취소 후 재판매는 막지 않으면서
     * Redis 선점 상태와 DB가 어긋나더라도 같은 좌석의 두 번째 유효 예약은 INSERT 단계에서 막힌다.
     */
    @Column(name = "active_seat_id", unique = true)
    var activeSeatId: Long? = null,
) : BaseTimeEntity() {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set
}

/**
 * PENDING -> CONFIRMED | CANCELLED(결제 실패), CONFIRMED -> CANCELLING(환불 중) -> CANCELLED.
 * CANCELLING인 동안에는 좌석이 SOLD로 남고 activeSeatId도 유지된다. 값을 추가할 때는 check 제약도 마이그레이션으로 바꾼다.
 */
enum class ReservationStatus { PENDING, CONFIRMED, CANCELLING, CANCELLED }
