package com.tikkle.auth;

import com.tikkle.auth.entity.RefreshToken;
import com.tikkle.auth.repository.RefreshTokenRepository;
import com.tikkle.global.security.jwt.JwtProvider;
import com.tikkle.support.IntegrationTest;
import com.tikkle.user.entity.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 리프레시 토큰이 Redis 에 저장되는 형식을 고정합니다.
 * 형식이 바뀌면 배포 전에 로그인한 사용자가 모두 로그아웃되므로, 이미 저장된 토큰으로 재발급되는지 확인합니다.
 */
class RefreshTokenStorageTest extends IntegrationTest {

    private static final String KEY_PREFIX = "refresh_token:";
    private static final long EXPIRATION_SECONDS = 600;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JwtProvider jwtProvider;

    private User user;
    private String refreshToken;

    @BeforeEach
    void setUp() {
        user = testData.createUser();
        refreshToken = jwtProvider.createRefreshToken(user.getId());
    }

    @Test
    @DisplayName("리프레시 토큰을 정해진 형식의 문자열 필드로 저장한다")
    void storesRefreshTokenInFixedFormat() {
        refreshTokenRepository.save(RefreshToken.builder()
                .userId(user.getId())
                .token(refreshToken)
                .expiration(EXPIRATION_SECONDS)
                .build());

        assertThat(redisTemplate.<String, String>opsForHash().entries(KEY_PREFIX + user.getId()))
                .isEqualTo(storedFields());
    }

    @Test
    @DisplayName("배포 전에 저장된 리프레시 토큰으로 토큰을 재발급한다")
    void reissuesWithTokenStoredBeforeDeployment() throws Exception {
        redisTemplate.opsForHash().putAll(KEY_PREFIX + user.getId(), storedFields());

        mockMvc.perform(post("/api/auth/reissue")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + refreshToken + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.refreshToken").isNotEmpty());
    }

    private Map<String, String> storedFields() {
        return Map.of(
                "_class", RefreshToken.class.getName(),
                "userId", String.valueOf(user.getId()),
                "token", refreshToken,
                "expiration", String.valueOf(EXPIRATION_SECONDS));
    }
}
