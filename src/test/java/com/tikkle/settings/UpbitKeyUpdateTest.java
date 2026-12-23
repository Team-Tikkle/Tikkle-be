package com.tikkle.settings;

import com.tikkle.support.IntegrationTest;
import com.tikkle.support.TestDataFactory;
import com.tikkle.support.UpbitMockServer;
import com.tikkle.user.entity.LinkedAccount;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import com.tikkle.user.repository.LinkedAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * 업비트 키 변경이 키와 2차 인증 수단만 바꾸는지 확인합니다.
 * 키를 검증하려면 업비트를 다섯 번 불러야 해서 몇 초가 걸릴 수 있고, 그 사이에 사용자가 다른 설정을 바꿀 수 있습니다.
 */
class UpbitKeyUpdateTest extends IntegrationTest {

    private static final String NEW_ACCESS_KEY = "new-test-only-upbit-access-key";
    private static final String NEW_SECRET_KEY = "new-test-only-upbit-secret-key-0123456789";
    private static final int VALIDATION_CALLS = 5;
    private static final Duration UPBIT_DELAY = Duration.ofMillis(300);

    @Autowired
    private LinkedAccountRepository linkedAccountRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private User user;

    @BeforeEach
    void setUp() {
        user = testData.createUser();
    }

    @Test
    @DisplayName("키를 검증하는 동안 끈 투자와 바꾼 카드가 키 변경이 끝난 뒤에도 그대로 남는다")
    void keepsSettingsChangedDuringValidation() throws Exception {
        testData.createLinkedAccount(user, TwoFactorProvider.KAKAO);
        validationSucceedsSlowly();

        CompletableFuture<MockHttpServletResponse> keyUpdate = CompletableFuture.supplyAsync(this::updateKey);
        awaitValidationStarted();
        MockHttpServletResponse investmentOff = send(patch("/api/settings/investment"), "{\"isInvestmentEnabled\":false}");
        MockHttpServletResponse cardChange = send(patch("/api/settings/kbank"), "{\"targetCardLast4\":\"5678\"}");
        assertThat(keyUpdate).as("두 설정을 바꾼 시점의 키 변경").isNotDone();
        MockHttpServletResponse keyResponse = keyUpdate.get(10, TimeUnit.SECONDS);

        LinkedAccount saved = reload();
        assertSoftly(softly -> {
            softly.assertThat(investmentOff.getStatus()).as("투자 끄기 응답").isEqualTo(200);
            softly.assertThat(cardChange.getStatus()).as("카드 변경 응답").isEqualTo(200);
            softly.assertThat(keyResponse.getStatus()).as("키 변경 응답").isEqualTo(200);
            softly.assertThat(saved.isInvestmentEnabled()).as("투자 활성화").isFalse();
            softly.assertThat(saved.getTargetCardLast4()).as("카드 끝 4자리").isEqualTo("5678");
            softly.assertThat(saved.getUpbitAccessKey()).as("Access Key").isEqualTo(NEW_ACCESS_KEY);
            softly.assertThat(saved.getTwoFactorProvider()).as("2차 인증 수단").isEqualTo(TwoFactorProvider.NAVER);
        });
    }

    @Test
    @DisplayName("새 키를 암호화해 저장하고, 다시 읽으면 원래 값이 나온다")
    void storesEncryptedKeys() {
        testData.createLinkedAccount(user, TwoFactorProvider.KAKAO);
        validationSucceeds();

        MockHttpServletResponse response = updateKey();

        LinkedAccount saved = reload();
        assertSoftly(softly -> {
            softly.assertThat(response.getStatus()).as("응답").isEqualTo(200);
            softly.assertThat(storedValue("upbit_access_key")).as("저장된 Access Key").isNotBlank().doesNotContain(NEW_ACCESS_KEY);
            softly.assertThat(storedValue("upbit_secret_key")).as("저장된 Secret Key").isNotBlank().doesNotContain(NEW_SECRET_KEY);
            softly.assertThat(saved.getUpbitAccessKey()).as("다시 읽은 Access Key").isEqualTo(NEW_ACCESS_KEY);
            softly.assertThat(saved.getUpbitSecretKey()).as("다시 읽은 Secret Key").isEqualTo(NEW_SECRET_KEY);
        });
    }

