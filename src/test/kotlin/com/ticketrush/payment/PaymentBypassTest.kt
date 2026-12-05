package com.ticketrush.payment

import com.ticketrush.common.security.JwtTokenProvider
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

/** 결제 단계가 생긴 뒤에는 결제 없이 예약을 바로 확정하는 API가 없어야 한다. */
@SpringBootTest
@AutoConfigureMockMvc
class PaymentBypassTest {
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwtTokenProvider: JwtTokenProvider

    @Test
    fun `결제 없이 예약을 확정하는 POST api reservations는 없다`() {
        val token = jwtTokenProvider.createAccessToken(1, "USER")
        val status = mockMvc.perform(
            post("/api/reservations").header("Authorization", "Bearer $token")
                .contentType(MediaType.APPLICATION_JSON).content("""{"seatId":1}"""),
        ).andReturn().response.status
        assertThat(status).isIn(404, 405)
    }

    @Test
    fun `결제 요청에 Idempotency-Key 헤더가 없으면 400이다`() {
        val token = jwtTokenProvider.createAccessToken(1, "USER")
        val status = mockMvc.perform(
            post("/api/payments").header("Authorization", "Bearer $token")
                .contentType(MediaType.APPLICATION_JSON).content("""{"seatId":1,"amount":1000}"""),
        ).andReturn().response.status
        assertThat(status).isEqualTo(400)
    }
}
