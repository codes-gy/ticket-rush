package com.ticketrush.seat.stream

import com.ticketrush.seat.application.SeatService
import com.ticketrush.seat.application.stream.SeatStreamHub
import com.ticketrush.seat.application.stream.SeatStreamProperties
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.time.Duration

class SeatStreamHubTest {
    @Test
    fun `읽다가 Error가 나도 주기 작업이 멈추지 않는다`() {
        val seatService = mock(SeatService::class.java)
        `when`(seatService.findStatuses(1L, null)).thenThrow(StackOverflowError("test"))
        val hub = SeatStreamHub(seatService, SeatStreamProperties().apply { flushInterval = Duration.ofMillis(20) })
        try {
            hub.subscribe(1L)
            verify(seatService, timeout(3000).atLeast(5)).findStatuses(1L, null)
        } finally {
            hub.shutdown()
        }
    }
}