    @Test
    @DisplayName("업비트가 새 키를 거절하면 UPBIT-010으로 응답하고 기존 키를 그대로 둔다")
    void keepsOldKeyWhenNewKeyIsInvalid() throws Exception {
        testData.createLinkedAccount(user, TwoFactorProvider.KAKAO);
        UpbitMockServer.enqueueJson(401, "{\"error\":{\"name\":\"invalid_access_key\",\"message\":\"잘못된 엑세스 키입니다.\"}}");

        MockHttpServletResponse response = updateKey();

        LinkedAccount saved = reload();
        assertSoftly(softly -> {
            softly.assertThat(response.getStatus()).as("응답").isEqualTo(401);
            softly.assertThat(saved.getUpbitAccessKey()).as("Access Key").isEqualTo(TestDataFactory.UPBIT_ACCESS_KEY);
            softly.assertThat(saved.getUpbitSecretKey()).as("Secret Key").isEqualTo(TestDataFactory.UPBIT_SECRET_KEY);
            softly.assertThat(saved.getTwoFactorProvider()).as("2차 인증 수단").isEqualTo(TwoFactorProvider.KAKAO);
        });
        assertThat(response.getContentAsString()).contains("UPBIT-010");
    }

    @Test
    @DisplayName("연동 계좌가 없으면 업비트를 부르지 않고 404로 응답한다")
    void refusesWithoutCallingUpbitWhenAccountIsMissing() {
        MockHttpServletResponse response = updateKey();

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(UpbitMockServer.receivedRequests()).isEmpty();
    }

    @Test
    @DisplayName("키를 검증하는 동안 탈퇴하면 성공이 아니라 404로 응답한다")
    void refusesWhenUserWithdrawsDuringValidation() throws Exception {
        testData.createLinkedAccount(user, TwoFactorProvider.KAKAO);
        validationSucceedsSlowly();

        CompletableFuture<MockHttpServletResponse> keyUpdate = CompletableFuture.supplyAsync(this::updateKey);
        awaitValidationStarted();
        MockHttpServletResponse withdrawal = send(delete("/api/users/me"), "");
        assertThat(keyUpdate).as("탈퇴한 시점의 키 변경").isNotDone();

        assertThat(withdrawal.getStatus()).as("탈퇴 응답").isEqualTo(200);
        assertThat(keyUpdate.get(10, TimeUnit.SECONDS).getStatus()).as("키 변경 응답").isEqualTo(404);
    }

    private void validationSucceeds() {
        for (int i = 0; i < VALIDATION_CALLS; i++) {
            UpbitMockServer.enqueueJson(200, "{}");
        }
    }

    private void validationSucceedsSlowly() {
        for (int i = 0; i < VALIDATION_CALLS; i++) {
            UpbitMockServer.enqueueJson(200, "{}", UPBIT_DELAY);
        }
    }

    // 업비트가 첫 검증 요청을 받을 때까지 기다린다. 이때 키 변경은 이미 연동 계좌를 확인한 뒤다
    private void awaitValidationStarted() throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (UpbitMockServer.receivedRequests().isEmpty()) {
            if (System.nanoTime() > until) {
                throw new AssertionError("5초 안에 업비트 키 검증 요청이 오지 않았다");
            }
            Thread.sleep(10);
        }
    }

    private MockHttpServletResponse updateKey() {
        return send(patch("/api/settings/upbit"), """
                {"upbitAccessKey": "%s", "upbitSecretKey": "%s", "twoFactorProvider": "NAVER"}
                """.formatted(NEW_ACCESS_KEY, NEW_SECRET_KEY));
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request, String body) {
        try {
            return mockMvc.perform(request
                            .header("Authorization", testData.bearerToken(user.getId()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andReturn().getResponse();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String storedValue(String column) {
        return jdbcTemplate.queryForObject("SELECT " + column + " FROM linked_accounts WHERE user_id = ?", String.class, user.getId());
    }

    private LinkedAccount reload() {
        return linkedAccountRepository.findByUserId(user.getId()).orElseThrow();
    }
}
