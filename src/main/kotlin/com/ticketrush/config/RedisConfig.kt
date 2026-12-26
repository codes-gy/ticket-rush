package com.ticketrush.config

import com.ticketrush.seat.application.stream.SeatChangePublisher
import com.ticketrush.seat.application.stream.SeatStreamHub
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.task.SimpleAsyncTaskExecutor
import org.springframework.core.task.SyncTaskExecutor
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.core.RedisTemplate
import org.springframework.data.redis.listener.ChannelTopic
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import org.springframework.data.redis.serializer.StringRedisSerializer

/**
 * 대기열(Redis ZSET) 구현에 사용하는 RedisTemplate. QueueService가 이 빈을 그대로 사용한다.
 */
@Configuration
class RedisConfig {
    @Bean
    fun redisTemplate(connectionFactory: RedisConnectionFactory): RedisTemplate<String, String> {
        val template = RedisTemplate<String, String>()
        template.connectionFactory = connectionFactory
        template.keySerializer = StringRedisSerializer()
        template.valueSerializer = StringRedisSerializer()
        return template
    }

    /** 다른 서버에서 바뀐 좌석까지 받아 SSE 구독자에게 보낸다. 받은 내용을 적어 두기만 하므로 수신 스레드에서 바로 처리한다. */
    @Bean
    fun seatChangeListenerContainer(connectionFactory: RedisConnectionFactory, hub: SeatStreamHub): RedisMessageListenerContainer {
        val container = RedisMessageListenerContainer()
        container.setConnectionFactory(connectionFactory)
        container.setTaskExecutor(SyncTaskExecutor())
        container.setSubscriptionExecutor(SimpleAsyncTaskExecutor("seat-change-subscription-"))
        container.addMessageListener(hub, ChannelTopic(SeatChangePublisher.CHANNEL))
        return container
    }
}
