package com.ticketrush.seat.application.hold

import com.ticketrush.common.exception.ConflictException
import com.ticketrush.seat.domain.Seat
import java.time.Duration
import java.time.LocalDateTime

/**
 * 좌석 선점의 동시성 제어를 담당하는 확장 지점. 같은 좌석에 동시에 들어온 선점 요청 중 단 하나만 성공시키는 것이
 * 이 인터페이스 구현체의 유일한 책임이다. 입장 토큰 검증·SOLD 확인·응답 변환은 SeatHoldService가 한다.
 *
 * 구현체는 `seat-hold.strategy` 설정값([name])으로 고른다. 기본값은 redis (docs/adr/0007 참고).
 */
interface SeatHoldStrategy {
    /** 설정값(`seat-hold.strategy`)과 같은 이름. */
    val name: String

    /**
     * 좌석을 [ttl] 동안 선점한다. 성공하면 선점 만료 시각을, 이미 다른 사용자가 선점 중이면 null을 돌려준다.
     * 같은 사용자가 이미 선점 중이면 성공으로 보고 기존 만료 시각을 돌려준다 (연장하지 않는 멱등 동작).
     *
     * 이 공연에서 [userId]가 선점 중인 좌석과 산 좌석의 합이 `seat-hold.max-per-user`를 넘게 되면 선점하지 않고
     * [SeatHoldLimitExceededException]을 던진다. 같은 사용자가 동시에 여러 요청을 보내도 넘지 않아야 한다 (docs/adr/0012).
     */
    fun hold(concertId: Long, seatId: Long, userId: Long, ttl: Duration): LocalDateTime?

    /**
     * 사용자가 직접 해제한다. 선점한 본인일 때만 풀고, 결제 승인이 진행 중([claimForConfirm] 뒤 window 안)이면 풀지 않는다.
     * 확인과 해제는 한 번에(원자적으로) 일어나야 한다.
     */
    fun release(concertId: Long, seatId: Long, userId: Long): ReleaseResult

    /** 결제가 끝난 뒤의 정리. 지금 선점이 [hold]와 같은 선점일 때만 해제한다. 승인 진행 여부는 보지 않는다. 이미 풀렸으면 아무것도 하지 않는다. */
    fun releaseHold(concertId: Long, seatId: Long, hold: SeatHold)

    /**
     * 예약 확정(결제) 직전에 호출한다. 지금 유효한 선점이 [hold]와 같은 선점인지 확인하고, 그렇다면 선점이 최소 [window] 동안은
     * 만료되지 않도록 늘린다. 확인과 연장은 한 번에(원자적으로) 일어나야 한다. 그래야 "선점자 확인은 통과했는데 DB 확정 전에
     * 선점이 만료돼 다른 사용자가 선점에 성공하는" 틈이 생기지 않는다. 같은 선점이 아니거나 이미 만료됐으면 false.
     * 남은 시간이 [window]보다 길면 줄이지 않는다. 성공하면 [window] 동안 사용자의 [release]를 막는다. 서버가 승인 도중 죽어도
     * [window]가 지나면 저절로 풀린다.
     */
    fun claimForConfirm(concertId: Long, seatId: Long, hold: SeatHold, window: Duration): Boolean

    /** 현재 유효한 선점. 없거나 만료됐으면 null. */
    fun currentHold(concertId: Long, seatId: Long): SeatHold?

    /** 현재 유효한 선점자. 선점이 없거나 만료됐으면 null. */
    fun holderOf(concertId: Long, seatId: Long): Long? = currentHold(concertId, seatId)?.userId

    /** 좌석 목록 중 현재 선점 중인 좌석 ID (좌석 조회 화면에 HELD로 보여주기 위함). */
    fun heldSeatIds(concertId: Long, seats: List<Seat>): Set<Long>

    /** 만료된 선점을 정리하고 그 좌석들을 돌려준다. 만료를 구독자에게 알리는 데 쓴다. */
    fun releaseExpired(): List<ExpiredHold>
}

/**
 * 선점 하나. [holdId]는 선점할 때마다 새로 만드는 값이라, 같은 사용자가 같은 좌석을 풀었다가 다시 잡으면 다른 선점이 된다.
 * 이 값을 넣기 전 버전이 만든 선점과 결제는 null이고, null끼리만 같은 선점으로 본다 (docs/adr/0014).
 */
data class SeatHold(val userId: Long, val holdId: String?)

enum class ReleaseResult { RELEASED, NOT_HOLDER, CONFIRMING }

data class ExpiredHold(val concertId: Long, val seatId: Long)

class SeatHoldLimitExceededException(limit: Int) :
    ConflictException("한 공연에서 선점하거나 예매할 수 있는 좌석은 ${limit}석까지입니다.")
