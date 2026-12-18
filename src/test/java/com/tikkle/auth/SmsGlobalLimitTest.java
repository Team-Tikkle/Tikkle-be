package com.tikkle.auth;

import com.tikkle.support.IntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 인증번호 발송에 서버 전체의 시간당 상한이 걸리는지 확인합니다.
 * 테스트 설정의 상한은 3건이다. 발송 요청은 미가입 번호의 비밀번호 재설정 요청으로 보내 실제 문자가 나가지 않게 합니다.
 */
@ExtendWith(OutputCaptureExtension.class)
class SmsGlobalLimitTest extends IntegrationTest {

    private static final String GLOBAL_KEY_PATTERN = "SMS_GLOBAL:*";
    private static final String LIMIT_EXCEEDED_LOG = "[SmsService] 인증번호 시간당 전체 발송 상한 초과";
    private static final long GLOBAL_TTL_SECONDS = TimeUnit.HOURS.toSeconds(2);

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Test
    @DisplayName("시간당 상한을 넘는 발송 요청은 번호가 달라도 429(SMS-007)로 거절하고, 처음 넘었을 때 한 번만 오류 로그를 남긴다")
    void rejectsRequestsOverHourlyLimitAcrossNumbers(CapturedOutput output) throws Exception {
        sendResetSms("01000000201").andExpect(status().isOk());
        sendResetSms("01000000202").andExpect(status().isOk());
        sendResetSms("01000000203").andExpect(status().isOk());

        sendResetSms("01000000204")
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("SMS-007"));
        sendResetSms("01000000205")
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("SMS-007"));

        assertThat(countOccurrences(output.getOut(), LIMIT_EXCEEDED_LOG)).isEqualTo(1);

        String globalKey = singleGlobalKey();
        assertThat(redisTemplate.opsForValue().get(globalKey)).isEqualTo("5");
        assertThat(redisTemplate.getExpire(globalKey)).isBetween(1L, GLOBAL_TTL_SECONDS);
    }

    @Test
    @DisplayName("번호별 재발송 간격에 걸린 요청은 시간당 전체 횟수를 쓰지 않는다")
    void cooldownRejectionDoesNotConsumeGlobalQuota() throws Exception {
        sendResetSms("01000000301").andExpect(status().isOk());
        sendResetSms("01000000301")
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("SMS-004"));

        assertThat(redisTemplate.opsForValue().get(singleGlobalKey())).isEqualTo("1");
    }

    private ResultActions sendResetSms(String phoneNumber) throws Exception {
        return mockMvc.perform(post("/api/auth/password/reset-sms/send")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"phoneNumber\":\"" + phoneNumber + "\"}"));
    }

    private String singleGlobalKey() {
        Set<String> keys = redisTemplate.keys(GLOBAL_KEY_PATTERN);
        assertThat(keys).hasSize(1);
        return keys.iterator().next();
    }

    private int countOccurrences(String text, String target) {
        int count = 0;
        int from = 0;
        while ((from = text.indexOf(target, from)) != -1) {
            count++;
            from += target.length();
        }
        return count;
    }
}
