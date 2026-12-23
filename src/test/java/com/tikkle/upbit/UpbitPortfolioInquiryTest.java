package com.tikkle.upbit;

import com.tikkle.support.IntegrationTest;
import com.tikkle.support.UpbitMockServer;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Duration;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 보유 자산 조회가 업비트 키 만료와 나머지 실패를 구분해 응답하는지 확인합니다.
 * 앱은 UPBIT-010 일 때만 업비트 재연동을 안내합니다.
 */
class UpbitPortfolioInquiryTest extends IntegrationTest {

    // 업비트 조회의 읽기 제한 시간(5초)보다 길다
    private static final Duration LONGER_THAN_READ_TIMEOUT = Duration.ofSeconds(6);

    private User user;

    @BeforeEach
    void setUp() {
        user = testData.createUser();
        testData.createLinkedAccount(user, TwoFactorProvider.KAKAO);
    }

    @Test
    @DisplayName("원화와 코인 자산을 한글 이름과 투자 원금으로 돌려준다")
    void returnsHoldings() throws Exception {
        testData.createCoin("KRW-BTC", "비트코인");
        UpbitMockServer.enqueueJson(200, """
                [
                  {"currency": "KRW", "balance": "10000.4", "locked": "0", "avg_buy_price": "0", "avg_buy_price_modified": false, "unit_currency": "KRW"},
                  {"currency": "BTC", "balance": "0.5", "locked": "0", "avg_buy_price": "3000", "avg_buy_price_modified": false, "unit_currency": "KRW"}
                ]
                """);

        requestPortfolio()
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalPrincipalAmount").value(11_500))
                .andExpect(jsonPath("$.data.holdings[0].coinName").value("원화"))
                .andExpect(jsonPath("$.data.holdings[1].coinName").value("비트코인"))
                .andExpect(jsonPath("$.data.holdings[1].principalAmount").value(1_500));
    }

    @ParameterizedTest(name = "업비트 {0} {1}")
    @CsvSource({
            "401, expired_access_key",
            "403, out_of_scope"
    })
    @DisplayName("업비트 키가 만료됐거나 권한이 부족하면 재연동을 안내할 수 있게 UPBIT-010으로 응답한다")
    void reportsInvalidKey(int upbitStatus, String errorName) throws Exception {
        UpbitMockServer.enqueueJson(upbitStatus, error(errorName));

        requestPortfolio()
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UPBIT-010"));
    }

    @ParameterizedTest(name = "업비트 {0} {1}")
    @CsvSource({
            "403, market_offline",
            "429, too_many_requests",
            "500, server_error"
    })
    @DisplayName("업비트 점검이나 일시적인 오류는 키 만료로 안내하지 않고 UPBIT-012로 응답한다")
    void reportsInquiryFailure(int upbitStatus, String errorName) throws Exception {
        UpbitMockServer.enqueueJson(upbitStatus, error(errorName));

        requestPortfolio()
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("UPBIT-012"));
    }

    @Test
    @DisplayName("업비트가 제한 시간 안에 응답하지 않으면 UPBIT-012로 응답한다")
    void reportsInquiryFailureOnTimeout() throws Exception {
        UpbitMockServer.enqueueJson(200, "[]", LONGER_THAN_READ_TIMEOUT);

        requestPortfolio()
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("UPBIT-012"));
    }

    private ResultActions requestPortfolio() throws Exception {
        return mockMvc.perform(get("/api/upbit/portfolios")
                .header("Authorization", testData.bearerToken(user.getId())));
    }

    private static String error(String name) {
        return "{\"error\":{\"name\":\"" + name + "\",\"message\":\"테스트 오류\"}}";
    }
}
