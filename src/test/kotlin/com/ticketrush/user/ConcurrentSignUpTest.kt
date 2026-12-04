package com.ticketrush.user

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 같은 이메일로 동시에 가입하면 existsByEmail 확인을 모두 통과한 뒤 DB 유니크 위반이 난다.
 * 이때 500이 아니라 409가 나가야 한다. 실행하려면 PostgreSQL/Redis가 떠 있어야 한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ConcurrentSignUpTest {
    @Autowired lateinit var mockMvc: MockMvc

    @Test
    fun `같은 이메일로 동시에 가입하면 한 건만 201이고 나머지는 409다 (500 없음)`() {
        val email = "race-${UUID.randomUUID()}@example.com"
        val body = """{"email":"$email","password":"password123","name":"race"}"""
        val threads = 20
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        try {
            val futures = List(threads) {
                pool.submit(
                    Callable {
                        start.await()
                        mockMvc.perform(
                            post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body),
                        ).andReturn().response.status
                    },
                )
            }
            start.countDown()
            val statuses = futures.map { it.get(30, TimeUnit.SECONDS) }

            assertThat(statuses.count { it == 201 }).isEqualTo(1)
            assertThat(statuses.filter { it != 201 }).allMatch { it == 409 }
        } finally {
            pool.shutdownNow()
        }
    }
}
