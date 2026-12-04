package com.ticketrush.seat

import com.ticketrush.common.security.JwtTokenProvider
import com.ticketrush.concert.domain.Concert
import com.ticketrush.concert.infrastructure.ConcertRepository
import com.ticketrush.seat.infrastructure.SeatRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.LocalDateTime

/**
 * 같은 좌석(콘서트, 구역, 열, 번호)을 두 번 등록하면 DB 유니크 제약으로 막히고 409가 나가는지 확인한다.
 * 실행하려면 PostgreSQL/Redis가 떠 있어야 한다 (docker compose up -d).
 */
@SpringBootTest
@AutoConfigureMockMvc
class SeatDuplicateRegistrationTest {
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwtTokenProvider: JwtTokenProvider
    @Autowired lateinit var concertRepository: ConcertRepository
    @Autowired lateinit var seatRepository: SeatRepository

    private val body = """
        {"seats":[{"section":"A","row":"1","number":1,"grade":"VIP","price":150000}]}
    """.trimIndent()

    @Test
    fun `같은 좌석을 두 번 일괄 등록하면 두 번째는 409이고 좌석은 한 행만 남는다`() {
        val concertId = newConcertId()
        val adminToken = jwtTokenProvider.createAccessToken(1L, "ADMIN")

        mockMvc.perform(
            post("/api/admin/concerts/$concertId/seats")
                .header("Authorization", "Bearer $adminToken")
                .contentType(MediaType.APPLICATION_JSON).content(body),
        ).andExpect(status().isCreated)

        mockMvc.perform(
            post("/api/admin/concerts/$concertId/seats")
                .header("Authorization", "Bearer $adminToken")
                .contentType(MediaType.APPLICATION_JSON).content(body),
        ).andExpect(status().isConflict)

        assertThat(seatRepository.findByConcertId(concertId)).hasSize(1)
    }

    private fun newConcertId(): Long =
        requireNotNull(
            concertRepository.save(
                Concert(
                    title = "dup-test",
                    artist = "a",
                    venue = "v",
                    performedAt = LocalDateTime.now().plusDays(30),
                    ticketOpenAt = LocalDateTime.now().minusMinutes(1),
                ),
            ).id,
        )
}
