package com.ticketrush.seat.domain

import com.ticketrush.common.BaseTimeEntity
import com.ticketrush.concert.domain.Concert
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
import jakarta.persistence.UniqueConstraint
import jakarta.persistence.Version
import java.math.BigDecimal
import java.time.LocalDateTime

@Entity
@Table(
    name = "seats",
    // 같은 콘서트에 같은 위치의 좌석이 두 행으로 생기면 그 자체로 중복 판매가 가능해지므로 DB에서 먼저 막는다.
    uniqueConstraints = [
        UniqueConstraint(name = "uk_seats_position", columnNames = ["concert_id", "section", "seat_row", "number"]),
    ],
)
class Seat(
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "concert_id", nullable = false)
    val concert: Concert,

    @Column(nullable = false)
    val section: String,

    @Column(name = "seat_row", nullable = false)
    val row: String,

    @Column(nullable = false)
    val number: Int,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    val grade: SeatGrade,

    @Column(nullable = false)
    val price: BigDecimal,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: SeatStatus = SeatStatus.AVAILABLE,

    /**
     * JPA 더티 체킹으로 좌석을 수정할 때의 동시 수정 감지용. 좌석 선점 자체는 이 컬럼이 아니라
     * SeatHoldStrategy(Redis SET NX 또는 DB 조건부 UPDATE)로 제어한다 (docs/adr/0007 참고).
     */
    @Version
    var version: Long = 0,
) : BaseTimeEntity() {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    /**
     * DB 조건부 UPDATE 전략(seat-hold.strategy=db)에서만 쓰는 선점 정보. Redis 전략에서는 선점 상태가
     * Redis 키에만 있고 아래 네 컬럼과 status는 결제 확정(SOLD) 전까지 AVAILABLE 그대로다.
     */
    @Column(name = "held_by_user_id")
    var heldByUserId: Long? = null
        protected set

    @Column(name = "hold_expires_at")
    var holdExpiresAt: LocalDateTime? = null
        protected set

    /** 선점할 때마다 새로 만드는 값. 이 컬럼이 생기기 전의 선점은 null이다 (docs/adr/0014). */
    @Column(name = "hold_id", length = 36)
    var holdId: String? = null
        protected set

    /** 이 시각까지는 결제 승인이 진행 중이라 사용자가 선점을 풀 수 없다. */
    @Column(name = "hold_confirming_until")
    var holdConfirmingUntil: LocalDateTime? = null
        protected set
}

enum class SeatGrade { VIP, R, S, A }
enum class SeatStatus { AVAILABLE, HELD, SOLD }
