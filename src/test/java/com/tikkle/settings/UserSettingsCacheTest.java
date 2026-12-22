package com.tikkle.settings;

import com.tikkle.payment.entity.enums.PaymentCategory;
import com.tikkle.payment.entity.enums.RuleType;
import com.tikkle.settings.dto.request.UpdateInvestmentStatusRequest;
import com.tikkle.settings.service.SettingsService;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.PaymentIngestRequests;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.test.web.servlet.ResultActions;

import java.util.Map;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 결제 수신이 읽는 사용자 설정 캐시의 저장 형식과, 설정을 바꿨을 때의 무효화를 확인합니다.
 */
class UserSettingsCacheTest extends IntegrationTest {

    private static final String CACHE_KEY_PREFIX = "user:settings:v2:";
    private static final String OLD_CACHE_KEY_PREFIX = "user:settings:";

    // 10,000원 단위 올림 규칙에서 잔돈 5,500원(매수 대상)이 된다
    private static final int AMOUNT_TO_INVEST = 4_500;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private RedisConnectionFactory redisConnectionFactory;

    @Autowired
    private SettingsService settingsService;

    @Autowired
    private PaymentIngestRequests ingestRequests;

    private User owner;

    @BeforeEach
    void setUp() {
        owner = testData.createUser();
        testData.createLinkedAccount(owner, TwoFactorProvider.KAKAO);
        testData.createSpareChangeRule(owner, PaymentCategory.CAFE, RuleType.ROUND_UP_10000);
        testData.createCategoryMapping("스타벅스", PaymentCategory.CAFE);
        testData.createCoin("KRW-BTC", "비트코인");
    }

    @Test
    @DisplayName("설정 캐시의 필드 이름과 값을 읽을 수 있는 문자열로 저장한다")
    void storesSettingsAsPlainText() throws Exception {
        sendPayment("tx-plain-text").andExpect(status().isOk());

        assertSoftly(softly -> {
            softly.assertThat(redisTemplate.keys(OLD_CACHE_KEY_PREFIX + "*")).as("설정 캐시 키")
                    .containsExactly(CACHE_KEY_PREFIX + owner.getId());
            redisTemplate.keys(OLD_CACHE_KEY_PREFIX + "*").forEach(key ->
                    softly.assertThat(redisTemplate.<String, String>opsForHash().entries(key)).as("저장된 필드와 값").isEqualTo(Map.of(
                            "targetCardCompany", "KBANK",
                            "targetCardLast4", "1234",
                            "isInvestmentEnabled", "true",
                            "CAFE", "ROUND_UP_10000")));
        });
    }

    @Test
    @DisplayName("예전 형식으로 저장된 설정 캐시가 남아 있어도 결제를 처리한다")
    void ignoresSettingsStoredInOldFormat() throws Exception {
        saveInOldFormat(Map.of(
                "targetCardCompany", "KBANK",
                "targetCardLast4", "1234",
                "isInvestmentEnabled", "true",
                "CAFE", "ROUND_UP_10000"));

        sendPayment("tx-old-format")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.actionType").value("PENDING_PURCHASE"));
    }

    @Test
    @DisplayName("투자를 끄면 캐시된 설정을 지워 다음 결제부터 거절(PAYMENT-011)한다")
    void evictsSettingsWhenInvestmentIsTurnedOff() throws Exception {
        sendPayment("tx-before-change").andExpect(status().isOk());

        settingsService.updateInvestmentStatus(owner.getId(), new UpdateInvestmentStatusRequest(false));

        sendPayment("tx-after-change")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT-011"));
    }

    private ResultActions sendPayment(String transactionId) throws Exception {
        String body = ingestRequests.body(owner.getId(), "KBANK", "1234", "스타벅스 강남점", AMOUNT_TO_INVEST, transactionId);
        return mockMvc.perform(ingestRequests.signed(body));
    }

    /**
     * 해시의 필드 이름과 값을 자바 직렬화로 저장하던 예전 형식의 캐시를 만듭니다.
     */
    private void saveInOldFormat(Map<String, String> settings) {
        RedisTemplate<String, String> oldFormatTemplate = new RedisTemplate<>();
        oldFormatTemplate.setConnectionFactory(redisConnectionFactory);
        oldFormatTemplate.setKeySerializer(new StringRedisSerializer());
        oldFormatTemplate.afterPropertiesSet();
        oldFormatTemplate.opsForHash().putAll(OLD_CACHE_KEY_PREFIX + owner.getId(), settings);
    }
}
