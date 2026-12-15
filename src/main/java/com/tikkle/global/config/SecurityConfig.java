package com.tikkle.global.config;

import com.tikkle.global.security.jwt.JwtAuthenticationFilter;
import com.tikkle.global.security.CustomAccessDeniedHandler;
import com.tikkle.global.security.CustomAuthenticationEntryPoint;
import jakarta.servlet.DispatcherType;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.util.Arrays;

@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {
    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final CustomAuthenticationEntryPoint customAuthenticationEntryPoint;
    private final CustomAccessDeniedHandler customAccessDeniedHandler;
    private final Environment environment;

    private static final String[] PERMIT_ALL_URLS = {
            "/api/auth/reissue",
            "/api/auth/signup",
            "/api/auth/login",
            "/api/auth/sms/**",
            "/api/auth/password/reset-sms/send",
            "/api/auth/password/reset-sms/verify",
            "/api/auth/password/reset",
            // 헬스체크. 운영에서는 관리 포트(서버 안에서만 열림)에만 있어 밖에서는 보이지 않는다
            "/actuator/health",
            "/actuator/health/**"
    };

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        boolean isLocal = Arrays.asList(environment.getActiveProfiles()).contains("local");

        http
                .cors(Customizer.withDefaults())
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    // SSE 스트림이 끝나거나 끊기면 컨테이너가 같은 요청을 다시 디스패치한다.
                    // 원 요청은 이미 인가를 통과했고, JWT 필터는 재디스패치를 건너뛰므로 여기서 막으면 거부 오류만 남는다
                    auth.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll();
                    auth.requestMatchers(PERMIT_ALL_URLS).permitAll();
                    auth.requestMatchers(HttpMethod.POST, "/api/payments").permitAll();
                    // 테스트 토큰과 API 문서는 로컬에서만 연다. 운영은 문서 자체를 꺼 두어 허용 목록에도 두지 않는다
                    if (isLocal) {
                        auth.requestMatchers("/api/auth/test-token", "/api/auth/test-signup", "/api/test/**").permitAll();
                        auth.requestMatchers("/swagger-ui/**", "/v3/api-docs/**").permitAll();
                    }
                    auth.anyRequest().authenticated();
                })
                .exceptionHandling(exception -> exception
                        .authenticationEntryPoint(customAuthenticationEntryPoint)
                        .accessDeniedHandler(customAccessDeniedHandler)
                )
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }
}