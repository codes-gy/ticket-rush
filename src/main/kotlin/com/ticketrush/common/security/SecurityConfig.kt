package com.ticketrush.common.security

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.ObjectPostProcessor
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.security.web.header.HeaderWriterFilter

@Configuration
@EnableWebSecurity
class SecurityConfig(
    private val jwtTokenProvider: JwtTokenProvider,
) {
    @Bean
    fun passwordEncoder(): PasswordEncoder = BCryptPasswordEncoder()

    @Bean
    fun securityFilterChain(http: HttpSecurity): SecurityFilterChain {
        http
            .csrf { it.disable() }
            .headers { it.withObjectPostProcessor(writeHeadersFirst) }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests { authorize ->
                authorize
                    // 회원가입/로그인, 헬스체크는 인증 없이 접근 가능
                    .requestMatchers("/health", "/api/auth/**").permitAll()
                    // Actuator: health와 Prometheus 수집만 연다 (노출 목록 자체도 application.yml에서 health,info,prometheus로 제한)
                    .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/prometheus").permitAll()
                    // 콘서트/좌석 조회(GET)는 누구나 가능 (예매하려면 결국 로그인해야 하지만, 둘러보는 건 자유롭게)
                    .requestMatchers(HttpMethod.GET, "/api/concerts/**").permitAll()
                    // 관리자 전용 API
                    .requestMatchers("/api/admin/**").hasRole("ADMIN")
                    .anyRequest().authenticated()
            }
            .addFilterBefore(JwtAuthenticationFilter(jwtTokenProvider), UsernamePasswordAuthenticationFilter::class.java)

        return http.build()
    }

    /**
     * 보안 헤더를 컨트롤러 실행 전에 쓴다. 기본값은 응답이 나갈 때나 필터를 빠져나올 때 쓰는데,
     * SSE는 그 사이 전송 스레드가 같은 응답에 첫 이벤트를 써서 헤더가 깨지고 구독이 멈춘다 (docs/adr/0013).
     */
    private val writeHeadersFirst = object : ObjectPostProcessor<HeaderWriterFilter> {
        override fun <O : HeaderWriterFilter> postProcess(filter: O): O = filter.apply { setShouldWriteHeadersEagerly(true) }
    }
}
