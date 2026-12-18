package com.tikkle.auth;

import com.tikkle.support.IntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 인증번호 발송 횟수·검증 실패 횟수 카운터가 언제나 만료 시간을 갖는지 확인합니다.
 * 만료 시간 없이 남은 카운터는 값을 올린 뒤 만료 시간을 설정하기 전에 서버가 멈춘 경우를 흉내 내어 미리 넣습니다.
 * 발송 요청은 미가입 번호의 비밀번호 재설정 요청으로 보내 실제 문자가 나가지 않게 합니다.
 */
class SmsCounterExpiryTest extends IntegrationTest {

    private static final String PHONE = "01000000101";
    private static final String DAILY_KEY = "SMS_DAILY:PASSWORD_RESET:" + PHONE;
    private static final String CODE_KEY = "SMS_AUTH:PASSWORD_RESET:" + PHONE;
    private static final String ATTEMPT_KEY = "SMS_ATTEMPT:PASSWORD_RESET:" + PHONE;
    private static final long DAILY_TTL_SECONDS = TimeUnit.HOURS.toSeconds(24);
    private static final long CODE_TTL_SECONDS = TimeUnit.MINUTES.toSeconds(3);

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Test
    @DisplayName("만료 시간 없이 남은 하루 발송 카운터도 다음 발송 요청에서 24시간 만료가 붙는다")
    void dailyCounterWithoutExpiryGetsExpiryOnNextSend() throws Exception {
        redisTemplate.opsForValue().set(DAILY_KEY, "2");
        assertThat(redisTemplate.getExpire(DAILY_KEY)).isEqualTo(-1L);

        mockMvc.perform(post("/api/auth/password/reset-sms/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(phoneBody()))
                .andExpect(status().isOk());

        assertThat(redisTemplate.opsForValue().get(DAILY_KEY)).isEqualTo("3");
        assertThat(redisTemplate.getExpire(DAILY_KEY)).isBetween(1L, DAILY_TTL_SECONDS);
    }

    @Test
    @DisplayName("만료 시간 없이 남은 검증 실패 카운터도 다음 실패에서 인증번호와 같은 3분 만료가 붙는다")
    void attemptCounterWithoutExpiryGetsExpiryOnNextFailure() throws Exception {
        redisTemplate.opsForValue().set(CODE_KEY, "123456", CODE_TTL_SECONDS, TimeUnit.SECONDS);
        redisTemplate.opsForValue().set(ATTEMPT_KEY, "1");
        assertThat(redisTemplate.getExpire(ATTEMPT_KEY)).isEqualTo(-1L);

        mockMvc.perform(post("/api/auth/password/reset-sms/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody("654321")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SMS-002"));

        assertThat(redisTemplate.opsForValue().get(ATTEMPT_KEY)).isEqualTo("2");
        assertThat(redisTemplate.getExpire(ATTEMPT_KEY)).isBetween(1L, CODE_TTL_SECONDS);
    }

    @Test
    @DisplayName("첫 검증 실패에서 만든 실패 카운터는 3분 뒤 만료된다")
    void firstFailureCreatesAttemptCounterWithExpiry() throws Exception {
        redisTemplate.opsForValue().set(CODE_KEY, "123456", CODE_TTL_SECONDS, TimeUnit.SECONDS);

        mockMvc.perform(post("/api/auth/password/reset-sms/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody("654321")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SMS-002"));

        assertThat(redisTemplate.opsForValue().get(ATTEMPT_KEY)).isEqualTo("1");
        assertThat(redisTemplate.getExpire(ATTEMPT_KEY)).isBetween(1L, CODE_TTL_SECONDS);
    }

    private String phoneBody() {
        return "{\"phoneNumber\":\"" + PHONE + "\"}";
    }

    private String verifyBody(String code) {
        return "{\"phoneNumber\":\"" + PHONE + "\",\"code\":\"" + code + "\"}";
    }
}
