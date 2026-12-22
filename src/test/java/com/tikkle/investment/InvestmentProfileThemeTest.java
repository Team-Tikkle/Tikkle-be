package com.tikkle.investment;

import com.tikkle.investment.entity.enums.CryptoTheme;
import com.tikkle.payment.entity.enums.PaymentCategory;
import com.tikkle.payment.entity.enums.RuleType;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.PaymentIngestRequests;
import com.tikkle.support.UpbitMockServer;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 투자 성향의 관심 테마를 트랜잭션이 끝난 뒤에 읽는 두 곳(결제의 코인 추천, 설정 조회 응답)이 테마를 읽을 수 있는지 확인합니다.
 * 테마는 별도 테이블에 있어 성향을 읽을 때 함께 읽지 않으면, 코인 추천은 기본값 비트코인으로 조용히 바뀌고 설정 조회는 실패합니다.
 */
class InvestmentProfileThemeTest extends IntegrationTest {

    // AI 순위는 비트코인이 1위지만, 관심 테마(DEFI)가 맞는 이더리움이 점수 합에서 앞선다. 기본값도 비트코인이라 둘을 구분할 수 있다
    private static final String CANDIDATES = """
            {"candidates":[
              {"market":"KRW-BTC","coinName":"비트코인","reason":"테스트","theme":"LAYER_1","isMeme":false},
              {"market":"KRW-ETH","coinName":"이더리움","reason":"테스트","theme":"DEFI","isMeme":false},
              {"market":"KRW-XRP","coinName":"엑스알피","reason":"테스트","theme":"RWA","isMeme":false}
            ]}""";
    private static final String TICKERS = """
            [{"market":"KRW-BTC","trade_price":90000000,"signed_change_rate":0.01,"acc_trade_price_24h":1000000000},
             {"market":"KRW-ETH","trade_price":4000000,"signed_change_rate":0.01,"acc_trade_price_24h":1000000000},
             {"market":"KRW-XRP","trade_price":3000,"signed_change_rate":0.01,"acc_trade_price_24h":1000000000}]""";

    @Autowired
    private PaymentIngestRequests ingestRequests;

    private User owner;

    @BeforeEach
    void setUp() {
        owner = testData.createUser();
        testData.createLinkedAccount(owner, TwoFactorProvider.KAKAO);
    }

    @Test
    @DisplayName("결제의 코인 추천이 관심 테마를 점수에 넣어 기본값이 아닌 코인을 고른다")
    void recommendsCoinByTheme() throws Exception {
        testData.createSpareChangeRule(owner, PaymentCategory.CAFE, RuleType.ROUND_UP_10000);
        testData.createCategoryMapping("스타벅스", PaymentCategory.CAFE);
        testData.createCoin("KRW-BTC", "비트코인");
        testData.createCoin("KRW-ETH", "이더리움");
        testData.createCoin("KRW-XRP", "엑스알피");
        testData.createInvestmentProfile(owner, CryptoTheme.DEFI, CryptoTheme.AI);
        testData.createCandidateHistory(CANDIDATES);
        UpbitMockServer.stubJson("GET", "/v1/ticker?markets=KRW-BTC,KRW-ETH,KRW-XRP", 200, TICKERS);

        String body = ingestRequests.body(owner.getId(), "KBANK", "1234", "스타벅스 강남점", 4_500, "tx-theme-test");
        MockHttpServletResponse response = mockMvc.perform(ingestRequests.signed(body)).andReturn().getResponse();

        assertSoftly(softly -> {
            softly.assertThat(response.getStatus()).as("응답 코드").isEqualTo(200);
            softly.assertThat(bodyOf(response)).as("응답 본문").contains("\"market\":\"KRW-ETH\"");
        });
    }

    @Test
    @DisplayName("설정 조회가 관심 테마 여러 개를 모두 돌려준다")
    void settingsReturnEveryTheme() throws Exception {
        testData.createInvestmentProfile(owner, CryptoTheme.DEFI, CryptoTheme.AI);

        MockHttpServletResponse response = getSettings();

        assertSoftly(softly -> {
            softly.assertThat(response.getStatus()).as("응답 코드").isEqualTo(200);
            softly.assertThat(bodyOf(response)).as("응답 본문").contains("\"DEFI\"", "\"AI\"");
        });
    }

    @Test
    @DisplayName("관심 테마를 고르지 않은 사용자의 설정 조회는 빈 목록을 돌려준다")
    void settingsReturnEmptyThemes() throws Exception {
        testData.createInvestmentProfile(owner);

        MockHttpServletResponse response = getSettings();

        assertSoftly(softly -> {
            softly.assertThat(response.getStatus()).as("응답 코드").isEqualTo(200);
            softly.assertThat(bodyOf(response)).as("응답 본문").contains("\"cryptoThemes\":[]");
        });
    }

    private MockHttpServletResponse getSettings() throws Exception {
        return mockMvc.perform(get("/api/settings")
                        .header("Authorization", testData.bearerToken(owner.getId())))
                .andReturn().getResponse();
    }

    private static String bodyOf(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }
}
