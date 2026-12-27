package com.ticketrush.common.security

import jakarta.servlet.http.HttpServletResponse
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.web.FilterChainProxy

/**
 * SSE는 요청 스레드가 필터를 빠져나오는 동안 전송 스레드가 첫 이벤트를 쓴다.
 * 보안 헤더를 그때 쓰면 두 스레드가 같은 응답 헤더를 동시에 바꿔, 구독이 드물게 끊기거나 응답 없이 멈춘다.
 */
@SpringBootTest
class SecurityHeaderOrderTest {
    @Autowired lateinit var filterChainProxy: FilterChainProxy

    @Test
    fun `보안 헤더는 컨트롤러가 실행되기 전에 이미 쓰여 있다`() {
        val request = MockHttpServletRequest("GET", "/api/concerts/1/seats/stream").apply { servletPath = "/api/concerts/1/seats/stream" }
        var headerInController: String? = null
        var reached = false

        filterChainProxy.doFilter(request, MockHttpServletResponse()) { _, response ->
            reached = true
            headerInController = (response as HttpServletResponse).getHeader("X-Content-Type-Options")
        }

        assertThat(reached).isTrue()
        assertThat(headerInController).isEqualTo("nosniff")
    }
}
